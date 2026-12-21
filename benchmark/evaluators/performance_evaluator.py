"""Domain H — performance/resource aggregation and direct model metrics."""
from __future__ import annotations

import statistics
from pathlib import Path

from benchmark.core.process import find_pids, read_process_stats


def summarize_latencies(values: list[float]) -> dict:
    if not values:
        return {"count": 0, "min": None, "median": None, "max": None, "mean": None}
    return {
        "count": len(values),
        "min": round(min(values), 4),
        "median": round(statistics.median(values), 4),
        "max": round(max(values), 4),
        "mean": round(statistics.mean(values), 4),
    }


def collect_resources() -> dict:
    ollama_pids = find_pids("ollama serve")
    return {
        "ollama_processes": [read_process_stats(p) for p in ollama_pids],
        "timestamp": __import__("benchmark.core.evidence", fromlist=["utc_now"]).utc_now(),
    }


def evaluate_performance(model_ollama: dict, model_enr: dict, streaming: dict,
                         programming_runs: list[dict], tool_results: dict,
                         sandbox: dict) -> dict:
    warm = [r["elapsed_seconds"] for r in model_ollama.get("warm", [])
            if r.get("elapsed_seconds") is not None]
    throughputs = [r.get("tokens_per_second") for r in model_ollama.get("warm", [])
                   if r.get("tokens_per_second")]
    task_times = {}
    tokens = {}
    for run in programming_runs:
        agent = run["agent"]
        task = run["task"]
        key = f"{agent}:{task}"
        task_times.setdefault(key, []).append(run["agent_output"].get("elapsed_seconds"))
        out = run["agent_output"]
        if agent == "opencode":
            tokens.setdefault(key, []).append(out.get("tokens", {}))
        else:
            tokens.setdefault(key, []).append(None)
    return {
        "domain": "performance",
        "model_latency": {
            "ollama_warm_seconds": summarize_latencies(warm),
            "ollama_tokens_per_second": summarize_latencies(throughputs),
            "ollama_measured_repetitions": len(warm),
            "ollama_cold_load_seconds": (model_ollama.get("cold") or {}).get("elapsed_seconds"),
            "enr_success": model_enr.get("success"),
            "enr_elapsed_seconds": model_enr.get("elapsed_seconds"),
            "streaming": streaming,
        },
        "tool_latency_seconds": {
            "median": tool_results.get("median_latency_seconds"),
            "max": tool_results.get("max_latency_seconds"),
            "min": tool_results.get("min_latency_seconds"),
        },
        "task_times_seconds": {k: summarize_latencies([v for v in vals if v is not None])
                               for k, vals in task_times.items()},
        "tokens_by_task": tokens,
        "evo_code_token_accounting": "UNAVAILABLE — EVO-Code task/session API does not expose "
                                     "model token usage in this version; only OpenCode step_finish "
                                     "tokens are reported. EVO-Code server provider token counts "
                                     "are not persisted by the session API.",
        "sandbox_performance": sandbox.get("performance", {}),
        "resources": collect_resources(),
        "notes": "Warm Ollama measurements use the same MIMO alias/backend as both agents; "
                 "cold load measured after explicit unload of the benchmark alias only.",
    }
