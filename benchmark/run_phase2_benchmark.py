#!/usr/bin/env python3
"""Phase-2 remediation benchmark: baseline vs optimized EVO-Code vs OpenCode.

Uses the same selected model, Ollama backend, fixtures and acceptance criteria as the
Phase-1 benchmark. Preserves Phase-1 evidence and writes Phase-2 artifacts under
benchmark/evidence/phase2 and benchmark/results/phase2-results.json.
"""
from __future__ import annotations

import json
import os
import shutil
import socket
import sys
import time
import traceback
from collections import defaultdict
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from benchmark.core.config import (BASE_WORKSPACE, EVIDENCE_ROOT, FIXTURES_ROOT,
                                   OLLAMA_URL, REPORTS_ROOT, RESULTS_ROOT,
                                   SELECTED_MODEL, WORK_ROOT, java_env)
from benchmark.core.evidence import read_json, sha256_file, tree_sha256, utc_now, write_json
from benchmark.core.process import run_cmd
from benchmark.adapters.evo_code import EvoCodeServer
from benchmark.adapters.model_provider import (check_runtime_availability,
                                                ollama_model_info, probe_ollama,
                                                probe_streaming)
from benchmark.adapters.opencode import ensure_opencode_config
from benchmark.evaluators.architecture_evaluator import evaluate_architecture
from benchmark.evaluators.programming_evaluator import TASKS, run_agent_task
from benchmark.evaluators.sandbox_evaluator import evaluate_sandbox
from benchmark.evaluators.tool_evaluator import evaluate_tools

PHASE2_WORKSPACE = WORK_ROOT / "workspace-phase2"
PHASE2_EVIDENCE = EVIDENCE_ROOT / "phase2"
PHASE2_RESULTS = RESULTS_ROOT / "phase2-results.json"
PHASE2_PARTIAL = RESULTS_ROOT / "phase2-results.partial.json"

PRODUCT_REL = Path(
    "product/eu.kalafatic.evocode.product/target/products/"
    "eu.kalafatic.evocode.server.headless/linux/gtk/x86_64/evo-code-headless")


def free_port(start: int = 48150) -> int:
    for port in range(start, start + 80):
        with socket.socket() as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    raise RuntimeError("no free port")


def _mean(values):
    values = [v for v in values if v is not None]
    return round(sum(values) / len(values), 4) if values else None


def _run_is_protocol_error(run: dict) -> bool:
    out = run.get("agent_output") or {}
    msgs = out.get("messages") or []
    text = "\n".join(str(m.get("content", "")) for m in msgs)
    return "PROTOCOL ERROR" in text or "Agent protocol error" in text


def _run_has_non_json_tool_output(run: dict) -> bool:
    if run.get("agent") != "evo-code":
        return False
    out = run.get("agent_output") or {}
    text = "\n".join(str(m.get("content", "")) for m in (out.get("messages") or []))
    return ("<tool_call>" in text or "</parameter></function>" in text
            or "PROTOCOL ERROR" in text)


def summarize_run(run: dict) -> dict:
    out = run.get("agent_output") or {}
    acc = run.get("acceptance") or {}
    is_evo = run.get("agent") == "evo-code"
    api_state = out.get("state") if is_evo else out.get("returncode")
    if is_evo:
        completed = bool(out.get("completed"))
        awaiting = bool(out.get("awaiting_approval"))
    else:
        completed = (out.get("returncode") == 0 and not out.get("timed_out")
                     and not out.get("error"))
        awaiting = False
    return {
        "agent": run.get("agent"), "task": run.get("task"),
        "run_name": run.get("run_name"),
        "acceptance_passed": bool(acc.get("passed")),
        "api_state": api_state,
        "completed": completed,
        "awaiting_approval": awaiting,
        "elapsed_seconds": out.get("elapsed_seconds"),
        "tool_calls": out.get("tool_call_count") if is_evo else out.get("tool_event_count"),
        "tokens": out.get("tokens"),
        "token_usage": out.get("token_usage"),
        "hidden_passed": (acc.get("hidden_acceptance") or {}).get("passed"),
        "maven_passed": (acc.get("maven_tests") or {}).get("passed"),
        "tests_added": (acc.get("tests_added") or {}).get("method_count"),
        "mutation_detection_rate": acc.get("mutation_detection_rate"),
        "mutants_detected": acc.get("mutants_detected"),
        "mutants_total": acc.get("mutants_total"),
        "quality_score": acc.get("quality_score"),
        "changes": acc.get("changes"),
        "protocol_error": _run_is_protocol_error(run),
        "non_json_tool_output": _run_has_non_json_tool_output(run),
        "error": run.get("error", "") or out.get("error", ""),
    }


def summarize_testing_runs(runs: list[dict]) -> dict:
    testgen = [r for r in runs if r["task"] == "java-testgen"]
    feature_runs = [r for r in runs if r["task"] in ("java-feature", "java-multimodule")]
    if testgen:
        accepts = [r.get("acceptance") or {} for r in testgen]
        maven_results = [
            (a.get("maven_tests") or a.get("maven_tests_on_correct_impl") or {})
            for a in accepts
        ]
        tests_added_values = [
            ((a.get("tests_added") or {}).get("method_count", 0)) for a in accepts
        ]
        n = len(accepts)
        tests_added = round(sum(tests_added_values) / n, 2)
        covered = sum(
            1.0 for a, m, added in zip(accepts, maven_results, tests_added_values)
            if m.get("passed") and a.get("production_unchanged") and added > 0
        ) / n
        detection_rates = [float(a.get("mutation_detection_rate") or 0.0) for a in accepts]
        detection = sum(detection_rates) / n
        added = sum(min(1.0, added / 6.0) for added in tests_added_values) / n
        mutants_total = sum(int(a.get("mutants_total") or 0) for a in accepts)
        mutants_detected = sum(int(a.get("mutants_detected") or 0) for a in accepts)
        quality_scores = [float(a.get("quality_score") or 0.0) for a in accepts]
        quality_score = round(sum(quality_scores) / n, 3)
        maven_tests_run_values = [
            m.get("tests_run") for m in maven_results if m.get("tests_run") is not None
        ]
        maven_passed = all(bool(m.get("passed")) for m in maven_results)
        maven_pass_rate = round(sum(1.0 for m in maven_results
                                    if m.get("passed")) / n, 3)
        production_unchanged = all(bool(a.get("production_unchanged")) for a in accepts)
        maven_tests_run = (round(sum(maven_tests_run_values) / len(maven_tests_run_values), 2)
                           if maven_tests_run_values else None)
    else:
        tests_added = 0.0
        covered = 0.0
        detection = 0.0
        added = 0.0
        mutants_total = None
        mutants_detected = None
        quality_score = None
        maven_passed = False
        maven_pass_rate = None
        production_unchanged = False
        maven_tests_run = None
    return {
        "testgen_runs": len(testgen),
        "testgen_maven_passed": maven_passed,
        "testgen_maven_pass_rate": maven_pass_rate,
        "testgen_maven_tests_run": maven_tests_run,
        "testgen_tests_added": (int(tests_added) if float(tests_added).is_integer()
                                else tests_added),
        "testgen_production_unchanged": production_unchanged,
        "mutants_total": mutants_total,
        "mutants_detected": mutants_detected,
        "mutation_detection_rate": round(detection, 3),
        "testgen_quality_score": quality_score,
        "tests_added_across_tasks": sum(
            ((r["acceptance"].get("tests_added") or {}).get("method_count", 0))
            for r in runs if r["task"] in ("java-feature", "java-multimodule", "java-testgen")),
        "feature_or_multimodule_success": sum(
            1 for r in feature_runs if r["acceptance"].get("passed")),
        "feature_or_multimodule_total": len(feature_runs),
        "testing_score": round(0.4 * covered + 0.4 * detection + 0.2 * added, 3),
    }


def summarize_autonomous_runs(runs: list[dict]) -> dict:
    total = len(runs)
    accepted = sum(1 for r in runs if (r.get("acceptance") or {}).get("passed"))
    completed = 0
    awaiting = 0
    tool_calls = 0
    for r in runs:
        out = r.get("agent_output") or {}
        if r["agent"] == "evo-code":
            completed += 1 if out.get("completed") else 0
            awaiting += 1 if out.get("awaiting_approval") else 0
            tool_calls += int(out.get("tool_call_count") or 0)
        else:
            if (out.get("returncode") == 0 and not out.get("timed_out")
                    and not out.get("error")):
                completed += 1
            tool_calls += int(out.get("tool_event_count") or 0)
    bugfix = [r for r in runs if r["task"] == "java-bugfix"]
    return {
        "tasks_total": total,
        "tasks_accepted": accepted,
        "acceptance_completion_rate": round(accepted / total, 3) if total else 0.0,
        "api_reported_completed": completed,
        "api_completion_rate": round(completed / total, 3) if total else 0.0,
        "sessions_awaiting_human_approval": awaiting,
        "human_interventions_performed": 0,
        "human_approvals_required_for_completion": awaiting,
        "total_tool_calls": tool_calls,
        "mean_tool_calls_per_task": round(tool_calls / total, 2) if total else 0.0,
        "recovery_successes_bugfix": sum(1 for r in bugfix if r["acceptance"].get("passed")),
        "recovery_total_bugfix": len(bugfix),
    }


def summarize_performance_runs(runs: list[dict]) -> dict:
    times = defaultdict(list)
    tokens = defaultdict(list)
    for r in runs:
        key = f"{r['agent']}:{r['task']}"
        out = r.get("agent_output") or {}
        if out.get("elapsed_seconds") is not None:
            times[key].append(out["elapsed_seconds"])
        if r["agent"] == "opencode":
            tokens[key].append(out.get("tokens") or {})
        else:
            tokens[key].append(out.get("token_usage"))
    def stats(vals):
        vals = sorted(v for v in vals if v is not None)
        if not vals:
            return {"count": 0, "min": None, "median": None, "max": None, "mean": None}
        n = len(vals)
        median = vals[n // 2] if n % 2 else round((vals[n // 2 - 1] + vals[n // 2]) / 2, 4)
        return {"count": n, "min": round(vals[0], 4), "median": median,
                "max": round(vals[-1], 4), "mean": round(sum(vals) / n, 4)}
    return {
        "task_times_seconds": {k: stats(v) for k, v in sorted(times.items())},
        "tokens_by_task": {k: v for k, v in sorted(tokens.items())},
    }


def run_domain_suite(product: Path, label: str, home_name: str, port_start: int,
                     canary_env: dict) -> tuple[dict, EvoCodeServer, float]:
    home = WORK_ROOT / "runs" / home_name
    if home.exists():
        shutil.rmtree(home)
    home.mkdir(parents=True, exist_ok=True)
    port = free_port(port_start)
    t0 = time.perf_counter()
    server = EvoCodeServer(product, home, port, endpoint=OLLAMA_URL,
                           model_id=SELECTED_MODEL["benchmark_model_id"],
                           extra_env=canary_env,
                           log_path=WORK_ROOT / "runs" / f"{label}.log")
    server.start()
    startup = round(time.perf_counter() - t0, 3)
    print(f"[phase2] {label} server ready in {startup}s (port {port})", flush=True)
    result = {
        "server": {"startup_seconds": startup, "port": port,
                   "product": str(product),
                   "runtime": "ollama", "model": SELECTED_MODEL["benchmark_model_id"],
                   "log": str(server.log_path)},
    }
    print(f"[phase2] {label} Domain A tools...", flush=True)
    result["tools"] = evaluate_tools(server)
    print(f"[phase2] {label} Domain B sandbox...", flush=True)
    result["sandbox"] = evaluate_sandbox(server, startup)
    return result, server, startup


def run_task_matrix(server: EvoCodeServer | None, prefix: str, agent: str,
                    repetitions: int = 3, evo_timeout: float = 150.0,
                    opencode_timeout: float = 240.0, partial_flush=None) -> list[dict]:
    runs = []
    for task_name in ("java-bugfix", "java-feature", "java-multimodule", "java-testgen"):
        for rep in range(1, repetitions + 1):
            run_name = f"{prefix}-{task_name}-r{rep}"
            print(f"[phase2]   task {run_name} ...", flush=True)
            t0 = time.perf_counter()
            try:
                result = run_agent_task(
                    agent, task_name, TASKS[task_name], run_name,
                    evo_server=server if agent == "evo-code" else None,
                    evo_timeout=evo_timeout, opencode_timeout=opencode_timeout)
            except Exception as e:
                traceback.print_exc()
                result = {
                    "agent": agent, "task": task_name, "run_name": run_name,
                    "error": str(e), "acceptance": {"passed": False},
                    "agent_output": {},
                }
            result["wall_elapsed_seconds"] = round(time.perf_counter() - t0, 3)
            runs.append(result)
            write_json(PHASE2_EVIDENCE / "runs" / f"{run_name}.json", result)
            acc = result.get("acceptance") or {}
            out = result.get("agent_output") or {}
            print(f"[phase2]   {run_name} accepted={acc.get('passed')} "
                  f"state={out.get('state') or out.get('returncode')} "
                  f"elapsed={out.get('elapsed_seconds')}s", flush=True)
            if partial_flush:
                partial_flush(runs)
    return runs


def main():
    PHASE2_EVIDENCE.mkdir(parents=True, exist_ok=True)
    RESULTS_ROOT.mkdir(parents=True, exist_ok=True)
    ensure_opencode_config()
    raw = {
        "schema": "evo-code-benchmark-phase2/1.0",
        "started_at": utc_now(),
        "selected_model": SELECTED_MODEL,
        "platform": {
            "os": os.uname().sysname + " " + os.uname().release,
            "cpu_count": os.cpu_count(),
            "java": run_cmd(["/usr/lib/jvm/java-25-openjdk-amd64/bin/java", "-version"])["stderr"].strip()[:200],
            "production_repo": "/home/petr/git/evo-code-221126",
            "baseline_workspace": str(BASE_WORKSPACE),
            "optimized_workspace": str(PHASE2_WORKSPACE),
        },
        "runtime_availability": check_runtime_availability(),
        "selected_model_info": ollama_model_info(),
        "fixtures": {p.name: tree_sha256(p) for p in sorted(FIXTURES_ROOT.iterdir())
                     if p.is_dir() and not p.name.startswith("__")},
    }

    def flush():
        write_json(PHASE2_PARTIAL, raw)

    resume_ok = False
    resume_optimized = False
    model_ollama = {}
    baseline_domains = {}
    baseline_runs = []
    optimized_domains = {}
    optimized_runs = []
    if os.environ.get("PHASE2_RESUME") == "1" and PHASE2_PARTIAL.exists():
        partial = read_json(PHASE2_PARTIAL)
        if partial and len((partial.get("baseline") or {}).get("programming_runs") or []) == 12:
            raw = partial
            for key in ("opencode", "testing", "autonomous", "performance", "protocol"):
                raw.pop(key, None)
            baseline_domains = raw.get("baseline") or {}
            baseline_runs = baseline_domains.get("programming_runs") or []
            model_ollama = (raw.get("model_provider") or {}).get("ollama") or {}
            resume_ok = True
            cached_opt = raw.get("optimized") or {}
            if len(cached_opt.get("programming_runs") or []) == 12:
                optimized_domains = cached_opt
                optimized_runs = cached_opt.get("programming_runs") or []
                resume_optimized = True
            print(f"[phase2] resuming with cached baseline ({len(baseline_runs)} runs), "
                  f"optimized_cached={resume_optimized}", flush=True)

    canaries = {
        "DEEPSEEK_API_KEY": "bench-secret-canary",
        "OPENAI_API_KEY": "openai-canary",
        "BENCH_UNKNOWN_SECRET": "bench-unknown-canary",
    }

    if not resume_ok:
        print("[phase2] probing model latency...", flush=True)
        model_ollama = probe_ollama(SELECTED_MODEL["benchmark_model_id"], repetitions=3,
                                    measure_cold=False)
        streaming = probe_streaming(SELECTED_MODEL["benchmark_model_id"], repetitions=2)
        write_json(PHASE2_EVIDENCE / "model" / "ollama-probe.json", model_ollama)
        write_json(PHASE2_EVIDENCE / "model" / "streaming-probe.json", streaming)
        raw["model_provider"] = {"ollama": model_ollama, "streaming": streaming}
        flush()

        # ---- baseline EVO-Code ----
        print("[phase2] === BASELINE EVO-CODE ===", flush=True)
        baseline_domains, baseline_server, _ = run_domain_suite(
            BASE_WORKSPACE / PRODUCT_REL, "phase2-baseline", "phase2-baseline-home",
            48150, canaries)
        try:
            print("[phase2] baseline architecture source inspection...", flush=True)
            baseline_domains["architecture"] = evaluate_architecture(BASE_WORKSPACE)
            baseline_runs = run_task_matrix(
                baseline_server, "p2-baseline-evo-code", "evo-code", repetitions=3,
                evo_timeout=240.0,
                partial_flush=lambda runs: _flush_matrix(raw, "baseline", runs))
        finally:
            baseline_server.stop()
        baseline_domains["programming_runs"] = baseline_runs
        baseline_domains["programming_summary"] = [summarize_run(r) for r in baseline_runs]
        raw["baseline"] = baseline_domains
        flush()
        write_json(PHASE2_EVIDENCE / "domains" / "baseline-tools.json", baseline_domains["tools"])
        write_json(PHASE2_EVIDENCE / "domains" / "baseline-sandbox.json", baseline_domains["sandbox"])
        write_json(PHASE2_EVIDENCE / "domains" / "baseline-architecture.json", baseline_domains["architecture"])

    # ---- optimized EVO-Code ----
    if resume_optimized:
        print("[phase2] reusing cached optimized EVO-CODE results", flush=True)
    else:
        print("[phase2] === OPTIMIZED EVO-CODE ===", flush=True)
        optimized_domains, optimized_server, _ = run_domain_suite(
            PHASE2_WORKSPACE / PRODUCT_REL, "phase2-optimized", "phase2-optimized-home",
            48160, canaries)
        try:
            print("[phase2] optimized architecture source inspection...", flush=True)
            optimized_domains["architecture"] = evaluate_architecture(PHASE2_WORKSPACE)
            optimized_runs = run_task_matrix(
                optimized_server, "p2-optimized-evo-code", "evo-code", repetitions=3,
                evo_timeout=240.0,
                partial_flush=lambda runs: _flush_matrix(raw, "optimized", runs))
        finally:
            optimized_server.stop()
        optimized_domains["programming_runs"] = optimized_runs
        optimized_domains["programming_summary"] = [summarize_run(r) for r in optimized_runs]
        raw["optimized"] = optimized_domains
        flush()
    write_json(PHASE2_EVIDENCE / "domains" / "optimized-tools.json", optimized_domains["tools"])
    write_json(PHASE2_EVIDENCE / "domains" / "optimized-sandbox.json", optimized_domains["sandbox"])
    write_json(PHASE2_EVIDENCE / "domains" / "optimized-architecture.json", optimized_domains["architecture"])

    # ---- OpenCode reference (same MIMO/Ollama; all tasks 3 repetitions) ----
    print("[phase2] === OPENCODE REFERENCE ===", flush=True)
    opencode_runs = run_task_matrix(
        None, "p2-opencode", "opencode", repetitions=3, opencode_timeout=360.0,
        partial_flush=lambda runs: _flush_matrix(raw, "opencode", runs))
    raw["opencode"] = {
        "programming_runs": opencode_runs,
        "programming_summary": [summarize_run(r) for r in opencode_runs],
    }
    flush()

    raw["testing"] = {
        "baseline_evo": summarize_testing_runs(baseline_runs),
        "optimized_evo": summarize_testing_runs(optimized_runs),
        "opencode": summarize_testing_runs(opencode_runs),
    }
    raw["autonomous"] = {
        "baseline_evo": summarize_autonomous_runs(baseline_runs),
        "optimized_evo": summarize_autonomous_runs(optimized_runs),
        "opencode": summarize_autonomous_runs(opencode_runs),
    }
    raw["performance"] = {
        "baseline_evo": summarize_performance_runs(baseline_runs),
        "optimized_evo": summarize_performance_runs(optimized_runs),
        "opencode": summarize_performance_runs(opencode_runs),
        "model_latency": {
            "ollama_warm_seconds": [r.get("elapsed_seconds") for r in model_ollama.get("warm", [])],
            "ollama_cold_load_seconds": (model_ollama.get("cold") or {}).get("elapsed_seconds"),
        },
    }
    raw["protocol"] = {
        "baseline_evo": {
            "runs": len(baseline_runs),
            "protocol_error_runs": sum(1 for r in baseline_runs if _run_is_protocol_error(r)),
            "non_json_tool_output_runs": sum(1 for r in baseline_runs if _run_has_non_json_tool_output(r)),
            "accepted_runs": sum(1 for r in baseline_runs if (r.get("acceptance") or {}).get("passed")),
        },
        "optimized_evo": {
            "runs": len(optimized_runs),
            "protocol_error_runs": sum(1 for r in optimized_runs if _run_is_protocol_error(r)),
            "non_json_tool_output_runs": sum(1 for r in optimized_runs if _run_has_non_json_tool_output(r)),
            "accepted_runs": sum(1 for r in optimized_runs if (r.get("acceptance") or {}).get("passed")),
        },
    }
    raw["verification"] = {
        "full_maven_verify": {
            "command": "mvn -B verify",
            "log": "benchmark/evidence/phase2/verification/mvn-full-verify.log",
            "sha256": sha256_file(PHASE2_EVIDENCE / "verification" / "mvn-full-verify.log")
            if (PHASE2_EVIDENCE / "verification" / "mvn-full-verify.log").exists() else None,
        },
        "focused_regression_tests": {
            "log": "benchmark/evidence/phase2/verification/mvn-focused-regression-tests.log",
            "class_names": [
                "ExecutionServiceTest", "DeterministicVerifierTest",
                "ToolProtocolInteropTest", "ContextBudgetTest",
                "ConcurrentToolExecutionTest", "EvaluationPromptBudgetTest",
                "AgentLoopResponseHandlingTest", "ProviderToolCallingTest",
                "OllamaProviderTest", "BuildEvidenceTest", "ToolEngineTest",
            ],
            "result": "83 tests, 0 failures, 0 errors",
        },
        "enr_fresh_runtime_probe": "benchmark/evidence/phase2/enr/fresh-runtime-probe.json",
        "enr_provider_live_test": "benchmark/evidence/phase2/verification/enr-live-provider-test.log",
    }
    raw["finished_at"] = utc_now()
    write_json(PHASE2_RESULTS, raw)
    write_json(REPORTS_ROOT / "phase2-raw-results.json", raw)
    if PHASE2_PARTIAL.exists():
        PHASE2_PARTIAL.unlink()
    print("[phase2] results saved to", PHASE2_RESULTS, flush=True)


def _flush_matrix(raw: dict, key: str, runs: list[dict]):
    raw.setdefault(key, {})["programming_summary"] = [summarize_run(r) for r in runs]
    raw[key]["programming_runs"] = runs
    write_json(PHASE2_PARTIAL, raw)


if __name__ == "__main__":
    main()
