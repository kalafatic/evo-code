"""Direct Qwen3.8 provider/backend comparison: Ollama, ENR native, llama.cpp.

Measurement-only. Uses the exact GGUF blob sha256:f5f1dd89... for all three backends.
No production configuration or source is modified. Every probe records raw API
responses, timings, token counts, tool-calling results and memory observations.
"""
from __future__ import annotations

import http.client
import json
import os
import signal
import statistics
import subprocess
import time
import urllib.error
import urllib.request
from pathlib import Path

from benchmark.core.qwen38_config import (ENR_CP_FILE, ENR_URL, LLAMA_BIN, LLAMA_LD,
                                          LLAMA_URL, MODEL, MODEL_BLOB, MODEL_SHA256,
                                          OLLAMA_URL, WORK_ROOT)
from benchmark.core.evidence import sha256_file, utc_now, read_json
from benchmark.core.qwen38_config import EVIDENCE_ROOT, save_qwen_evidence

ENR_PORT = 28791
LLAMA_PORT = 28910
ENR_CONFIG = WORK_ROOT / "enr-bench.yaml"
ENR_HOME = WORK_ROOT / "enr-home"
BASELINE_GPU_MIB = None

WEATHER_TOOL_NATIVE = [{
    "type": "function",
    "function": {
        "name": "get_weather",
        "description": "Get the current weather for a city.",
        "parameters": {
            "type": "object",
            "properties": {"city": {"type": "string", "description": "City name"}},
            "required": ["city"],
        },
    },
}]

WEATHER_TOOL_OPENAI = [{
    "type": "function",
    "function": {
        "name": "get_weather",
        "description": "Get the current weather for a city.",
        "parameters": {
            "type": "object",
            "properties": {"city": {"type": "string", "description": "City name"}},
            "required": ["city"],
        },
    },
}]


def _http(base: str, path: str, body=None, timeout: float = 600.0,
          stream: bool = False):
    url = base.rstrip("/") + path
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data,
                                 method="POST" if body is not None else "GET")
    if data is not None:
        req.add_header("Content-Type", "application/json")
    t0 = time.perf_counter()
    try:
        resp = urllib.request.urlopen(req, timeout=timeout)
        if not stream:
            raw = resp.read().decode("utf-8", "replace")
            elapsed = round(time.perf_counter() - t0, 4)
            try:
                parsed = json.loads(raw)
            except ValueError:
                parsed = None
            return {"ok": True, "status": resp.status, "elapsed_seconds": elapsed,
                    "raw": raw[:4000], "json": parsed}
        # SSE / NDJSON streaming
        ttft = None
        chunks = []
        text = ""
        reasoning = ""
        tool_calls = []
        finish = None
        prompt_tokens = completion_tokens = 0
        for raw_line in resp:
            line = raw_line.decode("utf-8", "replace").strip()
            if not line:
                continue
            if ttft is None:
                ttft = round(time.perf_counter() - t0, 4)
            if line.startswith("data:"):
                line = line[5:].strip()
            if line == "[DONE]":
                break
            try:
                obj = json.loads(line)
            except ValueError:
                continue
            chunks.append(obj)
            if "message" in obj:
                msg = obj.get("message") or {}
                text += msg.get("content") or ""
                reasoning += msg.get("thinking") or msg.get("reasoning_content") or ""
                if msg.get("tool_calls"):
                    tool_calls.extend(msg["tool_calls"])
                if obj.get("done"):
                    finish = obj.get("done_reason")
                    prompt_tokens = obj.get("prompt_eval_count", prompt_tokens)
                    completion_tokens = obj.get("eval_count", completion_tokens)
            if "choices" in obj:
                for ch in obj.get("choices") or []:
                    delta = ch.get("delta") or ch.get("message") or {}
                    text += delta.get("content") or ""
                    reasoning += delta.get("reasoning_content") or delta.get("reasoning") or ""
                    if delta.get("tool_calls"):
                        tool_calls.extend(delta["tool_calls"])
                    if ch.get("finish_reason"):
                        finish = ch["finish_reason"]
            if "content" in obj and "choices" not in obj:
                text += obj.get("content") or ""
                if obj.get("stop"):
                    finish = obj.get("stop_type") or "stop"
                    prompt_tokens = obj.get("tokens_evaluated", prompt_tokens)
                    completion_tokens = obj.get("tokens_predicted", completion_tokens)
        return {"ok": True, "status": resp.status,
                "elapsed_seconds": round(time.perf_counter() - t0, 4),
                "ttft_seconds": ttft, "chunks": len(chunks), "content": text,
                "reasoning": reasoning[:2000], "tool_calls": tool_calls,
                "finish_reason": finish, "prompt_tokens": prompt_tokens,
                "completion_tokens": completion_tokens}
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", "replace")
        return {"ok": False, "status": e.code,
                "elapsed_seconds": round(time.perf_counter() - t0, 4),
                "raw": raw[:3000], "error": raw[:1000]}
    except Exception as e:
        return {"ok": False, "status": None,
                "elapsed_seconds": round(time.perf_counter() - t0, 4),
                "error": repr(e)}


def _gpu_used_mib() -> float | None:
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=memory.used", "--format=csv,noheader,nounits"],
            text=True, timeout=5).strip().splitlines()[0]
        return float(out.strip())
    except Exception:
        return None


def _rss_mib(pid: int | None) -> float | None:
    if not pid:
        return None
    try:
        for line in Path(f"/proc/{pid}/status").read_text().splitlines():
            if line.startswith("VmRSS:"):
                return round(int(line.split()[1]) / 1024.0, 1)
    except Exception:
        pass
    return None


def _probe_conversation(base: str, model: str, api: str, timeout: float) -> dict:
    """Basic completion, system message, determinism, termination, JSON instruction."""
    out = {"api": api, "model": model}
    # system + basic
    if api == "ollama":
        body = {"model": model, "stream": False, "think": False,
                "messages": [{"role": "system", "content": "You are terse. Reply in lowercase."},
                             {"role": "user", "content": "Reply with exactly OK"}],
                "options": {"temperature": 0.2, "num_predict": 32}}
        r = _http(base, "/api/chat", body, timeout)
        out["basic"] = _summarize_ollama(r)
        out["basic"]["system_obeyed_lowercase"] = (out["basic"].get("content") or "").strip() == "ok"
        # reasoning behavior probe (default thinking enabled; not disabled)
        rr = _summarize_ollama(_http(base, "/api/chat", {
            "model": model, "stream": False,
            "messages": [{"role": "user", "content": "What is 17 * 3? Think briefly and then answer with the number only."}],
            "options": {"temperature": 0.0, "num_predict": 256}}, timeout))
        rr["correct_answer"] = "51" in (rr.get("content") or "")
        out["reasoning"] = rr
        # deterministic pair
        det = []
        for _ in range(2):
            body2 = {"model": model, "stream": False, "seed": 42, "think": False,
                     "messages": [{"role": "user", "content": "What is 17 + 23? Reply with the number only."}],
                     "options": {"temperature": 0.0, "seed": 42, "num_predict": 32}}
            det.append(_summarize_ollama(_http(base, "/api/chat", body2, timeout)))
        out["deterministic"] = {"runs": det,
                                 "identical_content": det[0].get("content") == det[1].get("content")
                                 and det[0].get("content") is not None}
        # natural stop
        body3 = {"model": model, "stream": False, "think": False,
                 "messages": [{"role": "user", "content": "Reply with 391 and nothing else."}],
                 "options": {"temperature": 0.0, "num_predict": 128}}
        out["termination"] = _summarize_ollama(_http(base, "/api/chat", body3, timeout))
        # structured json instruction
        body4 = {"model": model, "stream": False, "format": "json", "think": False,
                 "messages": [{"role": "user", "content": "Return a JSON object with fields status (string) set to ok and count (integer) set to 3."}],
                 "options": {"temperature": 0.0, "num_predict": 128}}
        jr = _summarize_ollama(_http(base, "/api/chat", body4, timeout))
        content = jr.get("content") or ""
        try:
            parsed = json.loads(content)
            jr["parsed_json"] = parsed
            jr["valid_json"] = isinstance(parsed, dict) and parsed.get("status") == "ok" and parsed.get("count") == 3
        except Exception:
            jr["valid_json"] = False
        out["structured_json"] = jr
        # tool calling + continuation (native)
        tool_body = {"model": model, "stream": False, "tools": WEATHER_TOOL_NATIVE,
                     "messages": [{"role": "user", "content": "Call the get_weather tool for Prague. Do not answer from memory."}],
                     "options": {"temperature": 0.2, "num_predict": 512}}
        tr = _http(base, "/api/chat", tool_body, timeout)
        tool_res = _summarize_ollama(tr)
        calls = ((tr.get("json") or {}).get("message") or {}).get("tool_calls") or []
        tool_res["tool_calls"] = calls
        out["tool_calling"] = tool_res
        if calls:
            fn = (calls[0].get("function") or {})
            name = fn.get("name") or ""
            args = fn.get("arguments")
            if isinstance(args, str):
                try:
                    args = json.loads(args)
                except ValueError:
                    pass
            out["tool_calling"]["valid_call"] = (name == "get_weather"
                                                   and isinstance(args, dict)
                                                   and "Prague" in str(args.get("city", "")))
            cont_messages = [
                {"role": "user", "content": "Call the get_weather tool for Prague. Do not answer from memory."},
                {"role": "assistant", "content": "", "tool_calls": calls},
                {"role": "tool", "content": "{\"temperature_c\":15,\"condition\":\"sunny\"}"},
                {"role": "user", "content": "Using the tool result, state the temperature in Celsius and the condition in one short sentence."},
            ]
            cr = _http(base, "/api/chat", {"model": model, "stream": False, "tools": WEATHER_TOOL_NATIVE,
                                           "messages": cont_messages,
                                           "options": {"temperature": 0.2, "num_predict": 256}}, timeout)
            cont = _summarize_ollama(cr)
            cont["continued_correctly"] = ("15" in (cont.get("content") or "")
                                           and "sunny" in (cont.get("content") or "").lower())
            out["tool_continuation"] = cont
    else:
        body = {"model": model, "stream": False, "max_tokens": 32, "temperature": 0.2,
                "chat_template_kwargs": {"enable_thinking": False},
                "messages": [{"role": "system", "content": "You are terse. Reply in lowercase."},
                             {"role": "user", "content": "Reply with exactly OK"}]}
        out["basic"] = _summarize_openai(
            _http(base, "/v1/chat/completions", body, timeout))
        out["basic"]["system_obeyed_lowercase"] = (out["basic"].get("content") or "").strip() == "ok"
        rr = _summarize_openai(_http(base, "/v1/chat/completions", {
            "model": model, "stream": False, "max_tokens": 320, "temperature": 0.0,
            "messages": [{"role": "user", "content": "What is 17 * 3? Think briefly and then answer with the number only."}]}, timeout))
        rr["correct_answer"] = "51" in (rr.get("content") or "")
        out["reasoning"] = rr
        det = []
        for _ in range(2):
            body2 = {"model": model, "stream": False, "max_tokens": 32, "temperature": 0.0,
                     "seed": 42, "chat_template_kwargs": {"enable_thinking": False},
                     "messages": [{"role": "user", "content": "What is 17 + 23? Reply with the number only."}]}
            det.append(_summarize_openai(_http(base, "/v1/chat/completions", body2, timeout)))
        out["deterministic"] = {"runs": det,
                                 "identical_content": det[0].get("content") == det[1].get("content")
                                 and det[0].get("content") is not None}
        body3 = {"model": model, "stream": False, "max_tokens": 128, "temperature": 0.0,
                 "chat_template_kwargs": {"enable_thinking": False},
                 "messages": [{"role": "user", "content": "Reply with 391 and nothing else."}]}
        out["termination"] = _summarize_openai(_http(base, "/v1/chat/completions", body3, timeout))
        body4 = {"model": model, "stream": False, "max_tokens": 128, "temperature": 0.0,
                 "response_format": {"type": "json_object"},
                 "chat_template_kwargs": {"enable_thinking": False},
                 "messages": [{"role": "user", "content": "Return a JSON object with fields status (string) set to ok and count (integer) set to 3."}]}
        jr = _summarize_openai(_http(base, "/v1/chat/completions", body4, timeout))
        content = jr.get("content") or ""
        try:
            parsed = json.loads(content)
            jr["parsed_json"] = parsed
            jr["valid_json"] = isinstance(parsed, dict) and parsed.get("status") == "ok" and parsed.get("count") == 3
        except Exception:
            jr["valid_json"] = False
        out["structured_json"] = jr
        tool_body = {"model": model, "stream": False, "max_tokens": 512, "temperature": 0.2,
                     "tools": WEATHER_TOOL_OPENAI,
                     "messages": [{"role": "user", "content": "Call the get_weather tool for Prague. Do not answer from memory."}]}
        tr = _http(base, "/v1/chat/completions", tool_body, timeout)
        tool_res = _summarize_openai(tr)
        calls = ((tr.get("json") or {}).get("choices") or [{}])[0].get("message", {}).get("tool_calls") or []
        tool_res["tool_calls"] = calls
        out["tool_calling"] = tool_res
        if calls:
            fn = (calls[0].get("function") or {})
            name = fn.get("name") or ""
            args = fn.get("arguments")
            if isinstance(args, str):
                try:
                    args = json.loads(args)
                except ValueError:
                    pass
            out["tool_calling"]["valid_call"] = (name == "get_weather"
                                                   and isinstance(args, dict)
                                                   and "Prague" in str(args.get("city", "")))
            cont_messages = [
                {"role": "user", "content": "Call the get_weather tool for Prague. Do not answer from memory."},
                {"role": "assistant", "content": None, "tool_calls": calls},
                {"role": "tool", "tool_call_id": calls[0].get("id", "call_1"),
                 "content": "{\"temperature_c\":15,\"condition\":\"sunny\"}"},
                {"role": "user", "content": "Using the tool result, state the temperature in Celsius and the condition in one short sentence."},
            ]
            cr = _http(base, "/v1/chat/completions", {"model": model, "stream": False, "tools": WEATHER_TOOL_OPENAI,
                                                      "max_tokens": 256, "temperature": 0.2,
                                                      "messages": cont_messages}, timeout)
            cont = _summarize_openai(cr)
            cont["continued_correctly"] = ("15" in (cont.get("content") or "")
                                           and "sunny" in (cont.get("content") or "").lower())
            out["tool_continuation"] = cont
    return out


def _summarize_ollama(r: dict) -> dict:
    j = r.get("json") or {}
    msg = j.get("message") or {}
    return {
        "ok": r.get("ok"), "status": r.get("status"),
        "elapsed_seconds": r.get("elapsed_seconds"),
        "error": r.get("error"),
        "content": msg.get("content"),
        "reasoning_present": bool(msg.get("thinking") or msg.get("reasoning_content")),
        "reasoning_preview": str(msg.get("thinking") or "")[:300],
        "done": j.get("done"), "done_reason": j.get("done_reason"),
        "prompt_tokens": j.get("prompt_eval_count"),
        "completion_tokens": j.get("eval_count"),
        "total_duration_ms": round((j.get("total_duration") or 0) / 1e6, 2),
        "load_duration_ms": round((j.get("load_duration") or 0) / 1e6, 2),
        "prompt_eval_duration_ms": round((j.get("prompt_eval_duration") or 0) / 1e6, 2),
        "eval_duration_ms": round((j.get("eval_duration") or 0) / 1e6, 2),
        "tokens_per_second": round((j.get("eval_count") or 0) / ((j.get("eval_duration") or 1) / 1e9), 2)
        if j.get("eval_count") and j.get("eval_duration") else None,
        "backend": j.get("backend"), "provider": j.get("selected_provider"),
        "routing_reason": j.get("routing_reason"),
    }


def _summarize_openai(r: dict) -> dict:
    j = r.get("json") or {}
    ch = (j.get("choices") or [{}])[0]
    msg = ch.get("message") or {}
    usage = j.get("usage") or {}
    timings = j.get("timings") or {}
    tps = timings.get("predicted_per_second")
    if tps is None and usage.get("completion_tokens") and r.get("elapsed_seconds"):
        tps = round(int(usage["completion_tokens"]) / max(0.001, float(r["elapsed_seconds"])), 2)
    return {
        "ok": r.get("ok"), "status": r.get("status"),
        "elapsed_seconds": r.get("elapsed_seconds"),
        "tokens_per_second": round(tps, 2) if isinstance(tps, (int, float)) else None,
        "error": r.get("error"),
        "content": msg.get("content"),
        "reasoning_present": bool(msg.get("reasoning_content") or msg.get("reasoning")),
        "reasoning_preview": str(msg.get("reasoning_content") or msg.get("reasoning") or "")[:300],
        "finish_reason": ch.get("finish_reason"),
        "prompt_tokens": usage.get("prompt_tokens"),
        "completion_tokens": usage.get("completion_tokens"),
        "usage": usage,
        "timings": timings,
        "backend": j.get("backend"), "provider": j.get("selected_provider"),
        "routing_reason": j.get("routing_reason"),
    }


def _probe_conversation_light_native(base: str, model: str, timeout: float) -> dict:
    """Lean native Ollama-protocol probe for slow backends (ENR native).

    Uses short outputs and disables thinking except for the dedicated reasoning probe;
    functional capability is still verified (basic/system/determinism/JSON/tools).
    """
    out = {"api": "ollama-native-light", "model": model}
    def chat(body, t=timeout):
        return _summarize_ollama(_http(base, "/api/chat", body, t))
    out["basic"] = chat({"model": model, "stream": False, "think": False,
                         "messages": [{"role": "system", "content": "You are terse. Reply in lowercase."},
                                      {"role": "user", "content": "Reply with exactly OK"}],
                         "options": {"temperature": 0.2, "num_predict": 8}})
    out["basic"]["system_obeyed_lowercase"] = (out["basic"].get("content") or "").strip() == "ok"
    rr = chat({"model": model, "stream": False,
               "messages": [{"role": "user", "content": "What is 17 * 3? Think briefly and answer with the number only."}],
               "options": {"temperature": 0.0, "num_predict": 32}})
    rr["correct_answer"] = "51" in (rr.get("content") or "")
    out["reasoning"] = rr
    det = []
    for _ in range(2):
        det.append(chat({"model": model, "stream": False, "seed": 42, "think": False,
                         "messages": [{"role": "user", "content": "What is 17 + 23? Reply with the number only."}],
                         "options": {"temperature": 0.0, "seed": 42, "num_predict": 4}}))
    out["deterministic"] = {"runs": det,
                            "identical_content": det[0].get("content") == det[1].get("content") and bool(det[0].get("content"))}
    out["termination"] = chat({"model": model, "stream": False, "think": False,
                               "messages": [{"role": "user", "content": "Reply with 391 and nothing else."}],
                               "options": {"temperature": 0.0, "num_predict": 8}})
    jr = chat({"model": model, "stream": False, "format": "json", "think": False,
               "messages": [{"role": "user", "content": "Return a JSON object with fields status (string) set to ok and count (integer) set to 3."}],
               "options": {"temperature": 0.0, "num_predict": 24}})
    try:
        parsed = json.loads(jr.get("content") or "")
        jr["parsed_json"] = parsed
        jr["valid_json"] = isinstance(parsed, dict) and parsed.get("status") == "ok" and parsed.get("count") == 3
    except Exception:
        jr["valid_json"] = False
    out["structured_json"] = jr
    tr = _http(base, "/api/chat", {"model": model, "stream": False, "tools": WEATHER_TOOL_NATIVE, "think": False,
                                   "messages": [{"role": "user", "content": "Call the get_weather tool for Prague. Do not answer from memory."}],
                                   "options": {"temperature": 0.2, "num_predict": 32}}, timeout)
    tool_res = _summarize_ollama(tr)
    calls = ((tr.get("json") or {}).get("message") or {}).get("tool_calls") or []
    tool_res["tool_calls"] = calls
    out["tool_calling"] = tool_res
    if calls:
        fn = calls[0].get("function") or {}
        args = fn.get("arguments")
        if isinstance(args, str):
            try: args = json.loads(args)
            except ValueError: pass
        out["tool_calling"]["valid_call"] = (fn.get("name") == "get_weather" and isinstance(args, dict)
                                              and "Prague" in str(args.get("city", "")))
        cont_messages = [
            {"role": "user", "content": "Call the get_weather tool for Prague. Do not answer from memory."},
            {"role": "assistant", "content": "", "tool_calls": calls},
            {"role": "tool", "content": "{\"temperature_c\":15,\"condition\":\"sunny\"}"},
            {"role": "user", "content": "Using the tool result, state the temperature in Celsius and the condition in one short sentence."},
        ]
        cr = _http(base, "/api/chat", {"model": model, "stream": False, "tools": WEATHER_TOOL_NATIVE, "think": False,
                                       "messages": cont_messages, "options": {"temperature": 0.2, "num_predict": 32}}, timeout)
        cont = _summarize_ollama(cr)
        cont["continued_correctly"] = ("15" in (cont.get("content") or "")
                                       and "sunny" in (cont.get("content") or "").lower())
        out["tool_continuation"] = cont
    return out


def _stream_probe(url: str, body: dict, timeout: float = 600.0) -> dict:
    r = _http(url, "/api/chat", body, timeout, stream=True)
    return {k: r.get(k) for k in ("ok", "status", "elapsed_seconds", "ttft_seconds",
                                   "chunks", "finish_reason", "prompt_tokens",
                                   "completion_tokens")} | {
        "content_preview": str(r.get("content") or "")[:200],
        "reasoning_present": bool(r.get("reasoning")),
        "error": r.get("error"),
    }


def _long_context_probe(base: str, model: str, api: str, target_tokens: int,
                        timeout: float) -> dict:
    key = "ARCHIVE-KEY-7381"
    # Roughly 4 chars/token; keep key at the end so full prompt evaluation is required.
    unit = ("The engineering archive record contains routine status notes and build logs. ")
    repeats = max(1, int(target_tokens * 2 / max(1, len(unit) // 4)))
    filler = unit * repeats
    prompt = ("Read the following archive notes and answer the question at the end.\n\n"
              + filler + "\n\nThe archive marker is " + key
              + ".\n\nQuestion: What is the archive marker? Reply with the marker only.")
    if api == "ollama":
        body = {"model": model, "stream": False, "think": False,
                "messages": [{"role": "user", "content": prompt}],
                "options": {"temperature": 0.0, "num_predict": 64}}
        r = _http(base, "/api/chat", body, timeout)
        s = _summarize_ollama(r)
    else:
        body = {"model": model, "stream": False, "max_tokens": 64, "temperature": 0.0,
                "chat_template_kwargs": {"enable_thinking": False},
                "messages": [{"role": "user", "content": prompt}]}
        r = _http(base, "/v1/chat/completions", body, timeout)
        s = _summarize_openai(r)
    s["target_tokens_approx"] = target_tokens
    s["prompt_chars"] = len(prompt)
    s["answer_contains_marker"] = key in (s.get("content") or "")
    s["prompt_tokens_evaluated"] = s.get("prompt_tokens")
    return s


def _speed_stats(runs: list[dict]) -> dict:
    gen = [r["tokens_per_second"] for r in runs if r.get("tokens_per_second") is not None]
    elapsed = [r["elapsed_seconds"] for r in runs if r.get("elapsed_seconds") is not None]
    return {
        "runs": len(runs),
        "elapsed_seconds": {"min": min(elapsed) if elapsed else None,
                            "median": round(statistics.median(elapsed), 3) if elapsed else None,
                            "max": max(elapsed) if elapsed else None},
        "tokens_per_second": {"min": min(gen) if gen else None,
                              "median": round(statistics.median(gen), 2) if gen else None,
                              "max": max(gen) if gen else None},
    }


def probe_ollama(repetitions: int = 3) -> dict:
    model = MODEL["benchmark_model_id"]
    base = OLLAMA_URL
    info = _http(base, "/api/show", {"name": model}, timeout=30)
    # cold: unload first
    _http(base, "/api/generate", {"model": model, "keep_alive": 0}, timeout=60)
    time.sleep(2.0)
    cold = _http(base, "/api/chat", {
        "model": model, "stream": False, "think": False,
        "messages": [{"role": "user", "content": "Reply with exactly OK"}],
        "options": {"temperature": 0.2, "num_predict": 16},
    }, timeout=600)
    cold_summary = _summarize_ollama(cold)
    ps = _http(base, "/api/ps", timeout=30).get("json") or {}
    gpu_after_load = _gpu_used_mib()
    warm_runs = []
    for _ in range(repetitions):
        r = _http(base, "/api/chat", {
            "model": model, "stream": False, "think": False,
            "messages": [{"role": "user", "content": "List the numbers 1 through 20 separated by spaces. Output only numbers."}],
            "options": {"temperature": 0.2, "num_predict": 96},
        }, timeout=600)
        warm_runs.append(_summarize_ollama(r))
    streaming = _stream_probe(base, {
        "model": model, "stream": True, "think": False,
        "messages": [{"role": "user", "content": "List the numbers 1 through 12 separated by spaces. Output only numbers."}],
        "options": {"temperature": 0.2, "num_predict": 64},
    })
    conv_native = _probe_conversation(base, model, "ollama", timeout=600)
    conv_openai = _probe_conversation(base, model, "openai", timeout=600)
    long_ctx = _long_context_probe(base, model, "ollama", 4096, timeout=900)
    ps_after = _http(base, "/api/ps", timeout=30).get("json") or {}
    return {
        "backend": "ollama",
        "version": (_http(base, "/api/version", timeout=15).get("json") or {}).get("version"),
        "endpoint": base, "model": model,
        "model_info": {"show": info.get("json"), "loaded_after_cold": ps},
        "cold": cold_summary,
        "warm": warm_runs,
        "speed": _speed_stats(warm_runs),
        "streaming": streaming,
        "native_chat": conv_native,
        "openai_chat": conv_openai,
        "long_context_4k": long_ctx,
        "memory": {"gpu_used_after_load_mib": gpu_after_load,
                   "ps_after_probe": ps_after},
    }


def _start_enr() -> dict:
    ENR_HOME.mkdir(parents=True, exist_ok=True)
    for sub in ("data", "models", "logs"):
        (ENR_HOME / sub).mkdir(exist_ok=True)
    ENR_CONFIG.write_text(f"""server:
  host: 127.0.0.1
  port: {ENR_PORT}
web_server:
  enabled: false
  auto_start: false
  port: {ENR_PORT + 100}
runtime:
  preferred_backend: cuda
  allow_cuda_fallback: false
  provider_mode: ENR_NATIVE
  allow_provider_fallback: false
  model_directories: []
  max_concurrent_sessions: 8
  default_max_tokens: 256
  session_idle_timeout_seconds: 3600
  request_timeout_seconds: 3600
  enable_metrics: true
storage:
  data_dir: {ENR_HOME / 'data'}
  models_dir: {ENR_HOME / 'models'}
  log_dir: {ENR_HOME / 'logs'}
catalogs:
  ollama_registry: https://registry.ollama.ai
  ollama_search: https://ollama.com
  huggingface_api: https://huggingface.co
model_providers:
  ollama.endpoint: http://localhost:11434
  ollama.enabled: false
""", encoding="utf-8")
    cp = ENR_CP_FILE.read_text().strip()
    env = dict(os.environ)
    env["JAVA_HOME"] = "/usr/lib/jvm/java-25-openjdk-amd64"
    log = (WORK_ROOT / "enr-probe-server.log").open("w")
    t0 = time.perf_counter()
    proc = subprocess.Popen(
        ["/usr/lib/jvm/java-25-openjdk-amd64/bin/java",
         f"-Duser.home={ENR_HOME}", "--enable-native-access=ALL-UNNAMED",
         "-cp", cp, "ai.enr.cli.EnrCli", "start", "-c", str(ENR_CONFIG), "--no-web"],
        cwd="/home/petr/git/enr-221126", stdout=log, stderr=subprocess.STDOUT,
        env=env, start_new_session=True)
    deadline = time.time() + 45
    ready = False
    while time.time() < deadline:
        if proc.poll() is not None:
            break
        r = _http(ENR_URL, "/api/v1/status", timeout=2)
        if r.get("ok"):
            ready = True
            break
        time.sleep(0.4)
    return {"proc": proc, "ready": ready,
            "startup_seconds": round(time.perf_counter() - t0, 3),
            "log": str(WORK_ROOT / "enr-probe-server.log")}


def _stop_proc(proc: subprocess.Popen, timeout: float = 15.0) -> None:
    if proc is None or proc.poll() is not None:
        return
    try:
        os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
        proc.wait(timeout=timeout)
    except Exception:
        try:
            os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass


def probe_enr() -> dict:
    srv = _start_enr()
    result = {"backend": "enr", "endpoint": ENR_URL, "model": MODEL_BLOB,
              "startup": {k: v for k, v in srv.items() if k != "proc"}}
    proc = srv["proc"]
    try:
        if not srv["ready"]:
            result["error"] = "ENR isolated server did not start"
            return result
        load = _http(ENR_URL, "/api/v1/models/load",
                     {"path": MODEL_BLOB, "backend": "cuda"}, timeout=180)
        result["load"] = load
        models = _http(ENR_URL, "/api/v1/models", timeout=30).get("json") or {}
        model_id = None
        for m in models.get("models") or []:
            if m.get("state") == "ready":
                model_id = m.get("id")
                break
        result["model_id"] = model_id
        if not model_id:
            result["error"] = "ENR model did not become ready"
            return result
        result["models_after_load"] = models
        # cold first response (materialization/compile)
        cold = _http(ENR_URL, "/api/chat", {
            "model": model_id, "stream": False, "think": False,
            "messages": [{"role": "user", "content": "Reply with exactly OK"}],
            "options": {"temperature": 0.2, "num_predict": 4},
        }, timeout=600)
        result["cold"] = _summarize_ollama(cold)
        warm = []
        for _ in range(3):
            r = _http(ENR_URL, "/api/chat", {
                "model": model_id, "stream": False, "think": False,
                "messages": [{"role": "user", "content": "List the numbers 1 through 5 separated by spaces. Output only numbers."}],
                "options": {"temperature": 0.2, "num_predict": 8},
            }, timeout=600)
            warm.append(_summarize_ollama(r))
        result["warm"] = warm
        result["speed"] = _speed_stats(warm)
        result["streaming"] = _stream_probe(ENR_URL, {
            "model": model_id, "stream": True, "think": False,
            "messages": [{"role": "user", "content": "List the numbers 1 through 5 separated by spaces. Output only numbers."}],
            "options": {"temperature": 0.2, "num_predict": 8},
        }, timeout=600)
        result["native_chat"] = _probe_conversation_light_native(ENR_URL, model_id, timeout=600)
        # OpenAI-compatible endpoint basic check only (full comparison uses native protocol)
        ob = _summarize_openai(_http(ENR_URL, "/v1/chat/completions", {
            "model": model_id, "stream": False, "max_tokens": 4, "temperature": 0.2,
            "chat_template_kwargs": {"enable_thinking": False},
            "messages": [{"role": "user", "content": "Reply with exactly OK"}]}, timeout=600))
        result["openai_basic"] = ob
        result["openai_chat"] = {"basic": ob}
        result["long_context_4k"] = _long_context_probe(ENR_URL, model_id, "ollama", 256, timeout=600)
        result["memory"] = {
            "rss_mib_server": _rss_mib(proc.pid),
            "gpu_used_mib": _gpu_used_mib(),
            "status": _http(ENR_URL, "/api/v1/status", timeout=15).get("json"),
        }
    finally:
        _stop_proc(proc)
        time.sleep(1.0)
    return result


def _start_llama() -> dict:
    env = dict(os.environ)
    env["LD_LIBRARY_PATH"] = LLAMA_LD + ":" + env.get("LD_LIBRARY_PATH", "")
    log_path = WORK_ROOT / "llama-probe-server.log"
    log = log_path.open("w")
    cmd = [LLAMA_BIN, "-m", MODEL_BLOB, "--host", "127.0.0.1", "--port", str(LLAMA_PORT),
           "--ctx-size", str(MODEL["context_length"]), "--parallel", "1",
           "--cache-ram", "0", "--jinja", "-lv", "4"]
    t0 = time.perf_counter()
    proc = subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT, env=env,
                            start_new_session=True)
    deadline = time.time() + 180
    ready = False
    while time.time() < deadline:
        if proc.poll() is not None:
            break
        r = _http(LLAMA_URL, "/health", timeout=2)
        if r.get("ok") and "ok" in (r.get("raw") or ""):
            ready = True
            break
        time.sleep(0.3)
    return {"proc": proc, "ready": ready, "cmd": cmd,
            "startup_seconds": round(time.perf_counter() - t0, 3),
            "log": str(log_path)}


def probe_llamacpp() -> dict:
    srv = _start_llama()
    proc = srv["proc"]
    result = {"backend": "llamacpp", "endpoint": LLAMA_URL, "model": MODEL_BLOB,
              "startup": {k: v for k, v in srv.items() if k != "proc"}}
    try:
        if not srv["ready"]:
            result["error"] = "llama-server did not become ready"
            return result
        props = _http(LLAMA_URL, "/props", timeout=30)
        result["props"] = props.get("json")
        cold = _http(LLAMA_URL, "/v1/chat/completions", {
            "model": MODEL_BLOB, "stream": False, "max_tokens": 16, "temperature": 0.2,
            "chat_template_kwargs": {"enable_thinking": False},
            "messages": [{"role": "user", "content": "Reply with exactly OK"}]}, timeout=900)
        result["cold"] = _summarize_openai(cold)
        warm = []
        for _ in range(3):
            r = _http(LLAMA_URL, "/v1/chat/completions", {
                "model": MODEL_BLOB, "stream": False, "max_tokens": 96, "temperature": 0.2,
                "chat_template_kwargs": {"enable_thinking": False},
                "messages": [{"role": "user", "content": "List the numbers 1 through 20 separated by spaces. Output only numbers."}]},
                timeout=900)
            warm.append(_summarize_openai(r))
        result["warm"] = warm
        result["speed"] = _speed_stats(warm)
        # streaming OpenAI
        r = _http(LLAMA_URL, "/v1/chat/completions", {
            "model": MODEL_BLOB, "stream": True, "max_tokens": 64, "temperature": 0.2,
            "chat_template_kwargs": {"enable_thinking": False},
            "messages": [{"role": "user", "content": "List the numbers 1 through 12 separated by spaces. Output only numbers."}]},
            timeout=900, stream=True)
        result["streaming"] = {k: r.get(k) for k in ("ok", "status", "elapsed_seconds",
                                                      "ttft_seconds", "chunks",
                                                      "finish_reason", "prompt_tokens",
                                                      "completion_tokens")} | {
            "content_preview": str(r.get("content") or "")[:200], "error": r.get("error")}
        result["openai_chat"] = _probe_conversation(LLAMA_URL, MODEL_BLOB, "openai", timeout=1200)
        result["long_context_4k"] = _long_context_probe(LLAMA_URL, MODEL_BLOB, "openai", 4096, timeout=1800)
        result["memory"] = {"rss_mib_server": _rss_mib(proc.pid),
                            "gpu_used_mib": _gpu_used_mib()}
    finally:
        _stop_proc(proc, timeout=20)
        time.sleep(1.0)
    return result


def main():
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="sha,ollama,enr,llamacpp")
    args = ap.parse_args()
    only = [x.strip() for x in args.only.split(",") if x.strip()]
    out_dir = "backends"
    all_results = {"captured_at": utc_now(),
                   "model": {k: MODEL[k] for k in ("display_name", "base_model",
                                                    "benchmark_model_id", "artifact_path",
                                                    "sha256", "size_bytes", "architecture",
                                                    "parameter_count", "quantization",
                                                    "context_length", "native_context_length",
                                                    "temperature", "top_p", "top_k",
                                                    "reasoning", "benchmark_alias_definition")},
                   "baseline_gpu_used_mib": _gpu_used_mib()}
    if "sha" in only:
        print("[qwen38-backends] verifying artifact SHA-256...")
        actual_sha = sha256_file(Path(MODEL_BLOB))
        all_results["artifact_sha256_verified"] = actual_sha
        all_results["artifact_sha256_matches"] = actual_sha == MODEL_SHA256
        print("[qwen38-backends] artifact sha matches:", all_results["artifact_sha256_matches"])
    else:
        prev = read_json(EVIDENCE_ROOT / "backends/backend-comparison.json") or {}
        for k in ("artifact_sha256_verified", "artifact_sha256_matches"):
            if k in prev:
                all_results[k] = prev[k]

    if "ollama" in only:
        print("[qwen38-backends] probing Ollama...")
        all_results["ollama"] = probe_ollama()
        save_qwen_evidence("backends/ollama.json", all_results["ollama"])
        _http(OLLAMA_URL, "/api/generate", {"model": MODEL["benchmark_model_id"], "keep_alive": 0}, timeout=60)
        time.sleep(2)
    else:
        existing = read_json(EVIDENCE_ROOT / "backends/ollama.json")
        if existing: all_results["ollama"] = existing

    if "enr" in only:
        print("[qwen38-backends] probing ENR native...")
        all_results["enr"] = probe_enr()
        save_qwen_evidence("backends/enr.json", all_results["enr"])
        time.sleep(1)
    else:
        existing = read_json(EVIDENCE_ROOT / "backends/enr.json")
        if existing: all_results["enr"] = existing

    if "llamacpp" in only:
        print("[qwen38-backends] probing llama.cpp...")
        all_results["llamacpp"] = probe_llamacpp()
        save_qwen_evidence("backends/llamacpp.json", all_results["llamacpp"])
    else:
        existing = read_json(EVIDENCE_ROOT / "backends/llamacpp.json")
        if existing: all_results["llamacpp"] = existing
    all_results["final_gpu_used_mib"] = _gpu_used_mib()
    save_qwen_evidence("backends/backend-comparison.json", all_results)
    print("[qwen38-backends] done, gpu:", all_results["final_gpu_used_mib"])


if __name__ == "__main__":
    main()
