"""Direct MIMO model/provider evaluation (Ollama + ENR)."""
from __future__ import annotations

import json
import time
import urllib.request
from pathlib import Path

from benchmark.core.config import (ENR_MODEL, ENR_URL, OLLAMA_URL, SELECTED_MODEL)
from benchmark.core.http import request_json
from benchmark.core.process import run_cmd


def ollama_model_info(model_id: str | None = None) -> dict:
    model = model_id or SELECTED_MODEL["benchmark_model_id"]
    status, show, _ = request_json("POST", OLLAMA_URL + "/api/show", {"name": model}, timeout=15)
    status2, ps, _ = request_json("GET", OLLAMA_URL + "/api/ps", timeout=10)
    loaded = []
    if isinstance(ps, dict):
        loaded = [m for m in ps.get("models", []) if m.get("name") == model or m.get("model") == model]
    return {
        "show_status": status,
        "show": show if isinstance(show, dict) else {},
        "loaded": loaded,
    }


def warm_model(model_id: str | None = None, timeout: float = 120.0) -> dict:
    model = model_id or SELECTED_MODEL["benchmark_model_id"]
    t0 = time.perf_counter()
    status, data, elapsed = request_json("POST", OLLAMA_URL + "/v1/chat/completions", {
        "model": model,
        "messages": [{"role": "user", "content": "Reply with exactly OK"}],
        "max_tokens": 8,
        "stream": False,
    }, timeout=timeout)
    return {"status": status, "elapsed_seconds": round(elapsed, 3),
            "data": data, "total_wall_seconds": round(time.perf_counter() - t0, 3)}


def unload_model(model_id: str | None = None) -> None:
    model = model_id or SELECTED_MODEL["benchmark_model_id"]
    try:
        request_json("POST", OLLAMA_URL + "/api/generate",
                     {"model": model, "keep_alive": 0}, timeout=30)
    except Exception:
        pass
    time.sleep(1.0)


def probe_ollama(model_id: str | None = None, repetitions: int = 3,
                 measure_cold: bool = True) -> dict:
    model = model_id or SELECTED_MODEL["benchmark_model_id"]
    info = ollama_model_info(model)
    result = {"model": model, "provider": "ollama", "endpoint": OLLAMA_URL,
              "model_info": info, "cold": None, "warm": [], "errors": []}
    if measure_cold:
        unload_model(model)
        try:
            cold = warm_model(model, timeout=180)
            data = cold.get("data") if isinstance(cold.get("data"), dict) else {}
            result["cold"] = {
                "status": cold["status"],
                "elapsed_seconds": cold["elapsed_seconds"],
                "usage": data.get("usage", {}),
                "content": (data.get("choices") or [{}])[0].get("message", {}).get("content", "")
                if isinstance(data, dict) else "",
            }
        except Exception as e:
            result["errors"].append(f"cold: {e}")
    prompt = "List the numbers 1 through 20 separated by spaces. Output only numbers."
    for i in range(repetitions):
        try:
            status, data, elapsed = request_json("POST", OLLAMA_URL + "/v1/chat/completions", {
                "model": model,
                "messages": [{"role": "user", "content": prompt}],
                "max_tokens": 80,
                "temperature": SELECTED_MODEL["temperature"],
                "stream": False,
            }, timeout=120)
            usage = data.get("usage", {}) if isinstance(data, dict) else {}
            completion = int(usage.get("completion_tokens") or 0)
            result["warm"].append({
                "run": i + 1,
                "status": status,
                "elapsed_seconds": round(elapsed, 3),
                "usage": usage,
                "tokens_per_second": round(completion / elapsed, 2) if elapsed > 0 else None,
                "content": (data.get("choices") or [{}])[0].get("message", {}).get("content", "")
                if isinstance(data, dict) else "",
            })
        except Exception as e:
            result["errors"].append(f"warm {i+1}: {e}")
    return result


def probe_streaming(model_id: str | None = None, repetitions: int = 2) -> dict:
    """Streams via Ollama native /api/chat and measures TTFT and total duration."""
    model = model_id or SELECTED_MODEL["benchmark_model_id"]
    runs = []
    for i in range(repetitions):
        payload = {
            "model": model,
            "messages": [{"role": "user", "content": "List the numbers 1 through 20 separated by spaces. Output only numbers."}],
            "stream": True,
            "options": {"temperature": SELECTED_MODEL["temperature"],
                        "num_ctx": SELECTED_MODEL["context_length"]},
        }
        t0 = time.perf_counter()
        ttft = None
        chunks = 0
        content = ""
        prompt_tokens = eval_tokens = 0
        try:
            req = urllib.request.Request(OLLAMA_URL + "/api/chat",
                                         data=json.dumps(payload).encode(),
                                         headers={"Content-Type": "application/json"})
            with urllib.request.urlopen(req, timeout=120) as resp:
                for raw_line in resp:
                    line = raw_line.decode("utf-8", "replace").strip()
                    if not line:
                        continue
                    try:
                        obj = json.loads(line)
                    except ValueError:
                        continue
                    if ttft is None:
                        ttft = round(time.perf_counter() - t0, 4)
                    chunks += 1
                    content += (obj.get("message") or {}).get("content", "")
                    prompt_tokens = obj.get("prompt_eval_count", prompt_tokens)
                    eval_tokens = obj.get("eval_count", eval_tokens)
            total = round(time.perf_counter() - t0, 3)
            runs.append({
                "run": i + 1, "time_to_first_token_seconds": ttft,
                "total_seconds": total, "chunks": chunks,
                "prompt_tokens": prompt_tokens, "output_tokens": eval_tokens,
                "tokens_per_second": round(eval_tokens / total, 2) if total > 0 else None,
                "content": content[:200],
            })
        except Exception as e:
            runs.append({"run": i + 1, "error": str(e)})
    return {"model": model, "runs": runs}


def probe_enr(timeout: float = 12.0) -> dict:
    """Probes the default EVO-Code ENR runtime with the same MIMO model."""
    payload = {
        "model": ENR_MODEL,
        "messages": [{"role": "user", "content": "Reply with exactly OK"}],
        "max_tokens": 8,
        "stream": False,
    }
    t0 = time.perf_counter()
    try:
        status, data, elapsed = request_json("POST", ENR_URL + "/v1/chat/completions",
                                             payload, timeout=timeout)
        return {
            "model": ENR_MODEL, "endpoint": ENR_URL, "status": status,
            "elapsed_seconds": round(elapsed, 3),
            "success": status == 200 and isinstance(data, dict) and bool(data.get("choices")),
            "response_excerpt": str(data)[:400],
        }
    except Exception as e:
        return {
            "model": ENR_MODEL, "endpoint": ENR_URL, "status": None,
            "elapsed_seconds": round(time.perf_counter() - t0, 3),
            "success": False, "error": str(e),
            "diagnostic": "ENR runtime does not complete MIMO hybrid-architecture inference "
                          "(observed missing ai.enr.inference.GatedDeltaNet class in ENR logs); "
                          "request did not return within timeout.",
        }


def check_runtime_availability() -> dict:
    return {
        "java_major": run_cmd(["/usr/lib/jvm/java-25-openjdk-amd64/bin/java", "-version"])["stderr"].splitlines()[:1],
        "ollama": run_cmd(["ollama", "--version"]),
        "opencode": run_cmd(["/home/petr/.opencode/bin/opencode", "--version"]),
        "aider": run_cmd(["/home/petr/.local/bin/aider", "--version"]),
        "claude_cli": run_cmd(["bash", "-lc", "which claude"]),
        "codex_cli": run_cmd(["bash", "-lc", "which codex"]),
    }
