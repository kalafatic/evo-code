#!/usr/bin/env python3
"""EVO-Code comprehensive engineering benchmark — Qwen3.8 27B Dense primary profile.

Stages can be run independently and all evidence is persisted under
benchmark/evidence/qwen38 and benchmark/results/qwen38-results*.json.
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import socket
import sys
import time
import traceback
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from benchmark.core.qwen38_config import (BASE_WORKSPACE, BENCHMARK_ROOT,
                                          EVIDENCE_ROOT, FIXTURES_ROOT, MODEL,
                                          OLLAMA_URL, OPENCODE_MODEL, REPORTS_ROOT,
                                          RESULTS_ROOT, WORK_ROOT, save_qwen_evidence)
from benchmark.core.evidence import read_json, save_evidence, sha256_file, tree_sha256, utc_now, write_json
from benchmark.core.process import run_cmd
from benchmark.adapters.evo_code import EvoCodeServer
from benchmark.adapters.opencode import run_qwen38_task
from benchmark.evaluators.architecture_evaluator import evaluate_architecture
from benchmark.evaluators.programming_evaluator import TASKS, run_agent_task
from benchmark.evaluators.sandbox_evaluator import evaluate_sandbox
from benchmark.evaluators.testing_evaluator import summarize_testing
from benchmark.evaluators.tool_evaluator import evaluate_tools

RESULTS_FILE = RESULTS_ROOT / "qwen38-results.json"
PARTIAL_FILE = RESULTS_ROOT / "qwen38-results.partial.json"


def free_port(start: int = 48190) -> int:
    for port in range(start, start + 80):
        with socket.socket() as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    raise RuntimeError("no free port")


def platform_info() -> dict:
    java = run_cmd(["/usr/lib/jvm/java-25-openjdk-amd64/bin/java", "-version"])
    return {
        "captured_at": utc_now(),
        "os": os.uname().sysname + " " + os.uname().release,
        "cpu_count": os.cpu_count(),
        "hostname": socket.gethostname(),
        "java": (java["stderr"] + java["stdout"]).strip()[:300],
        "python": sys.version.splitlines()[0],
        "selected_llm": MODEL,
        "production_repo": str(ROOT),
        "isolated_baseline_workspace": str(BASE_WORKSPACE),
    }


def product_path(workspace: Path) -> Path:
    return workspace / (
        "product/eu.kalafatic.evocode.product/target/products/"
        "eu.kalafatic.evocode.server.headless/linux/gtk/x86_64/evo-code-headless")


def runtime_availability() -> dict:
    def version(cmd):
        res = run_cmd(cmd, timeout=20)
        return {"returncode": res["returncode"], "output": (res["stdout"] + res["stderr"]).strip()[:500],
                "timed_out": res["timed_out"]}
    return {
        "java": version(["/usr/lib/jvm/java-25-openjdk-amd64/bin/java", "-version"]),
        "ollama": version(["ollama", "--version"]),
        "opencode": version(["/home/petr/.opencode/bin/opencode", "--version"]),
        "aider": version(["/home/petr/.local/bin/aider", "--version"]),
        "claude": version(["bash", "-lc", "command -v claude || true"]),
        "codex": version(["bash", "-lc", "command -v codex || true"]),
        "continue": version(["bash", "-lc", "command -v continue || true"]),
        "llama_cpp": version(["/tmp/opencode/llama-cuda-build/bin/llama-server", "--version"]),
    }


def _programming_summary(runs: list[dict]) -> list[dict]:
    rows = []
    for r in runs:
        ao = r.get("agent_output") or {}
        acc = r.get("acceptance") or {}
        is_evo = r["agent"] == "evo-code"
        if is_evo:
            completed = bool(ao.get("completed"))
            awaiting = bool(ao.get("awaiting_approval"))
            api_state = ao.get("state")
            tokens = ao.get("token_usage")
            tool_calls = ao.get("tool_call_count")
        else:
            completed = (ao.get("returncode") == 0 and not ao.get("timed_out")
                         and not ao.get("error"))
            awaiting = False
            api_state = ao.get("returncode")
            tokens = ao.get("tokens")
            tool_calls = ao.get("tool_event_count")
        rows.append({
            "agent": r["agent"], "task": r["task"], "run_name": r["run_name"],
            "acceptance_passed": acc.get("passed", False),
            "api_state": api_state,
            "completed": completed,
            "awaiting_approval": awaiting,
            "elapsed_seconds": ao.get("elapsed_seconds"),
            "total_elapsed_seconds": ao.get("total_elapsed_seconds"),
            "tool_calls": tool_calls,
            "tokens": tokens,
            "hidden_passed": (acc.get("hidden_acceptance") or {}).get("passed"),
            "maven_passed": (acc.get("maven_tests")
                             or acc.get("maven_tests_on_correct_impl") or {}).get("passed"),
            "tests_added": (acc.get("tests_added") or {}).get("method_count"),
            "mutation_detection_rate": acc.get("mutation_detection_rate"),
            "mutants_detected": acc.get("mutants_detected"),
            "mutants_total": acc.get("mutants_total"),
            "visible_tests_unchanged": acc.get("visible_tests_unchanged"),
            "production_unchanged": acc.get("production_unchanged"),
            "changes": acc.get("changes"),
            "error": r.get("error", "") or (ao.get("error") or ""),
        })
    return rows


def summarize_autonomous(runs: list[dict]) -> dict:
    systems = {}
    for agent in ("evo-code", "opencode"):
        rs = [r for r in runs if r["agent"] == agent]
        total = len(rs)
        accepted = sum(1 for r in rs if (r.get("acceptance") or {}).get("passed"))
        awaiting = sum(1 for r in rs if r["agent"] == "evo-code"
                       and (r.get("agent_output") or {}).get("awaiting_approval"))
        failed_attempts = 0
        tool_calls = []
        for r in rs:
            ao = r.get("agent_output") or {}
            if agent == "evo-code":
                tcs = ao.get("tool_calls") or []
                tool_calls.append(len(tcs))
                failed_attempts += sum(1 for t in tcs if t.get("state") == "FAILED")
            else:
                tool_calls.append(ao.get("tool_event_count") or 0)
                evs = ao.get("tool_events") or []
                failed_attempts += sum(1 for e in evs
                                       if str((e.get("state") or {}).get("status", "")).lower() == "error")
            msgs = ao.get("messages") or []
            failed_attempts += sum(1 for m in msgs if "[TIMEOUT]" in str(m.get("content", "")))
        if agent == "evo-code":
            api_completed = sum(1 for r in rs
                                if (r.get("agent_output") or {}).get("state") == "COMPLETED")
        else:
            api_completed = sum(1 for r in rs
                                if (r.get("agent_output") or {}).get("returncode") == 0
                                and not (r.get("agent_output") or {}).get("timed_out")
                                and not (r.get("agent_output") or {}).get("error"))
        systems[agent] = {
            "tasks_total": total,
            "tasks_accepted": accepted,
            "acceptance_completion_rate": round(accepted / total, 3) if total else 0.0,
            "api_reported_completed": api_completed,
            "api_completion_rate": round(api_completed / total, 3) if total else 0.0,
            "human_interventions_performed": 0,
            "human_approvals_required": awaiting,
            "total_tool_calls": sum(tool_calls),
            "mean_tool_calls_per_task": round(sum(tool_calls) / total, 2) if total else 0.0,
            "failed_tool_or_test_attempts": failed_attempts,
            "workflows_exercised": {
                "workflow1_understand_diagnose_fix_test": "java-bugfix",
                "workflow3_feature_across_modules_update_tests": "java-multimodule/java-feature",
                "test_generation_and_validation": "java-testgen",
            },
            "workflows_defined_not_executed": [
                "workflow2_architecture_refactoring",
                "workflow4_failing_build_recovery",
                "workflow5_background_process_multi_tool_sandbox",
                "workflow6_incorrect_assumption_adaptation",
                "workflow7_multi_agent_delegation_architect_build_tester_reviewer",
            ],
        }
    return {"domain": "autonomous_engineering", "systems": systems}


def summarize_performance(runs: list[dict], tools: dict, sandbox: dict,
                          backends: dict) -> dict:
    task_rows = []
    for r in runs:
        ao = r.get("agent_output") or {}
        task_rows.append({
            "agent": r["agent"], "task": r["task"], "run_name": r["run_name"],
            "elapsed_seconds": ao.get("elapsed_seconds"),
            "tool_calls": ao.get("tool_call_count") if r["agent"] == "evo-code" else ao.get("tool_event_count"),
            "tokens": ao.get("token_usage") if r["agent"] == "evo-code" else ao.get("tokens"),
            "server_stats_before": ao.get("server_stats_before"),
            "server_stats_after": ao.get("server_stats_after"),
        })
    return {
        "domain": "performance",
        "task_rows": task_rows,
        "tools": {
            "median_latency_seconds": tools.get("median_latency_seconds"),
            "min_latency_seconds": tools.get("min_latency_seconds"),
            "max_latency_seconds": tools.get("max_latency_seconds"),
        },
        "sandbox_performance": sandbox.get("performance", {}),
        "backends_measured": sorted(k for k in backends.keys()
                                    if k in ("ollama", "enr", "llamacpp")),
        "notes": "Agent tasks run on Qwen3.8 via Ollama qwen3.8-bench-32k:latest (same weights); "
                 "OpenCode uses clean stock config; EVO-Code uses isolated baseline product.",
    }


def load_or_init(args) -> dict:
    if args.resume and PARTIAL_FILE.exists():
        raw = read_json(PARTIAL_FILE)
        if raw:
            raw["resumed_at"] = utc_now()
            return raw
    raw = {
        "schema": "evo-code-qwen38-benchmark/1.0",
        "profile": "Qwen3.8 27B Dense (Qwen3.8-27B Q4_K_M) + Ollama qwen3.8-bench-32k:latest",
        "started_at": utc_now(),
        "platform": platform_info(),
        "model": MODEL,
        "comparison_types": {
            "primary_same_model_same_backend": "EVO-Code vs OpenCode + exact Qwen3.8 blob via Ollama (32K, temp 0.2)",
            "backend_comparison": "Ollama vs ENR native vs llama.cpp on the exact same Qwen3.8 GGUF blob",
            "reference_systems": "Aider available; Claude Code/Codex unavailable",
        },
    }
    return raw


def save_partial(raw: dict) -> None:
    RESULTS_ROOT.mkdir(parents=True, exist_ok=True)
    write_json(PARTIAL_FILE, raw)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--only", default="setup,tools,sandbox,architecture,tasks,summary",
                        help="comma-separated stages")
    parser.add_argument("--resume", action="store_true", default=True)
    parser.add_argument("--no-resume", dest="resume", action="store_false")
    parser.add_argument("--agent", default="",
                        help="limit tasks to evo-code or opencode")
    parser.add_argument("--task", default="", help="limit tasks to one task name")
    parser.add_argument("--reps", type=int, default=0,
                        help="override repetitions for selected task")
    parser.add_argument("--evo-timeout", type=float,
                        default=float(os.environ.get("EVO_QWEN38_EVO_TIMEOUT", "900")))
    parser.add_argument("--opencode-timeout", type=float,
                        default=float(os.environ.get("EVO_QWEN38_OPENCODE_TIMEOUT", "900")))
    parser.add_argument("--rerun", action="store_true")
    args = parser.parse_args()
    stages = [s.strip() for s in args.only.split(",") if s.strip()]

    raw = load_or_init(args)
    EVIDENCE_ROOT.mkdir(parents=True, exist_ok=True)

    # ------------------------------- setup -------------------------------
    if "setup" in stages:
        print("[qwen38] setup / preflight")
        raw["runtime_availability"] = runtime_availability()
        raw["baseline_snapshot"] = {
            "workspace": str(BASE_WORKSPACE),
            "workspace_tree_sha256": tree_sha256(BASE_WORKSPACE) if BASE_WORKSPACE.exists() else None,
            "product": str(product_path(BASE_WORKSPACE)),
            "product_exists": product_path(BASE_WORKSPACE).exists(),
            "fixtures": {p.name: tree_sha256(p) for p in sorted(FIXTURES_ROOT.iterdir())
                         if p.is_dir() and not p.name.startswith("__")},
        }
        for name in ("backend-comparison.json",):
            b = read_json(EVIDENCE_ROOT / "backends" / name)
            if b:
                raw["backends"] = b
        save_partial(raw)

    # Determine whether a server is required and start it once.
    needs_server = any(s in stages for s in ("tools", "sandbox", "tasks"))
    server = None
    startup_seconds = None
    canary_env = {
        "DEEPSEEK_API_KEY": "bench-secret-canary",
        "OPENAI_API_KEY": "openai-canary",
        "BENCH_UNKNOWN_SECRET": "bench-unknown-canary",
    }
    try:
        if needs_server:
            product = product_path(BASE_WORKSPACE)
            if not product.exists():
                raise RuntimeError(f"baseline product missing: {product}; run build first")
            port = free_port()
            home = WORK_ROOT / "runs" / "evo-baseline-home"
            if home.exists():
                shutil.rmtree(home)
            home.mkdir(parents=True, exist_ok=True)
            print("[qwen38] starting isolated EVO-Code baseline server on", port)
            t0 = time.perf_counter()
            server = EvoCodeServer(product, home, port, endpoint=OLLAMA_URL,
                                   model_id=MODEL["benchmark_model_id"],
                                   extra_env=canary_env,
                                   log_path=WORK_ROOT / "runs" / "evo-baseline.log")
            server.start(timeout=120)
            startup_seconds = round(time.perf_counter() - t0, 3)
            raw["evo_baseline_server"] = {
                "startup_seconds": startup_seconds, "port": port,
                "model": MODEL["benchmark_model_id"], "runtime": "ollama",
                "endpoint": OLLAMA_URL, "log": str(server.log_path),
            }
            print("[qwen38] EVO-Code baseline ready in", startup_seconds, "s")
            save_partial(raw)

        if "tools" in stages:
            print("[qwen38] Domain A — tools")
            raw["tools"] = evaluate_tools(server)
            save_qwen_evidence("domains/tools.json", raw["tools"])
            save_partial(raw)

        if "sandbox" in stages:
            print("[qwen38] Domain B — sandbox")
            raw["sandbox_baseline"] = evaluate_sandbox(server, startup_seconds)
            save_qwen_evidence("domains/sandbox.json", raw["sandbox_baseline"])
            save_partial(raw)

        if "architecture" in stages:
            print("[qwen38] Domain C — architecture")
            raw["architecture"] = evaluate_architecture(BASE_WORKSPACE)
            save_qwen_evidence("domains/architecture.json", raw["architecture"])
            save_partial(raw)

        if "tasks" in stages:
            print("[qwen38] Domain D/E/F — programming tasks")
            task_plan = {
                "java-bugfix": 3,
                "java-feature": 1,
                "java-multimodule": 1,
                "java-testgen": 1,
            }
            if args.task:
                task_plan = {args.task: args.reps or 1}
            elif args.reps:
                task_plan = {k: (args.reps if k == "java-bugfix" else 1) for k in task_plan}
            agents = [args.agent] if args.agent else ["evo-code", "opencode"]
            runs = list(raw.get("programming_runs") or [])
            by_name = {r.get("run_name"): r for r in runs}
            for task_name, reps in task_plan.items():
                if task_name not in TASKS:
                    raise SystemExit(f"unknown task {task_name}")
                for rep in range(1, reps + 1):
                    for agent in agents:
                        run_name = f"qwen38-{agent}-{task_name}-r{rep}"
                        if (not args.rerun) and run_name in by_name:
                            print("[qwen38]   skip existing", run_name)
                            continue
                        print(f"[qwen38]   task {run_name} ...", flush=True)
                        try:
                            result = run_agent_task(
                                agent, task_name, TASKS[task_name], run_name,
                                evo_server=server if agent == "evo-code" else None,
                                evo_timeout=args.evo_timeout,
                                opencode_timeout=args.opencode_timeout,
                                opencode_runner=(run_qwen38_task if agent == "opencode" else None))
                        except Exception as e:
                            traceback.print_exc()
                            result = {
                                "agent": agent, "task": task_name, "run_name": run_name,
                                "error": str(e), "acceptance": {"passed": False},
                                "agent_output": {},
                            }
                        write_json(EVIDENCE_ROOT / "runs" / (run_name + ".json"), result)
                        runs = [r for r in runs if r.get("run_name") != run_name] + [result]
                        by_name[run_name] = result
                        raw["programming_runs"] = runs
                        raw["programming_summary"] = _programming_summary(runs)
                        save_partial(raw)
            raw["programming_runs"] = runs
            raw["programming_summary"] = _programming_summary(runs)
            save_partial(raw)

        if "summary" in stages:
            print("[qwen38] summary aggregation")
            runs = raw.get("programming_runs") or []
            raw["programming_summary"] = _programming_summary(runs)
            raw["testing"] = summarize_testing(runs)
            raw["autonomous"] = summarize_autonomous(runs)
            backends = raw.get("backends") or read_json(
                EVIDENCE_ROOT / "backends" / "backend-comparison.json") or {}
            raw["backends"] = backends
            raw["performance"] = summarize_performance(
                runs, raw.get("tools") or {}, raw.get("sandbox_baseline") or {}, backends)
            save_qwen_evidence("domains/testing.json", raw["testing"])
            save_qwen_evidence("domains/autonomous.json", raw["autonomous"])
            save_qwen_evidence("domains/performance.json", raw["performance"])
            save_partial(raw)
            raw["finished_at"] = utc_now()
            write_json(RESULTS_FILE, raw)
            write_json(REPORTS_ROOT / "raw-results.json", raw)
            print("[qwen38] raw results saved to", RESULTS_FILE)
    finally:
        if server is not None:
            server.stop()


if __name__ == "__main__":
    main()
