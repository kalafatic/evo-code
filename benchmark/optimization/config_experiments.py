"""Domain K — controlled runtime/provider configuration experiments."""
from __future__ import annotations

import time
from pathlib import Path

from benchmark.core.config import OLLAMA_URL, SELECTED_MODEL
from benchmark.core.http import request_json
from benchmark.adapters.model_provider import probe_enr, probe_ollama, probe_streaming
from benchmark.adapters.opencode import run_opencode_task
from benchmark.environments.workspace_manager import prepare_fixture


def context_limit_experiment() -> dict:
    """Controlled test: 4096 default context vs 16384 benchmark alias."""
    long_prompt = "Summarize this repeated log safely: " + ("alpha beta gamma " * 2600)
    results = {}
    for label, model in (("default_4096", SELECTED_MODEL["ollama_source_model"]),
                         ("alias_16384", SELECTED_MODEL["benchmark_model_id"])):
        t0 = time.perf_counter()
        try:
            status, data, elapsed = request_json("POST", OLLAMA_URL + "/v1/chat/completions", {
                "model": model,
                "messages": [{"role": "user", "content": long_prompt}],
                "max_tokens": 32,
                "stream": False,
            }, timeout=120)
            results[label] = {
                "model": model, "status": status, "elapsed_seconds": round(elapsed, 3),
                "success": status == 200 and isinstance(data, dict) and "choices" in data,
                "response_excerpt": str(data)[:300],
            }
        except Exception as e:
            results[label] = {
                "model": model, "status": None,
                "elapsed_seconds": round(time.perf_counter() - t0, 3),
                "success": False, "error": str(e)[:500],
            }
    results["expected_effect"] = ("Default 4096 context rejects ~5k-token agent prompts; "
                                  "16384 alias succeeds.")
    results["hypothesis_supported"] = bool(
        not results["default_4096"].get("success") and results["alias_16384"].get("success")
    )
    return results


def temperature_experiment(repetitions: int = 3) -> dict:
    prompt = "Return only the integer 42."
    out = {}
    for label, temp in (("temp_0_0", 0.0), ("temp_0_2", 0.2)):
        runs = []
        for i in range(repetitions):
            try:
                status, data, elapsed = request_json("POST", OLLAMA_URL + "/v1/chat/completions", {
                    "model": SELECTED_MODEL["benchmark_model_id"],
                    "messages": [{"role": "user", "content": prompt}],
                    "max_tokens": 8,
                    "temperature": temp,
                    "stream": False,
                }, timeout=90)
                content = ""
                if isinstance(data, dict) and data.get("choices"):
                    content = data["choices"][0].get("message", {}).get("content", "")
                runs.append({"run": i + 1, "status": status,
                             "elapsed_seconds": round(elapsed, 3),
                             "content": content.strip(),
                             "correct": content.strip() == "42"})
            except Exception as e:
                runs.append({"run": i + 1, "error": str(e)[:300], "correct": False})
        out[label] = {
            "temperature": temp,
            "runs": runs,
            "success_rate": round(sum(1 for r in runs if r.get("correct")) / len(runs), 3),
            "median_seconds": sorted([r.get("elapsed_seconds", 0) for r in runs])[len(runs)//2],
        }
    return out


def opencode_context_experiment() -> dict:
    """Reproduces OpenCode + original 4096-context model vs benchmark 16384 alias."""
    result = {}
    for label, model in (("default_4096", SELECTED_MODEL["ollama_source_model"]),
                         ("alias_16384", SELECTED_MODEL["benchmark_model_id"])):
        # Use an existing tiny fixture directory; prompt has no tools needed.
        ws = Path("/tmp/opencode/evo-bench/opencode-context-probe")
        ws.mkdir(parents=True, exist_ok=True)
        (ws / "README.md").write_text("probe\n", encoding="utf-8")
        res = run_opencode_task(ws, "Reply with exactly OK and do not use tools.",
                                timeout=60, model_id=model)
        result[label] = {
            "model": f"ollama/{model}",
            "elapsed_seconds": res["elapsed_seconds"],
            "returncode": res["returncode"],
            "error": res.get("error", ""),
            "text": res.get("text", ""),
            "tokens": res.get("tokens"),
            "success": res["returncode"] == 0 and "OK" in (res.get("text") or "")
                       and not res.get("error"),
        }
    result["conclusion"] = ("Default MIMO model context is 4096 in Ollama; OpenCode's system "
                            "prompt is ~7794 tokens, so 4096 fails. The benchmark alias keeps the "
                            "same GGUF blob with num_ctx=16384 and succeeds.")
    return result
