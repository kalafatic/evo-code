#!/usr/bin/env python3
"""EVO-Code comprehensive engineering benchmark orchestrator."""
from __future__ import annotations

import argparse
import json
import os
import socket
import sys
import time
import traceback
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from benchmark.core.config import (BASE_WORKSPACE, BENCHMARK_ROOT, EVIDENCE_ROOT,
                                   FIXTURES_ROOT, OLLAMA_URL, OPTIMIZED_WORKSPACE,
                                   REPORTS_ROOT, RESULTS_ROOT, SELECTED_MODEL,
                                   WORK_ROOT, java_env)
from benchmark.core.evidence import (read_json, save_evidence, sha256_file,
                                     tree_sha256, utc_now, write_json)
from benchmark.core.process import find_pids, read_process_stats, run_cmd
from benchmark.adapters.aider import probe_aider
from benchmark.adapters.evo_code import EvoCodeServer
from benchmark.adapters.model_provider import (check_runtime_availability,
                                                ollama_model_info, probe_enr,
                                                probe_ollama, probe_streaming)
from benchmark.adapters.opencode import ensure_opencode_config
from benchmark.evaluators.architecture_evaluator import evaluate_architecture
from benchmark.evaluators.autonomous_evaluator import summarize_autonomous
from benchmark.evaluators.performance_evaluator import evaluate_performance
from benchmark.evaluators.programming_evaluator import TASKS, run_agent_task
from benchmark.evaluators.sandbox_evaluator import evaluate_sandbox
from benchmark.evaluators.testing_evaluator import summarize_testing
from benchmark.evaluators.tool_evaluator import evaluate_tools
from benchmark.optimization.config_experiments import (context_limit_experiment,
                                                       opencode_context_experiment,
                                                       temperature_experiment)
from benchmark.optimization.isolated_experiments import (build_optimized,
                                                         prepare_optimized_workspace,
                                                         prove_baseline_retry_defect)
from benchmark.reports.generator import generate_reports
import shutil


def free_port(start: int = 48090) -> int:
    for port in range(start, start + 40):
        with socket.socket() as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    raise RuntimeError("no free port")


def _programming_summary(runs: list[dict]) -> list[dict]:
    rows = []
    for r in runs:
        ao = r.get("agent_output") or {}
        acc = r.get("acceptance") or {}
        is_evo = r["agent"] == "evo-code"
        api_state = ao.get("state") if is_evo else ao.get("returncode")
        if is_evo:
            completed = bool(ao.get("completed"))
            awaiting = bool(ao.get("awaiting_approval"))
        else:
            completed = (ao.get("returncode") == 0 and not ao.get("timed_out")
                         and not ao.get("error"))
            awaiting = False
        rows.append({
            "agent": r["agent"], "task": r["task"], "run_name": r["run_name"],
            "acceptance_passed": acc.get("passed", False),
            "api_state": api_state,
            "completed": completed,
            "awaiting_approval": awaiting,
            "elapsed_seconds": ao.get("elapsed_seconds"),
            "tool_calls": ao.get("tool_call_count") if is_evo else ao.get("tool_event_count"),
            "tokens": ao.get("tokens"),
            "hidden_passed": (acc.get("hidden_acceptance") or {}).get("passed"),
            "maven_passed": (acc.get("maven_tests") or {}).get("passed"),
            "tests_added": (acc.get("tests_added") or {}).get("method_count"),
            "mutation_detection_rate": acc.get("mutation_detection_rate"),
            "mutants_detected": acc.get("mutants_detected"),
            "mutants_total": acc.get("mutants_total"),
            "changes": acc.get("changes"),
            "error": r.get("error", "") or (ao.get("error") or ""),
        })
    return rows


def platform_info() -> dict:
    java = run_cmd(["/usr/lib/jvm/java-25-openjdk-amd64/bin/java", "-version"])
    return {
        "captured_at": utc_now(),
        "os": os.uname().sysname + " " + os.uname().release,
        "cpu_count": os.cpu_count(),
        "hostname": socket.gethostname(),
        "java": (java["stderr"] + java["stdout"]).strip()[:300],
        "python": sys.version.splitlines()[0],
        "selected_llm": SELECTED_MODEL,
        "production_repo": "/home/petr/git/evo-code-221126",
        "isolated_baseline_workspace": str(BASE_WORKSPACE),
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--reports-only", action="store_true",
                        help="Regenerate reports/dashboard from existing raw-results.json")
    args = parser.parse_args()

    raw_path = RESULTS_ROOT / "raw-results.json"
    if args.reports_only:
        raw = read_json(raw_path)
        if not raw:
            raise SystemExit(f"missing {raw_path}")
        generate_reports(raw)
        print("reports regenerated from", raw_path)
        return

    RESULTS_ROOT.mkdir(parents=True, exist_ok=True)
    EVIDENCE_ROOT.mkdir(parents=True, exist_ok=True)
    raw = {
        "schema": "evo-code-benchmark/1.0",
        "started_at": utc_now(),
        "platform": platform_info(),
    }

    def flush_partial():
        write_json(RESULTS_ROOT / "raw-results.partial.json", raw)

    print("[bench] selected LLM:", SELECTED_MODEL["display_name"], "->",
          SELECTED_MODEL["benchmark_model_id"], "via Ollama", OLLAMA_URL)

    # ---------------- preflight / selected model -----------------
    ensure_opencode_config()
    raw["runtime_availability"] = check_runtime_availability()
    raw["selected_model_info"] = ollama_model_info()
    alias_show = (raw["selected_model_info"].get("show") or {})
    if alias_show.get("parameters") and "num_ctx" not in str(alias_show):
        pass
    raw["baseline_snapshot"] = {
        "workspace": str(BASE_WORKSPACE),
        "workspace_tree_sha256": tree_sha256(BASE_WORKSPACE) if BASE_WORKSPACE.exists() else None,
        "fixtures": {
            p.name: tree_sha256(p) for p in sorted(FIXTURES_ROOT.iterdir())
            if p.is_dir() and not p.name.startswith("__")
        },
        "chrome_note": "Fixtures are copied per run; source fixture templates are checksummed.",
    }
    raw["reference_systems"] = {"aider": probe_aider()}

    # ---------------- direct model / provider evaluation -----------------
    print("[bench] probing MIMO directly (Ollama cold/warm + streaming + ENR)...")
    model_ollama = probe_ollama(SELECTED_MODEL["benchmark_model_id"], repetitions=3,
                                measure_cold=True)
    model_enr = probe_enr(timeout=12.0)
    streaming = probe_streaming(SELECTED_MODEL["benchmark_model_id"], repetitions=2)
    save_evidence("model/ollama-probe.json", model_ollama)
    save_evidence("model/enr-probe.json", model_enr)
    save_evidence("model/streaming-probe.json", streaming)
    raw["model_provider"] = {
        "ollama": model_ollama, "enr": model_enr, "streaming": streaming,
        "interpretation": {
            "model_capability": "MIMO 9B Q8_0 responds correctly on Ollama; warm latency measured below.",
            "provider_integration": "ENR runtime fails MIMO hybrid-architecture inference; EVO-Code "
                                    "default runtime is therefore non-functional for MIMO; Ollama "
                                    "runtime succeeds with identical base model weights.",
        },
    }

    # ---------------- configuration experiments -----------------
    print("[bench] running controlled configuration experiments...")
    raw["config_experiments"] = {
        "runtime_enr_vs_ollama": {
            "enr": model_enr,
            "ollama": {
                "success": bool(model_ollama.get("warm")),
                "warm_runs": len(model_ollama.get("warm", [])),
                "cold_seconds": (model_ollama.get("cold") or {}).get("elapsed_seconds"),
            },
            "hypothesis": "ENR cannot serve MIMO; Ollama can.",
        },
        "context_limit": context_limit_experiment(),
        "temperature": temperature_experiment(repetitions=3),
        "opencode_context": opencode_context_experiment(),
    }
    save_evidence("config/experiments.json", raw["config_experiments"])
    flush_partial()

    # ---------------- baseline EVO-Code server + domains A/B/C -----------------
    port = free_port()
    home = WORK_ROOT / "runs" / "evo-baseline-home"
    if home.exists():
        shutil.rmtree(home)
    home.mkdir(parents=True, exist_ok=True)
    canary_env = {
        "DEEPSEEK_API_KEY": "bench-secret-canary",
        "OPENAI_API_KEY": "openai-canary",
        "BENCH_UNKNOWN_SECRET": "bench-unknown-canary",
    }
    product = BASE_WORKSPACE / (
        "product/eu.kalafatic.evocode.product/target/products/"
        "eu.kalafatic.evocode.server.headless/linux/gtk/x86_64/evo-code-headless")
    print("[bench] starting isolated baseline EVO-Code server on", port)
    t0 = time.perf_counter()
    server = EvoCodeServer(product, home, port,
                           endpoint=OLLAMA_URL,
                           model_id=SELECTED_MODEL["benchmark_model_id"],
                           extra_env=canary_env,
                           log_path=WORK_ROOT / "runs" / "evo-baseline.log")
    server.start()
    startup_seconds = round(time.perf_counter() - t0, 3)
    print("[bench] EVO-Code baseline ready in", startup_seconds, "s")
    raw["evo_baseline_server"] = {
        "startup_seconds": startup_seconds,
        "port": port,
        "model": SELECTED_MODEL["benchmark_model_id"],
        "runtime": "ollama",
        "log": str(server.log_path),
    }

    try:
        print("[bench] Domain A — tool evaluation...")
        raw["tools"] = evaluate_tools(server)
        save_evidence("domains/tools-baseline.json", raw["tools"])
        flush_partial()
        print("[bench] Domain B — sandbox evaluation...")
        raw["sandbox_baseline"] = evaluate_sandbox(server, startup_seconds)
        save_evidence("domains/sandbox-baseline.json", raw["sandbox_baseline"])
        flush_partial()
        print("[bench] Domain C — architecture evaluation...")
        raw["architecture"] = evaluate_architecture(BASE_WORKSPACE)
        save_evidence("domains/architecture.json", raw["architecture"])
        flush_partial()

        # ---------------- programming / testing / autonomous tasks -----------------
        print("[bench] Domain D/E/F — agent programming tasks...")
        task_plan = {
            "java-bugfix": 3,
            "java-feature": 1,
            "java-multimodule": 1,
            "java-testgen": 1,
        }
        runs = []
        for task_name, reps in task_plan.items():
            for rep in range(1, reps + 1):
                for agent in ("evo-code", "opencode"):
                    run_name = f"{agent}-{task_name}-r{rep}"
                    print(f"[bench]   task {run_name} ...")
                    try:
                        result = run_agent_task(
                            agent, task_name, TASKS[task_name], run_name,
                            evo_server=server if agent == "evo-code" else None,
                            evo_timeout=180.0, opencode_timeout=240.0)
                    except Exception as e:
                        result = {
                            "agent": agent, "task": task_name, "run_name": run_name,
                            "error": str(e), "acceptance": {"passed": False},
                            "agent_output": {},
                        }
                    runs.append(result)
                    write_json(EVIDENCE_ROOT / "runs" / (run_name + ".json"), result)
                    raw["programming_runs"] = runs
                    raw["programming_summary"] = _programming_summary(runs)
                    flush_partial()
        raw["programming_runs"] = runs
        raw["programming_summary"] = _programming_summary(runs)
        flush_partial()
    finally:
        server.stop()

    # ---------------- optimized isolated workspace experiment -----------------
    try:
        print("[bench] preparing isolated optimization workspace...")
        opt_meta = prepare_optimized_workspace()
        print("[bench] proving baseline retry-verification defect with focused tests...")
        try:
            baseline_proof = prove_baseline_retry_defect()
        except Exception as proof_error:
            baseline_proof = {"error": str(proof_error)}
        print("[bench] building isolated optimized product + focused tests...")
        opt_build = build_optimized()
        raw["isolated_optimization"] = {
            "preparation": opt_meta, "build": opt_build,
            "baseline_retry_defect_proof": baseline_proof,
        }
        flush_partial()
        if opt_build["success"]:
            port2 = free_port(48120)
            home2 = WORK_ROOT / "runs" / "evo-optimized-home"
            if home2.exists():
                shutil.rmtree(home2)
            home2.mkdir(parents=True, exist_ok=True)
            print("[bench] starting optimized isolated EVO-Code server on", port2)
            t0 = time.perf_counter()
            opt_server = EvoCodeServer(Path(opt_build["product"]), home2, port2,
                                       endpoint=OLLAMA_URL,
                                       model_id=SELECTED_MODEL["benchmark_model_id"],
                                       extra_env=canary_env,
                                       log_path=WORK_ROOT / "runs" / "evo-optimized.log")
            opt_server.start()
            opt_startup = round(time.perf_counter() - t0, 3)
            try:
                print("[bench] running optimized sandbox checks...")
                raw["sandbox_optimized"] = evaluate_sandbox(opt_server, opt_startup)
                save_evidence("domains/sandbox-optimized.json", raw["sandbox_optimized"])
                flush_partial()
                print("[bench] running optimized java-bugfix comparison...")
                opt_run = run_agent_task(
                    "evo-code", "java-bugfix", TASKS["java-bugfix"],
                    "evo-optimized-java-bugfix-r1", evo_server=opt_server,
                    evo_timeout=180.0)
                write_json(EVIDENCE_ROOT / "runs" / "evo-optimized-java-bugfix-r1.json", opt_run)
                raw["isolated_optimization"]["after"] = {
                    "sandbox_checks_passed": raw["sandbox_optimized"]["checks_passed"],
                    "sandbox_checks_total": raw["sandbox_optimized"]["checks_total"],
                    "sandbox_checks": raw["sandbox_optimized"]["checks"],
                    "bugfix_state": opt_run["agent_output"].get("state"),
                    "bugfix_completed": opt_run["agent_output"].get("completed"),
                    "bugfix_awaiting_approval": opt_run["agent_output"].get("awaiting_approval"),
                    "bugfix_acceptance": opt_run["acceptance"].get("passed"),
                    "bugfix_elapsed_seconds": opt_run["agent_output"].get("elapsed_seconds"),
                }
                flush_partial()
            finally:
                opt_server.stop()
        else:
            raw["isolated_optimization"]["error"] = "optimized build failed"
    except Exception as e:
        traceback.print_exc()
        raw.setdefault("isolated_optimization", {})["error"] = str(e)
        flush_partial()

    # ---------------- derived domains -----------------
    raw["testing"] = summarize_testing(raw["programming_runs"])
    raw["autonomous"] = summarize_autonomous(raw["programming_runs"])
    raw["performance"] = evaluate_performance(
        model_ollama, model_enr, streaming, raw["programming_runs"],
        raw["tools"], raw["sandbox_baseline"])
    for key in ("testing", "autonomous", "performance"):
        save_evidence(f"domains/{key}.json", raw[key])
    flush_partial()
    raw["finished_at"] = utc_now()
    raw["evidence_checksums"] = {
        "raw_results_generated_at": raw["finished_at"],
        "opencode_config_sha256": sha256_file(
            WORK_ROOT / "opencode-config/opencode/opencode.jsonc")
        if (WORK_ROOT / "opencode-config/opencode/opencode.jsonc").exists() else None,
        "selected_model_alias": SELECTED_MODEL["benchmark_model_id"],
        "selected_model_alias_parameters": alias_show.get("parameters"),
        "selected_model_alias_details": alias_show.get("details"),
    }

    # Save raw results before report generation
    write_json(raw_path, raw)
    write_json(REPORTS_ROOT / "raw-results.json", raw)
    partial = RESULTS_ROOT / "raw-results.partial.json"
    if partial.exists():
        partial.unlink()
    print("[bench] raw results saved to", raw_path)
    generate_reports(raw)
    print("[bench] reports and HTML dashboard generated in", REPORTS_ROOT)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        traceback.print_exc()
        raise
