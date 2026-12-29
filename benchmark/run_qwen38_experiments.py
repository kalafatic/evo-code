#!/usr/bin/env python3
"""Controlled configuration experiments for Qwen3.8 on EVO-Code."""
from __future__ import annotations

import argparse
import json
import shutil
import time
import urllib.request
from pathlib import Path

from benchmark.core.qwen38_config import (BASE_WORKSPACE, EVIDENCE_ROOT, MODEL,
                                          OLLAMA_URL, RESULTS_ROOT, WORK_ROOT,
                                          save_qwen_evidence)
from benchmark.core.evidence import read_json, save_evidence, utc_now, write_json
from benchmark.adapters.evo_code import EvoCodeServer
from benchmark.evaluators.programming_evaluator import TASKS, run_agent_task
from benchmark.run_qwen38_benchmark import free_port, product_path

RAW = RESULTS_ROOT / "qwen38-results.partial.json"


def _http(base: str, path: str, body, timeout: float = 900.0):
    data = json.dumps(body).encode()
    req = urllib.request.Request(base + path, data=data, method="POST")
    req.add_header("Content-Type", "application/json")
    t0 = time.perf_counter()
    with urllib.request.urlopen(req, timeout=timeout) as r:
        raw = r.read().decode("utf-8", "replace")
    obj = json.loads(raw) if raw.strip().startswith("{") else None
    return obj, round(time.perf_counter() - t0, 3)


def context_experiment() -> dict:
    key = "MARKER-4192"
    unit = "Routine engineering archive record with build status notes. "
    filler = unit * 700  # ~39k chars, roughly 6.4k Qwen tokens
    prompt = (f"The marker at the beginning of this archive is {key}.\n\n"
              + filler + "\n\nQuestion: What is the marker at the beginning of this archive? "
              "Reply with the marker only. Do not explain.")
    models = ["qwen3.8:latest", "qwen3.8-8k:latest", "qwen3.8-16k:latest",
              "qwen3.8-bench-32k:latest"]
    out = {"prompt_chars": len(prompt), "target_tokens_approx": 6000,
           "marker": key, "runs": {}, "captured_at": utc_now()}
    for model in models:
        # Unload previous model tag to avoid multiple 17GB model loads resident.
        try:
            _http(OLLAMA_URL, "/api/generate", {"model": model, "keep_alive": 0}, timeout=60)
        except Exception:
            pass
        time.sleep(1.0)
        try:
            obj, elapsed = _http(OLLAMA_URL, "/api/chat", {
                "model": model, "stream": False, "think": False,
                "messages": [{"role": "user", "content": prompt}],
                "options": {"temperature": 0.0, "num_predict": 32},
            }, timeout=900)
            msg = (obj or {}).get("message") or {}
            content = msg.get("content") or ""
            out["runs"][model] = {
                "model": model, "elapsed_seconds": elapsed,
                "prompt_tokens": (obj or {}).get("prompt_eval_count"),
                "completion_tokens": (obj or {}).get("eval_count"),
                "done_reason": (obj or {}).get("done_reason"),
                "content": content[:200],
                "answer_contains_marker": key in content,
                "success": key in content,
            }
        except Exception as e:
            out["runs"][model] = {"model": model, "success": False,
                                  "error": repr(e)}
        time.sleep(1.0)
    try:
        _http(OLLAMA_URL, "/api/generate", {"model": "qwen3.8-bench-32k:latest", "keep_alive": 0}, timeout=60)
    except Exception:
        pass
    return out


def reasoning_experiment(mode: str, timeout: float = 900.0) -> dict:
    """Runs java-bugfix once with an EVO-Code runtime reasoning configuration."""
    task = TASKS["java-bugfix"]
    port = free_port(48220)
    home = WORK_ROOT / "runs" / f"evo-reasoning-{mode}-home"
    if home.exists():
        shutil.rmtree(home)
    home.mkdir(parents=True, exist_ok=True)
    canary_env = {}
    cfg = {}
    if mode != "default":
        cfg["reasoning"] = mode  # disabled | low
    server = EvoCodeServer(product_path(BASE_WORKSPACE), home, port,
                           endpoint=OLLAMA_URL, model_id=MODEL["benchmark_model_id"],
                           runtime_configuration=cfg, extra_env=canary_env,
                           log_path=WORK_ROOT / "runs" / f"evo-reasoning-{mode}.log")
    t0 = time.perf_counter()
    server.start(timeout=120)
    startup = round(time.perf_counter() - t0, 3)
    run_name = f"qwen38-evo-code-java-bugfix-reasoning-{mode}"
    try:
        result = run_agent_task("evo-code", "java-bugfix", task, run_name,
                                evo_server=server, evo_timeout=timeout)
        write_json(EVIDENCE_ROOT / "runs" / (run_name + ".json"), result)
        ao = result.get("agent_output") or {}
        acc = result.get("acceptance") or {}
        return {
            "mode": mode, "runtime_configuration": cfg, "startup_seconds": startup,
            "run_name": run_name, "acceptance_passed": acc.get("passed", False),
            "hidden_passed": (acc.get("hidden_acceptance") or {}).get("passed"),
            "maven_passed": (acc.get("maven_tests") or {}).get("passed"),
            "state": ao.get("state"), "elapsed_seconds": ao.get("elapsed_seconds"),
            "tool_calls": ao.get("tool_call_count"),
            "token_usage": ao.get("token_usage"),
            "error": result.get("error", ""),
            "evidence": str(EVIDENCE_ROOT / "runs" / (run_name + ".json")),
        }
    finally:
        server.stop()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--only", default="context,reasoning")
    parser.add_argument("--reasoning-modes", default="disabled,low")
    parser.add_argument("--timeout", type=float, default=900.0)
    args = parser.parse_args()
    stages = [s.strip() for s in args.only.split(",") if s.strip()]
    raw = read_json(RAW) or {}
    experiments = raw.get("config_experiments") or {}
    if "context" in stages:
        print("[qwen38-exp] context window experiment")
        experiments["context_window"] = context_experiment()
        save_qwen_evidence("config/context-window.json", experiments["context_window"])
    if "reasoning" in stages:
        print("[qwen38-exp] EVO-Code reasoning mode experiment")
        runs = {}
        if (experiments.get("reasoning") or {}).get("default"):
            runs["default"] = experiments["reasoning"]["default"]
        else:
            # Use the baseline java-bugfix run if available.
            baseline = next((r for r in (raw.get("programming_runs") or [])
                             if r.get("run_name") == "qwen38-evo-code-java-bugfix-r1"), None)
            if baseline:
                ao = baseline.get("agent_output") or {}
                acc = baseline.get("acceptance") or {}
                runs["default"] = {
                    "mode": "default", "runtime_configuration": {},
                    "run_name": baseline.get("run_name"),
                    "acceptance_passed": acc.get("passed", False),
                    "hidden_passed": (acc.get("hidden_acceptance") or {}).get("passed"),
                    "maven_passed": (acc.get("maven_tests") or {}).get("passed"),
                    "state": ao.get("state"), "elapsed_seconds": ao.get("elapsed_seconds"),
                    "tool_calls": ao.get("tool_call_count"),
                    "token_usage": ao.get("token_usage"), "error": baseline.get("error", ""),
                    "evidence": str(EVIDENCE_ROOT / "runs/qwen38-evo-code-java-bugfix-r1.json"),
                }
        for mode in [m.strip() for m in args.reasoning_modes.split(",") if m.strip()]:
            print("[qwen38-exp]   reasoning", mode)
            runs[mode] = reasoning_experiment(mode, timeout=args.timeout)
        experiments["reasoning"] = runs
        save_qwen_evidence("config/reasoning-modes.json", runs)
    raw["config_experiments"] = experiments
    save_qwen_evidence("config/experiments.json", experiments)
    raw["config_experiments_updated_at"] = utc_now()
    write_json(RAW, raw)
    print("[qwen38-exp] done")


if __name__ == "__main__":
    main()
