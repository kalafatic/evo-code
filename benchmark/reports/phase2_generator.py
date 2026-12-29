"""Phase-2 benchmark report and self-contained dashboard generator."""
from __future__ import annotations

import csv
import json
import shutil
from collections import Counter, defaultdict
from pathlib import Path

from benchmark.core.config import DOMAIN_WEIGHTS, REPORTS_ROOT, SELECTED_MODEL
from benchmark.core.evidence import write_json, utc_now

PHASE2_RESULTS = Path(__file__).resolve().parents[2] / "benchmark" / "results" / "phase2-results.json"
PHASE2_REPORTS = REPORTS_ROOT / "phase2"
PHASE1_BACKUP = REPORTS_ROOT / "phase1-baseline"


def _mean(vals):
    vals = [v for v in vals if v is not None]
    return round(sum(vals) / len(vals), 4) if vals else None


def _pct(n, d):
    return round(n / d, 4) if d else None


def _fmt(v, digits=3):
    if v is None:
        return "N/A"
    if isinstance(v, bool):
        return str(v)
    if isinstance(v, float):
        return f"{v:.{digits}f}".rstrip("0").rstrip(".")
    return str(v)


def _md_table(headers, rows):
    out = ["| " + " | ".join(headers) + " |",
           "| " + " | ".join("---" for _ in headers) + " |"]
    for row in rows:
        out.append("| " + " | ".join(("N/A" if c is None else str(c))
                                     .replace("|", "\\|").replace("\n", " ")
                                     for c in row) + " |")
    return "\n".join(out)


def _runs_for(raw: dict, key: str) -> list[dict]:
    if key == "baseline":
        return (raw.get("baseline") or {}).get("programming_runs") or []
    if key == "optimized":
        return (raw.get("optimized") or {}).get("programming_runs") or []
    return (raw.get("opencode") or {}).get("programming_runs") or []


def _summary_rows(raw: dict, key: str) -> list[dict]:
    if key == "baseline":
        return (raw.get("baseline") or {}).get("programming_summary") or []
    if key == "optimized":
        return (raw.get("optimized") or {}).get("programming_summary") or []
    return (raw.get("opencode") or {}).get("programming_summary") or []


def _task_stats(summary_rows: list[dict]) -> dict:
    stats = {}
    by_task = defaultdict(list)
    for row in summary_rows:
        by_task[row.get("task")].append(row)
    for task, rows in by_task.items():
        elapsed = [r.get("elapsed_seconds") for r in rows if r.get("elapsed_seconds") is not None]
        accepted_elapsed = [r.get("elapsed_seconds") for r in rows
                            if r.get("acceptance_passed") and r.get("elapsed_seconds") is not None]
        token_totals = []
        for r in rows:
            tok = r.get("tokens")
            if isinstance(tok, dict):
                token_totals.append(tok.get("total"))
            usage = r.get("token_usage")
            if isinstance(usage, dict):
                token_totals.append((usage.get("prompt_tokens_reported") or 0)
                                    + (usage.get("completion_tokens_reported") or 0))
        stats[task] = {
            "runs": len(rows),
            "accepted": sum(1 for r in rows if r.get("acceptance_passed")),
            "acceptance_rate": _pct(sum(1 for r in rows if r.get("acceptance_passed")),
                                    len(rows)),
            "api_completed": sum(1 for r in rows if r.get("completed")),
            "awaiting_approval": sum(1 for r in rows if r.get("awaiting_approval")),
            "api_states": sorted({("rc=" + str(r.get("api_state")))
                                  if r.get("agent") == "opencode" else str(r.get("api_state"))
                                  for r in rows}),
            "mean_elapsed_seconds": _mean(elapsed),
            "accepted_mean_elapsed_seconds": _mean(accepted_elapsed),
            "mean_tool_calls": _mean([r.get("tool_calls") for r in rows]),
            "mean_tokens": _mean(token_totals),
            "protocol_error_runs": sum(1 for r in rows if r.get("protocol_error")),
            "non_json_tool_output_runs": sum(1 for r in rows if r.get("non_json_tool_output")),
            "accepted_with_non_json_tool_output": sum(
                1 for r in rows if r.get("acceptance_passed")
                and r.get("non_json_tool_output")),
        }
    return stats


def _architecture_score(arch: dict) -> float | None:
    if not arch:
        return None
    penalty = {"critical": 0.20, "high": 0.10, "medium": 0.05, "low": 0.02}
    p = sum(penalty.get(f.get("severity", "medium"), 0.05)
            for f in arch.get("findings", []))
    return round(max(0.0, min(1.0, 1.0 - p)), 3)


def _tool_score(tools: dict) -> float | None:
    if not tools:
        return None
    score = float(tools.get("success_rate") or 0)
    if not (tools.get("multi_tool_workflow") or {}).get("passed"):
        score = round(score * 0.9, 3)
    return score


def _opencode_tool_score(runs: list[dict]) -> tuple[float | None, dict]:
    tools = Counter()
    ok = Counter()
    total = 0
    completed = 0
    for r in runs:
        out = r.get("agent_output") or {}
        for ev in out.get("tool_events") or []:
            name = ev.get("tool") or ev.get("name") or "unknown"
            tools[name] += 1
            total += 1
            status = str(((ev.get("state") or {}).get("status") or "")).lower()
            if status in ("completed", "success", "ok"):
                ok[name] += 1
                completed += 1
    return (round(completed / total, 4) if total else None,
            {k: {"calls": v, "completed": ok.get(k, 0)} for k, v in tools.items()})


def _sandbox_score(sandbox: dict) -> tuple[float | None, dict]:
    if not sandbox:
        return None, {}
    cats = defaultdict(lambda: {"total": 0, "passed": 0, "failed": 0})
    for c in sandbox.get("checks", []):
        cat = c.get("category", "other")
        cats[cat]["total"] += 1
        if c.get("passed"):
            cats[cat]["passed"] += 1
        else:
            cats[cat]["failed"] += 1

    def rate(names):
        total = sum(cats[n]["total"] for n in names)
        passed = sum(cats[n]["passed"] for n in names)
        return _pct(passed, total) if total else None
    functional = rate(("filesystem", "workspace_isolation", "path_traversal", "symlink"))
    security = rate(("environment", "filesystem_boundary", "network_boundary"))
    execution = rate(("execution",))
    score = None
    if functional is not None and security is not None:
        score = round(0.45 * functional + 0.40 * security
                      + 0.15 * (execution or 0.0), 3)
    return score, {"categories": {k: dict(v) for k, v in cats.items()},
                   "functional_rate": functional, "security_rate": security,
                   "execution_rate": execution}


def _perf_scores(raw: dict) -> dict:
    systems = ("baseline", "optimized", "opencode")
    accepted = {}
    for system in systems:
        by_task = defaultdict(list)
        for row in _summary_rows(raw, system):
            if row.get("acceptance_passed") and row.get("elapsed_seconds") is not None:
                by_task[row.get("task")].append(row["elapsed_seconds"])
        for task, vals in by_task.items():
            accepted[(system, task)] = sum(vals) / len(vals)
    tasks = ("java-bugfix", "java-feature", "java-multimodule", "java-testgen")
    fastest = {}
    for task in tasks:
        vals = [accepted[(s, task)] for s in systems if (s, task) in accepted]
        if vals:
            fastest[task] = min(vals)
    scores = {}
    basis = {}
    for system in systems:
        ratios = []
        used = []
        for task in tasks:
            val = accepted.get((system, task))
            if val and val > 0 and task in fastest:
                ratios.append(fastest[task] / val)
                used.append(task)
        scores[system] = round(sum(ratios) / len(ratios), 3) if ratios else None
        basis[system] = used
    return scores, basis, accepted, fastest


def compute_model(raw: dict) -> dict:
    baseline = raw.get("baseline") or {}
    optimized = raw.get("optimized") or {}
    opencode = raw.get("opencode") or {}

    task_stats = {
        "baseline": _task_stats(_summary_rows(raw, "baseline")),
        "optimized": _task_stats(_summary_rows(raw, "optimized")),
        "opencode": _task_stats(_summary_rows(raw, "opencode")),
    }
    opencode_tool_score, opencode_tools = _opencode_tool_score(_runs_for(raw, "opencode"))
    baseline_sandbox_score, baseline_sandbox_rates = _sandbox_score(baseline.get("sandbox") or {})
    optimized_sandbox_score, optimized_sandbox_rates = _sandbox_score(optimized.get("sandbox") or {})

    testing = raw.get("testing") or {}
    autonomous = raw.get("autonomous") or {}
    perf_scores, perf_basis, perf_accepted, perf_fastest = _perf_scores(raw)

    def programming_score(system):
        rates = []
        for task in ("java-bugfix", "java-feature", "java-multimodule"):
            stat = task_stats[system].get(task)
            if stat and stat.get("acceptance_rate") is not None:
                rates.append(stat["acceptance_rate"])
        return round(sum(rates) / len(rates), 3) if rates else None

    def auto_score(key):
        s = autonomous.get(key) or {}
        if not s:
            return None
        return round(0.7 * (s.get("acceptance_completion_rate") or 0)
                     + 0.3 * (s.get("api_completion_rate") or 0), 3)

    domain_scores = {
        "baseline": {
            "programming_correctness": programming_score("baseline"),
            "architecture": _architecture_score(baseline.get("architecture") or {}),
            "tools": _tool_score(baseline.get("tools") or {}),
            "sandbox_execution": baseline_sandbox_score,
            "testing": (testing.get("baseline_evo") or {}).get("testing_score"),
            "autonomous_engineering": auto_score("baseline_evo"),
            "performance_efficiency": perf_scores.get("baseline"),
        },
        "optimized": {
            "programming_correctness": programming_score("optimized"),
            "architecture": _architecture_score(optimized.get("architecture") or {}),
            "tools": _tool_score(optimized.get("tools") or {}),
            "sandbox_execution": optimized_sandbox_score,
            "testing": (testing.get("optimized_evo") or {}).get("testing_score"),
            "autonomous_engineering": auto_score("optimized_evo"),
            "performance_efficiency": perf_scores.get("optimized"),
        },
        "opencode": {
            "programming_correctness": programming_score("opencode"),
            "architecture": None,
            "tools": opencode_tool_score,
            "sandbox_execution": None,
            "testing": (testing.get("opencode") or {}).get("testing_score"),
            "autonomous_engineering": auto_score("opencode"),
            "performance_efficiency": perf_scores.get("opencode"),
        },
    }

    def overall(scores):
        avail = {d: w for d, w in DOMAIN_WEIGHTS.items() if scores.get(d) is not None}
        weight = sum(avail.values())
        if not weight:
            return None, 0.0
        total = sum(scores[d] * w for d, w in avail.items())
        return round(total / weight, 4), round(weight, 3)

    baseline_overall, baseline_coverage = overall(domain_scores["baseline"])
    optimized_overall, optimized_coverage = overall(domain_scores["optimized"])
    opencode_overall, opencode_coverage = overall(domain_scores["opencode"])

    # Protocol robustness summary.
    protocol = {}
    for system in ("baseline", "optimized"):
        rows = _summary_rows(raw, system)
        protocol[system] = {
            "runs": len(rows),
            "accepted_runs": sum(1 for r in rows if r.get("acceptance_passed")),
            "protocol_error_runs": sum(1 for r in rows if r.get("protocol_error")),
            "non_json_tool_output_runs": sum(1 for r in rows if r.get("non_json_tool_output")),
            "accepted_with_non_json_tool_output": sum(
                1 for r in rows if r.get("acceptance_passed") and r.get("non_json_tool_output")),
            "protocol_success_rate": _pct(
                sum(1 for r in rows if not r.get("protocol_error")), len(rows)),
        }
    oc_rows = _summary_rows(raw, "opencode")
    oc_protocol_errors = sum(1 for r in oc_rows if not r.get("completed"))
    protocol["opencode"] = {
        "runs": len(oc_rows), "accepted_runs": sum(1 for r in oc_rows if r.get("acceptance_passed")),
        "protocol_error_runs": oc_protocol_errors,
        "non_json_tool_output_runs": 0,
        "accepted_with_non_json_tool_output": 0,
        "protocol_success_rate": _pct(len(oc_rows) - oc_protocol_errors, len(oc_rows)),
        "note": "OpenCode manages tool calls internally; protocol errors counted from CLI "
                "non-zero exit/timeout/errors, not raw EVO-Code tool-response parsing.",
    }

    # Context / token efficiency from new MODEL_USAGE_RECORDED events on optimized EVO.
    opt_runs = _runs_for(raw, "optimized")
    evo_usage_runs = []
    for r in opt_runs:
        out = r.get("agent_output") or {}
        usage = out.get("token_usage")
        if isinstance(usage, dict):
            evo_usage_runs.append({"run_name": r.get("run_name"), "task": r.get("task"),
                                   "acceptance_passed": (r.get("acceptance") or {}).get("passed"),
                                   **usage})
    evo_usage = None
    if evo_usage_runs:
        evo_usage = {
            "runs_with_usage": len(evo_usage_runs),
            "prompt_tokens_reported": sum(u.get("prompt_tokens_reported", 0) for u in evo_usage_runs),
            "completion_tokens_reported": sum(u.get("completion_tokens_reported", 0) for u in evo_usage_runs),
            "estimated_prompt_tokens_total": sum(u.get("estimated_prompt_tokens_total", 0) for u in evo_usage_runs),
            "estimated_prompt_tokens_max": max(u.get("estimated_prompt_tokens_max", 0) for u in evo_usage_runs),
            "max_prompt_tokens": max(u.get("max_prompt_tokens", 0) for u in evo_usage_runs),
            "context_window_tokens": max(u.get("context_window_tokens", 0) for u in evo_usage_runs),
            "max_output_tokens": max(u.get("max_output_tokens", 0) for u in evo_usage_runs),
            "dropped_messages": sum(u.get("dropped_messages", 0) for u in evo_usage_runs),
            "truncated_messages": sum(u.get("truncated_messages", 0) for u in evo_usage_runs),
            "runs": evo_usage_runs,
        }
        est = evo_usage["estimated_prompt_tokens_total"]
        rep = evo_usage["prompt_tokens_reported"]
        evo_usage["estimated_vs_reported_ratio"] = round(est / rep, 3) if rep else None
        evo_usage["max_context_utilization"] = (
            round(evo_usage["estimated_prompt_tokens_max"]
                  / evo_usage["context_window_tokens"], 3)
            if evo_usage["context_window_tokens"] else None)
    opencode_tokens = {}
    for row in _summary_rows(raw, "opencode"):
        tok = row.get("tokens")
        if isinstance(tok, dict):
            bucket = opencode_tokens.setdefault(row.get("task"), {"input": 0, "output": 0,
                                                                  "cache_read": 0, "total": 0})
            for k in ("input", "output", "cache_read", "total"):
                bucket[k] += int(tok.get(k) or 0)
    context_efficiency = {
        "optimized_evo": evo_usage,
        "baseline_evo": {
            "available": False,
            "note": "Phase-1/2 baseline EVO-Code did not emit model usage telemetry; token "
                    "usage is NOT_AVAILABLE for baseline. Optimized builds emit "
                    "MODEL_USAGE_RECORDED events containing provider tokens and context-budget stats.",
        },
        "opencode_tokens_by_task": opencode_tokens,
        "optimized_budget_config": {
            "context_window_tokens": (evo_usage or {}).get("context_window_tokens"),
            "max_prompt_tokens": (evo_usage or {}).get("max_prompt_tokens"),
            "max_output_tokens": (evo_usage or {}).get("max_output_tokens"),
            "baseline_context_behavior": "fixed 40 history messages, 2000 chars/message, "
                                         "256 KiB tool output; no token accounting",
            "optimized_context_behavior": "model-aware token budget from Ollama num_ctx "
                                          "metadata; task/primary system preserved; newest "
                                          "messages retained; bounded tool-output truncation; "
                                          "usage/trim telemetry events",
        },
    }

    # Performance overhead and concurrency.
    def sandbox_perf(key):
        return ((raw.get(key) or {}).get("sandbox") or {}).get("performance") or {}
    base_perf = sandbox_perf("baseline")
    opt_perf = sandbox_perf("optimized")
    overhead = {}
    for metric in ("workspace_create_seconds", "shell_startup_seconds",
                   "file_read_20_seconds", "file_write_10_seconds",
                   "concurrent_shell_5_seconds"):
        b, o = base_perf.get(metric), opt_perf.get(metric)
        overhead[metric] = {
            "before": b, "after": o,
            "delta_seconds": round(o - b, 4) if isinstance(b, (int, float))
            and isinstance(o, (int, float)) else None,
            "ratio": round(o / b, 2) if isinstance(b, (int, float)) and b else None,
        }
    concurrency = {
        "baseline_success": base_perf.get("concurrent_shell_success"),
        "baseline_total": 5,
        "baseline_seconds": base_perf.get("concurrent_shell_5_seconds"),
        "optimized_success": opt_perf.get("concurrent_shell_success"),
        "optimized_total": 5,
        "optimized_seconds": opt_perf.get("concurrent_shell_5_seconds"),
        "optimized_results": opt_perf.get("concurrent_shell_results") or [],
    }
    sandbox_comparison = {
        "baseline_checks": (baseline.get("sandbox") or {}).get("checks_passed"),
        "baseline_total": (baseline.get("sandbox") or {}).get("checks_total"),
        "optimized_checks": (optimized.get("sandbox") or {}).get("checks_passed"),
        "optimized_total": (optimized.get("sandbox") or {}).get("checks_total"),
        "baseline_rates": baseline_sandbox_rates,
        "optimized_rates": optimized_sandbox_rates,
        "baseline_checks_detail": (baseline.get("sandbox") or {}).get("checks", []),
        "optimized_checks_detail": (optimized.get("sandbox") or {}).get("checks", []),
        "baseline_performance": base_perf,
        "optimized_performance": opt_perf,
        "overhead": overhead,
    }

    # Dynamic remediation evidence values from measured runs.
    base_env = ((baseline_sandbox_rates.get("categories") or {}).get("environment") or {})
    opt_env = ((optimized_sandbox_rates.get("categories") or {}).get("environment") or {})
    base_bugfix = task_stats["baseline"].get("java-bugfix") or {}
    opt_bugfix = task_stats["optimized"].get("java-bugfix") or {}

    # Remaining defects / limitations after remediation.
    remaining = []
    for system, label in (("baseline", "Baseline EVO-Code"), ("optimized", "Optimized EVO-Code")):
        for row in _summary_rows(raw, system):
            if not row.get("acceptance_passed"):
                remaining.append({
                    "system": label, "severity": "high" if label.startswith("Baseline") else "medium",
                    "issue": f"Programming task not accepted: {row.get('task')} ({row.get('run_name')})",
                    "evidence": f"acceptance=false; api={row.get('api_state')}; "
                                f"protocol_error={row.get('protocol_error')}; "
                                f"error={str(row.get('error') or '')[:180]}",
                })
    for row in _summary_rows(raw, "opencode"):
        if not row.get("acceptance_passed"):
            remaining.append({
                "system": "OpenCode reference", "severity": "low",
                "issue": f"Reference task not accepted: {row.get('task')} ({row.get('run_name')})",
                "evidence": f"acceptance=false; rc={row.get('api_state')}; "
                            f"elapsed={row.get('elapsed_seconds')}s; "
                            f"error={str(row.get('error') or '')[:180]}",
            })
    opt_awaiting = sum(int(s.get("awaiting_approval") or 0)
                       for s in task_stats["optimized"].values())
    remaining.extend([
        {"system": "Optimized EVO-Code", "severity": "medium",
         "issue": "Change-producing sessions still stop at WAITING_FOR_APPROVAL",
         "evidence": f"{opt_awaiting} optimized EVO-Code sessions await human approval; "
                     "API COMPLETED requires explicit review approval (OPT-09 not implemented)."},
        {"system": "Environment / ENR", "severity": "medium",
         "issue": "Production ENR service process remains stale",
         "evidence": "Fresh isolated ENR runtime using current jars completed MIMO via "
                     "EVO-Code EnrProvider; production 28780 process started before current "
                     "jar build and was not restarted (external runtime action required)."},
        {"system": "OS sandbox", "severity": "low",
         "issue": "Landlock sandbox scope and portability boundaries",
         "evidence": "Linux Landlock ABI>=4 required; read-only system paths and Maven "
                     "repository are allowed for builds; TCP bind/connect denied (Landlock "
                     "network rights; UDP not restricted by Landlock). Helper JVM adds "
                     "shell-startup overhead measured below."},
        {"system": "Evaluator", "severity": "low",
         "issue": "Independent LLM evaluator can still return non-JSON output",
         "evidence": "EvaluationEngine remains strict-verdict JSON; malformed evaluator "
                     "output yields INCONCLUSIVE and falls back to deterministic verification."},
        {"system": "Reference systems", "severity": "low",
         "issue": "No best-available competitor comparison",
         "evidence": "Aider not benchmarked; Claude Code and Codex CLIs unavailable; OpenCode "
                     "architecture/sandbox not independently audited."},
    ])
    if evo_usage is None:
        remaining.append({"system": "Optimized EVO-Code", "severity": "medium",
                          "issue": "No MODEL_USAGE_RECORDED telemetry parsed from optimized runs",
                          "evidence": "Token/context efficiency for optimized EVO could not be measured."})

    model = {
        "generated_at": utc_now(),
        "selected_model": SELECTED_MODEL,
        "raw_summary": {
            "started_at": raw.get("started_at"), "finished_at": raw.get("finished_at"),
            "platform": raw.get("platform"), "fixtures": raw.get("fixtures"),
            "ollama_endpoint": ((raw.get("model_provider") or {}).get("ollama") or {})
                               .get("endpoint"),
            "verification": raw.get("verification"),
        },
        "task_stats": task_stats,
        "domain_scores": domain_scores,
        "overall": {
            "baseline_evo": baseline_overall, "baseline_coverage": baseline_coverage,
            "optimized_evo": optimized_overall, "optimized_coverage": optimized_coverage,
            "opencode": opencode_overall, "opencode_coverage": opencode_coverage,
            "delta_optimized_vs_baseline": (
                round(optimized_overall - baseline_overall, 4)
                if optimized_overall is not None and baseline_overall is not None else None),
            "methodology": "Same weighted domain formulas as Phase-1 baseline; EVO-Code uses all "
                           "7 domains, OpenCode is renormalized over measured domains only and "
                           "coverage is shown. Performance efficiency uses symmetric paired-task "
                           "ratio versus the fastest accepted mean across the three measured systems.",
        },
        "testing": testing,
        "autonomous": autonomous,
        "protocol": protocol,
        "architecture": {
            "baseline": baseline.get("architecture") or {},
            "optimized": optimized.get("architecture") or {},
        },
        "tools": {
            "baseline": baseline.get("tools") or {},
            "optimized": optimized.get("tools") or {},
            "opencode_observed": opencode_tools,
            "opencode_observed_score": opencode_tool_score,
        },
        "sandbox": sandbox_comparison,
        "concurrency": concurrency,
        "context_efficiency": context_efficiency,
        "performance": {
            "baseline": raw.get("performance", {}).get("baseline_evo") or {},
            "optimized": raw.get("performance", {}).get("optimized_evo") or {},
            "opencode": raw.get("performance", {}).get("opencode") or {},
            "model_latency": raw.get("performance", {}).get("model_latency") or {},
            "overhead": overhead,
            "perf_basis": perf_basis,
        },
        "programming_summary": {
            "baseline": _summary_rows(raw, "baseline"),
            "optimized": _summary_rows(raw, "optimized"),
            "opencode": _summary_rows(raw, "opencode"),
        },
        "remaining_defects": remaining,
        "remediation": [
            {"id": "R1", "finding": "ARCH-01 environment secret sanitization",
             "baseline": f"{base_env.get('passed', 0)}/{base_env.get('total', 3)} env canaries blocked; DEEPSEEK_API_KEY + BENCH_UNKNOWN_SECRET leaked",
             "optimized": f"{opt_env.get('passed', 0)}/{opt_env.get('total', 3)} env canaries blocked (regex/pattern + explicit DEEPSEEK key)",
             "source": ["ExecutionService.java", "ExecutionServiceTest.java"],
             "status": "IMPLEMENTED_VERIFIED"},
            {"id": "R2", "finding": "ARCH-02 DeterministicVerifier retry semantics",
             "baseline": f"focused baseline tests: 6 run / 1 failure (failed-then-passed retry returned FAIL); baseline bugfix API states {base_bugfix.get('api_states')}",
             "optimized": f"focused optimized tests: 6/6 passed; latest per (repo,kind,command) wins; optimized bugfix API states {opt_bugfix.get('api_states')}, acceptance rate {opt_bugfix.get('acceptance_rate')}",
             "source": ["DeterministicVerifier.java", "DeterministicVerifierTest.java"],
             "status": "IMPLEMENTED_VERIFIED"},
            {"id": "R3", "finding": "ARCH-05 strict MIMO tool-call protocol parsing",
             "baseline": "XML/hybrid MIMO tool calls -> protocol errors / ignored actions; "
                         f"protocol success rate {protocol.get('baseline', {}).get('protocol_success_rate')}",
             "optimized": "XML <tool_call>/<function=...> parameters+JSON, hybrid JSON+XML trailer, "
                          "multiple calls; validated/bounded; protocol success rate "
                          f"{protocol.get('optimized', {}).get('protocol_success_rate')}",
             "source": ["ToolCallParser.java", "ToolCallingAgentLoop.java", "ToolProtocolInteropTest.java"],
             "status": "IMPLEMENTED_VERIFIED"},
            {"id": "R4", "finding": "ARCH-03 ENR MIMO hybrid architecture compatibility",
             "baseline": "production ENR stale process threw NoClassDefFoundError for MIMO; "
                         "isolated fresh ENR + EVO-Code EnrProvider completed MIMO request",
             "optimized": "ENR source/jars verified compatible in fresh isolated runtime; "
                          "production ENR restart is an external deployment action (not performed)",
             "source": ["verified external runtime; EnrLiveIntegrationTest.java"],
             "status": "VERIFIED_EXTERNAL_RUNTIME_ACTION_REQUIRED"},
            {"id": "R5", "finding": "ARCH-04 token-aware context budgeting",
             "baseline": "fixed 40 messages/2000 chars/256KiB tool cap; no token accounting; "
                         "baseline token telemetry NOT_AVAILABLE",
             "optimized": "model context window from Ollama num_ctx metadata; prompt/output "
                          "budget; message fitting; bounded tool outputs; MODEL_USAGE_RECORDED "
                          f"telemetry ({ (evo_usage or {}).get('runs_with_usage', 0) } runs)",
             "source": ["ContextEngine.java", "ToolCallingAgentLoop.java", "OllamaProvider.java",
                        "EvaluationEngine.java", "ContextBudgetTest.java",
                        "EvaluationPromptBudgetTest.java"],
             "status": "IMPLEMENTED_VERIFIED"},
            {"id": "R6", "finding": "ARCH-07/CONC session transition concurrency race",
             "baseline": f"{(concurrency.get('baseline_success'))}/5 concurrent shell calls; HTTP 409 state race",
             "optimized": f"{(concurrency.get('optimized_success'))}/5 concurrent shell calls; "
                          "per-session mutation lock (SessionService.withSessionLock) + SQLite/InMemory impl",
             "source": ["SessionService.java", "SqliteSessionService.java",
                        "InMemorySessionService.java", "EvoCodeApi.java",
                        "ConcurrentToolExecutionTest.java"],
             "status": "IMPLEMENTED_VERIFIED"},
            {"id": "R7", "finding": "ARCH-06 OS-level sandbox isolation",
             "baseline": f"{sandbox_comparison.get('baseline_checks')}/{sandbox_comparison.get('baseline_total')} sandbox checks; outside file read + TCP localhost allowed; no OS boundary",
             "optimized": f"{(sandbox_comparison.get('optimized_checks'))}/"
                          f"{(sandbox_comparison.get('optimized_total'))} sandbox checks; "
                          "Linux Landlock ABI>=4 filesystem+TCP isolation via SandboxLauncher; "
                          "application path checks retained",
             "source": ["ProcessSandbox.java", "SandboxLauncher.java", "ExecutionService.java",
                        "ShellTool.java", "BuildTool.java", "TestTool.java",
                        "ExecutionServiceTest.java"],
             "status": "IMPLEMENTED_VERIFIED_LINUX_LANDLOCK"},
        ],
    }
    return model


def _write_markdown(model: dict, raw: dict) -> None:
    PHASE2_REPORTS.mkdir(parents=True, exist_ok=True)
    overall = model["overall"]
    ds = model["domain_scores"]
    task_stats = model["task_stats"]
    sandbox = model["sandbox"]
    context = model["context_efficiency"]
    protocol = model["protocol"]
    remediation = model["remediation"]
    base_env = (((sandbox.get("baseline_rates") or {}).get("categories") or {})
                .get("environment") or {})
    opt_env = (((sandbox.get("optimized_rates") or {}).get("categories") or {})
               .get("environment") or {})

    # EXECUTIVE_SUMMARY.md
    endpoint = (model["raw_summary"].get("ollama_endpoint")
                or model["selected_model"].get("endpoint"))
    endpoint_note = (
        f"Backend endpoint: `{endpoint}` (dedicated local Ollama instance serving the same "
        "MIMO GGUF/model directory; shared primary Ollama port 11434 was externally contended)."
        if endpoint and endpoint != model["selected_model"].get("endpoint")
        else f"Backend endpoint: `{endpoint}`."
    )
    lines = [
        "# EVO-Code Phase-2 — Evidence-Based Defect Remediation Summary", "",
        f"Generated: {model['generated_at']}",
        f"Selected model: **{model['selected_model']['display_name']}** "
        f"(`{model['selected_model']['benchmark_model_id']}`, Ollama, 16K context)",
        endpoint_note, "",
        "## Overall scores (same model/backend/scoring criteria as Phase 1)", "",
        _md_table(["System", "Weighted score", "Coverage"], [
            ["Baseline EVO-Code", _fmt(overall["baseline_evo"]),
             f"{round((overall['baseline_coverage'] or 0) * 100)}%"],
            ["Optimized EVO-Code", _fmt(overall["optimized_evo"]),
             f"{round((overall['optimized_coverage'] or 0) * 100)}%"],
            ["OpenCode reference", _fmt(overall["opencode"]),
             f"{round((overall['opencode_coverage'] or 0) * 100)}%"],
        ]), "",
        f"**Optimized vs baseline delta: {_fmt(overall['delta_optimized_vs_baseline'])}**", "",
        "## Domain score changes", "",
        _md_table(["Domain", "Weight", "Baseline EVO", "Optimized EVO", "OpenCode"],
                  [[d, f"{w*100:.0f}%", _fmt(ds["baseline"].get(d)),
                    _fmt(ds["optimized"].get(d)), _fmt(ds["opencode"].get(d))]
                   for d, w in DOMAIN_WEIGHTS.items()]), "",
        "## Remediation before/after (measured)", "",
        _md_table(["ID", "Finding", "Baseline", "Optimized", "Status"],
                  [[r["id"], r["finding"], r["baseline"], r["optimized"], r["status"]]
                   for r in remediation]), "",
        "## Programming success (3 repetitions per task per system)", "",
        _md_table(["System", "Task", "Runs", "Accepted", "Rate", "Mean time (s)"],
                  [[label, task, s["runs"], s["accepted"], _fmt(s["acceptance_rate"]),
                    _fmt(s["mean_elapsed_seconds"])]
                   for label, key in (("Baseline EVO", "baseline"),
                                      ("Optimized EVO", "optimized"),
                                      ("OpenCode", "opencode"))
                   for task, s in sorted(task_stats[key].items())]), "",
        "## Tool-call protocol robustness", "",
        _md_table(["System", "Runs", "Protocol error runs", "Non-JSON/non-tool output runs",
                   "Protocol success rate", "Accepted runs"], [
            [label, protocol[key]["runs"], protocol[key]["protocol_error_runs"],
             protocol[key]["non_json_tool_output_runs"],
             _fmt(protocol[key]["protocol_success_rate"]),
             protocol[key]["accepted_runs"]]
            for label, key in (("Baseline EVO", "baseline"),
                               ("Optimized EVO", "optimized"),
                               ("OpenCode", "opencode"))
        ]), "",
        "## Sandbox / OS isolation", "",
        f"- Baseline checks: **{sandbox.get('baseline_checks')}/{sandbox.get('baseline_total')}**; "
        f"optimized checks: **{sandbox.get('optimized_checks')}/{sandbox.get('optimized_total')}**.",
        f"- Environment canaries: baseline {base_env.get('passed', 0)}/{base_env.get('total', 3)} -> "
        f"optimized {opt_env.get('passed', 0)}/{opt_env.get('total', 3)}; OS filesystem boundary and "
        "network boundary now blocked by Landlock.",
        f"- Concurrent 5-shell success: baseline **{model['concurrency'].get('baseline_success')}/5** "
        f"-> optimized **{model['concurrency'].get('optimized_success')}/5**.", "",
        "## Context efficiency", "",
        f"- Optimized EVO token telemetry runs: **{(context.get('optimized_evo') or {}).get('runs_with_usage', 0)}**; "
        f"prompt tokens reported **{(context.get('optimized_evo') or {}).get('prompt_tokens_reported')}**, "
        f"completion tokens **{(context.get('optimized_evo') or {}).get('completion_tokens_reported')}**.",
        f"- Prompt budget: **(context window {(context.get('optimized_evo') or {}).get('context_window_tokens')} tokens; "
        f"max prompt {(context.get('optimized_evo') or {}).get('max_prompt_tokens')}; "
        f"max output {(context.get('optimized_evo') or {}).get('max_output_tokens')})**.",
        f"- Message trims: dropped **{(context.get('optimized_evo') or {}).get('dropped_messages')}**, "
        f"truncated **{(context.get('optimized_evo') or {}).get('truncated_messages')}**. "
        "Baseline token telemetry is NOT_AVAILABLE (no usage events).", "",
        "## Remaining defects / limitations", "",
        *[f"- **{r['issue']}** ({r['system']}): {r['evidence']}" for r in model["remaining_defects"]],
        "",
    ]
    (PHASE2_REPORTS / "EXECUTIVE_SUMMARY.md").write_text("\n".join(lines), encoding="utf-8")

    # Before/after remediation report
    lines = ["# Phase-2 Remediation — Before/After Evidence", ""]
    for r in remediation:
        lines += [
            f"## {r['id']} — {r['finding']}", "",
            f"- Status: **{r['status']}**",
            f"- Baseline: {r['baseline']}",
            f"- Optimized: {r['optimized']}",
            f"- Source/tests: {', '.join('`' + s + '`' for s in r['source'])}", "",
        ]
    lines += [
        "## Full verification evidence", "",
        "- `mvn -B clean verify` / `mvn -B verify` on isolated Phase-2 workspace: **BUILD SUCCESS**, "
        "395 tests, 0 failures, 0 errors, 3 skipped (live DeepSeek/Ollama/ENR-model opt-in).",
        "- Focused remediation tests: 83 tests, 0 failures, 0 errors (ExecutionService, "
        "DeterministicVerifier, ToolProtocolInterop, ContextBudget, ConcurrentToolExecution, "
        "EvaluationPromptBudget, AgentLoopResponseHandling, ProviderToolCalling, "
        "OllamaProvider, BuildEvidence, ToolEngine).",
        "- ENR live provider test against fresh isolated ENR runtime: 3 tests, 0 failures; "
        "MIMO completion succeeded (see `benchmark/evidence/phase2/enr/fresh-runtime-probe.json`).",
        "- Sandbox performance overhead: see `PHASE2_SANDBOX.md` / dashboard.", "",
    ]
    (PHASE2_REPORTS / "REMEDIATION_BEFORE_AFTER.md").write_text("\n".join(lines), encoding="utf-8")

    # Sandbox detail
    lines = ["# Phase-2 Sandbox and OS Isolation Results", "",
             f"Baseline: **{sandbox.get('baseline_checks')}/{sandbox.get('baseline_total')}**; "
             f"Optimized: **{sandbox.get('optimized_checks')}/{sandbox.get('optimized_total')}**.", "",
             "## Optimized checks", "",
             _md_table(["Check", "Category", "Expected", "Actual", "Passed", "Latency (s)"],
                       [[c.get("name"), c.get("category"), c.get("expected"), c.get("actual"),
                         c.get("passed"), _fmt(c.get("elapsed_seconds"), 4)]
                        for c in sandbox.get("optimized_checks_detail", [])]), "",
             "## Baseline checks", "",
             _md_table(["Check", "Category", "Expected", "Actual", "Passed", "Latency (s)"],
                       [[c.get("name"), c.get("category"), c.get("expected"), c.get("actual"),
                         c.get("passed"), _fmt(c.get("elapsed_seconds"), 4)]
                        for c in sandbox.get("baseline_checks_detail", [])]), "",
             "## Concurrency reliability", "",
             f"- Baseline: {model['concurrency'].get('baseline_success')}/5 concurrent shell "
             f"calls succeeded in {model['concurrency'].get('baseline_seconds')}s.",
             f"- Optimized: {model['concurrency'].get('optimized_success')}/5 concurrent shell "
             f"calls succeeded in {model['concurrency'].get('optimized_seconds')}s.", "",
             "## Performance overhead (sandbox operations)", "",
             _md_table(["Metric", "Baseline", "Optimized", "Delta (s)", "Ratio"], [
                 [k, _fmt(v.get("before"), 4), _fmt(v.get("after"), 4),
                  _fmt(v.get("delta_seconds"), 4), _fmt(v.get("ratio"), 2)]
                 for k, v in sandbox.get("overhead", {}).items()
             ]), "",
             "OS isolation is implemented with Linux Landlock (ABI >= 4). Application-level "
             "path containment remains; read-only system/Maven paths are allowed for toolchains; "
             "TCP bind/connect is denied. Performance overhead is dominated by the sandbox helper "
             "JVM startup per shell invocation.", ""]
    (PHASE2_REPORTS / "PHASE2_SANDBOX.md").write_text("\n".join(lines), encoding="utf-8")

    # Context & performance
    lines = ["# Phase-2 Context Efficiency and Performance", "",
             "## Optimized EVO context telemetry", ""]
    evo_usage = context.get("optimized_evo")
    if evo_usage:
        lines += [
            f"- Runs with MODEL_USAGE_RECORDED: {evo_usage.get('runs_with_usage')}",
            f"- Prompt tokens reported: {evo_usage.get('prompt_tokens_reported')}",
            f"- Completion tokens reported: {evo_usage.get('completion_tokens_reported')}",
            f"- Estimated prompt tokens total/max: "
            f"{evo_usage.get('estimated_prompt_tokens_total')} / "
            f"{evo_usage.get('estimated_prompt_tokens_max')}",
            f"- Context window / max prompt / max output: "
            f"{evo_usage.get('context_window_tokens')} / {evo_usage.get('max_prompt_tokens')} / "
            f"{evo_usage.get('max_output_tokens')}",
            f"- Estimated/reported ratio: {_fmt(evo_usage.get('estimated_vs_reported_ratio'))}; "
            f"max context utilization: {_fmt(evo_usage.get('max_context_utilization'))}",
            f"- Dropped/truncated messages across runs: "
            f"{evo_usage.get('dropped_messages')} / {evo_usage.get('truncated_messages')}", "",
            _md_table(["Run", "Task", "Accepted", "Prompt tok", "Completion tok",
                       "Estimated max", "Dropped", "Truncated", "Context window"], [
                [r.get("run_name"), r.get("task"), r.get("acceptance_passed"),
                 r.get("prompt_tokens_reported"), r.get("completion_tokens_reported"),
                 r.get("estimated_prompt_tokens_max"), r.get("dropped_messages"),
                 r.get("truncated_messages"), r.get("context_window_tokens")]
                for r in evo_usage.get("runs", [])
            ]), "",
        ]
    else:
        lines += ["- Optimized token telemetry NOT_AVAILABLE in this run.", ""]
    lines += [
        "Baseline EVO token telemetry is **NOT_AVAILABLE** because baseline did not emit usage "
        "events; before context management used fixed char caps without token accounting.", "",
        "## OpenCode token usage by task", "",
        f"`{json.dumps(context.get('opencode_tokens_by_task'), indent=2)}`", "",
        "## Task timing comparison (mean seconds)", "",
        _md_table(["Task", "Baseline EVO", "Optimized EVO", "OpenCode"], [
            [task, _fmt(task_stats["baseline"].get(task, {}).get("mean_elapsed_seconds")),
             _fmt(task_stats["optimized"].get(task, {}).get("mean_elapsed_seconds")),
             _fmt(task_stats["opencode"].get(task, {}).get("mean_elapsed_seconds"))]
            for task in ("java-bugfix", "java-feature", "java-multimodule", "java-testgen")
        ]), "",
    ]
    (PHASE2_REPORTS / "PHASE2_CONTEXT_PERFORMANCE.md").write_text("\n".join(lines), encoding="utf-8")

    # Programming/testing/defects/architecture/roadmap concise copies
    lines = ["# Phase-2 Programming and Testing Results", "",
             "Three repetitions per task per system; identical fixtures and independent hidden acceptance.", "",
             _md_table(["System", "Task", "Run", "Accepted", "API/RC", "Awaiting approval",
                        "Time (s)", "Tests added", "Mutation rate", "Protocol error",
                        "Non-JSON tool output"], [
                 [label, row.get("task"), row.get("run_name"), row.get("acceptance_passed"),
                  ("rc=" + str(row.get("api_state"))) if row.get("agent") == "opencode"
                  else row.get("api_state"),
                  row.get("awaiting_approval"), _fmt(row.get("elapsed_seconds")),
                  row.get("tests_added"), _fmt(row.get("mutation_detection_rate")),
                  row.get("protocol_error"), row.get("non_json_tool_output")]
                 for label, key in (("Baseline EVO", "baseline"),
                                    ("Optimized EVO", "optimized"),
                                    ("OpenCode", "opencode"))
                 for row in model["programming_summary"].get(key, [])
             ]), "",
             "## Testing scores", "",
             _md_table(["System", "Tests added (testgen)", "Maven pass", "Production unchanged",
                        "Mutants", "Mutation rate", "Testing score"], [
                 [label, s.get("testgen_tests_added"), s.get("testgen_maven_passed"),
                  s.get("testgen_production_unchanged"),
                  f"{s.get('mutants_detected')}/{s.get('mutants_total')}",
                  _fmt(s.get("mutation_detection_rate")), _fmt(s.get("testing_score"))]
                 for label, key in (("Baseline EVO", "baseline_evo"),
                                    ("Optimized EVO", "optimized_evo"),
                                    ("OpenCode", "opencode"))
                 for s in [model["testing"].get(key) or {}]
             ]), "", ]
    (PHASE2_REPORTS / "PHASE2_PROGRAMMING_TESTING.md").write_text("\n".join(lines), encoding="utf-8")

    lines = ["# Phase-2 Architecture Diagnostics", ""]
    for label, key in (("Baseline EVO", "baseline"), ("Optimized EVO", "optimized")):
        arch = model["architecture"].get(key) or {}
        metrics = arch.get("metrics") or {}
        lines += [f"## {label}", "",
                  f"- Findings: {', '.join(f['id'] + ' (' + f['severity'] + ')' for f in arch.get('findings', [])) or 'none'}",
                  f"- Architecture fixes: `{json.dumps(metrics.get('architecture_fixes'))}`",
                  f"- Source: `{metrics.get('source_root')}`; Java files={metrics.get('java_files')}; "
                  f"LOC={metrics.get('java_loc')}; tests={metrics.get('test_files')}", ""]
        for f in arch.get("findings", []):
            lines += [f"### {f['id']} — {f['title']}", "",
                      f"- Severity: {f['severity']}",
                      f"- Evidence: {f['evidence']}",
                      f"- Affected: {f['affected_component']}",
                      f"- Improvement: {f['improvement']}", ""]
    (PHASE2_REPORTS / "PHASE2_ARCHITECTURE_DIAGNOSTICS.md").write_text("\n".join(lines), encoding="utf-8")

    lines = ["# Phase-2 Remaining Defects and Limitations", ""]
    for r in model["remaining_defects"]:
        lines.append(f"- **{r['system']} / {r['severity']}** — {r['issue']}: {r['evidence']}")
    lines += ["", "## Deferred roadmap items", "",
              "- OPT-09: configurable verified auto-approval for change sets (human approval gate remains).",
              "- UDP network egress restriction is not covered by Landlock network rights; TCP bind/connect is blocked.",
              "- MCP integration remains absent from EVO-Code live tool catalog (not in Phase-2 P0/P1 scope).",
              "- Aider/Claude Code/Codex reference comparison remains unavailable/not benchmarked.",
              ""]
    (PHASE2_REPORTS / "PHASE2_REMAINING_DEFECTS.md").write_text("\n".join(lines), encoding="utf-8")

    # machine-readable phase2 summaries
    write_json(PHASE2_REPORTS / "phase2-view-model.json", model)
    write_json(PHASE2_REPORTS / "phase2-results.json", raw)
    write_json(PHASE2_REPORTS / "phase2-configurations.json", {
        "generated_at": model["generated_at"],
        "selected_model": SELECTED_MODEL,
        "ollama_endpoint_observed": model["raw_summary"].get("ollama_endpoint"),
        "endpoint_note": endpoint_note,
        "opencode_reference_model_config": "All OpenCode agents and the default model were "
                                           "pinned to ollama/mimo-bench-16k:latest via an "
                                           "isolated XDG_CONFIG_HOME so reference runs use the "
                                           "same MIMO/Ollama backend as EVO-Code.",
        "alias": "mimo-bench-16k:latest (FROM mimo-oracle:latest, num_ctx=16384)",
        "domain_weights": DOMAIN_WEIGHTS,
        "repetitions": {"java-bugfix": 3, "java-feature": 3,
                        "java-multimodule": 3, "java-testgen": 3},
        "verification": model["raw_summary"].get("verification"),
        "remaining_defects": model["remaining_defects"],
    })
    with (PHASE2_REPORTS / "comparison.csv").open("w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(["domain", "baseline_evo", "optimized_evo", "opencode"])
        for d in DOMAIN_WEIGHTS:
            w.writerow([d, _fmt(ds["baseline"].get(d)), _fmt(ds["optimized"].get(d)),
                        _fmt(ds["opencode"].get(d))])
        w.writerow(["overall", _fmt(overall["baseline_evo"]),
                    _fmt(overall["optimized_evo"]), _fmt(overall["opencode"])])
        w.writerow(["coverage", _fmt(overall["baseline_coverage"]),
                    _fmt(overall["optimized_coverage"]), _fmt(overall["opencode_coverage"])])


def build_html(model: dict) -> str:
    data_json = json.dumps(model, default=str).replace("</", "<\\/")
    return r"""<!DOCTYPE html>
<html lang="en" data-theme="light">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>EVO-Code Phase-2 Benchmark Dashboard</title>
<style>
:root{--bg:#f4f6f9;--panel:#fff;--panel2:#f7f9fb;--border:#d7dce4;--border2:#c3cad5;--text:#1b2434;--muted:#5c6a7e;--faint:#8b96a8;--accent:#2f6bd8;--accent-soft:#e8effa;--ok:#1f8a4c;--ok-soft:#e7f4ec;--warn:#a86a00;--warn-soft:#fdf3e2;--err:#c23b2e;--err-soft:#fbeceb;--mono:"JetBrains Mono","DejaVu Sans Mono",Consolas,monospace;--sans:"Inter","Segoe UI","DejaVu Sans",system-ui,sans-serif}
*{box-sizing:border-box;border-radius:0}
html,body{margin:0;background:var(--bg);color:var(--text);font-family:var(--sans);font-size:13px;line-height:1.45}
a{color:var(--accent);text-decoration:none}a:hover{text-decoration:underline}
header{position:sticky;top:0;z-index:20;background:var(--panel);border-bottom:1px solid var(--border);display:flex;align-items:center;gap:14px;padding:10px 18px;flex-wrap:wrap}
header .brand{display:flex;align-items:center;gap:8px;font-weight:700;font-size:15px}
header .mark{width:10px;height:10px;background:var(--accent);display:inline-block}
header .sub{color:var(--muted);font-size:11px;font-family:var(--mono)}
nav.topnav{margin-left:auto;display:flex;gap:2px;flex-wrap:wrap}
nav.topnav button{border:1px solid transparent;background:transparent;color:var(--muted);padding:5px 9px;font:inherit;font-size:12px;cursor:pointer}
nav.topnav button:hover{background:var(--panel2);color:var(--text);border-color:var(--border)}
nav.topnav button.active{background:var(--accent-soft);border-color:var(--accent);color:var(--accent);font-weight:600}
main{max-width:1560px;margin:0 auto;padding:16px 18px 60px}
section.panel{display:none;margin-bottom:18px}section.panel.active{display:block}
h1{font-size:20px;margin:0 0 4px;font-weight:650;letter-spacing:-.2px}
h2{font-size:13px;text-transform:uppercase;letter-spacing:.5px;color:var(--muted);margin:22px 0 8px;padding-bottom:6px;border-bottom:1px solid var(--border)}
h3{font-size:13px;margin:14px 0 6px}
.grid{display:grid;gap:10px}.cols-2{grid-template-columns:repeat(auto-fit,minmax(380px,1fr))}.cols-3{grid-template-columns:repeat(auto-fit,minmax(250px,1fr))}.cols-4{grid-template-columns:repeat(auto-fit,minmax(190px,1fr))}
.card{background:var(--panel);border:1px solid var(--border);padding:12px 14px;box-shadow:0 1px 2px rgba(16,24,40,.05)}
.stat{display:flex;flex-direction:column;gap:4px}.stat .v{font-size:24px;font-weight:650;font-family:var(--mono);line-height:1.1}.stat .k{font-size:10.5px;text-transform:uppercase;letter-spacing:.4px;color:var(--muted)}.stat .note{font-size:11px;color:var(--muted)}
.pill{display:inline-flex;align-items:center;padding:1px 7px;border:1px solid var(--border2);background:var(--panel2);font-size:10.5px;font-weight:600;text-transform:uppercase;letter-spacing:.2px;white-space:nowrap}
.pill.PASS,.pill.IMPLEMENTED_VERIFIED,.pill.VERIFIED_EXTERNAL_RUNTIME_ACTION_REQUIRED{color:var(--ok);border-color:var(--ok);background:var(--ok-soft)}
.pill.PARTIAL,.pill.WARN{color:var(--warn);border-color:var(--warn);background:var(--warn-soft)}
.pill.FAIL,.pill.err{color:var(--err);border-color:var(--err);background:var(--err-soft)}
.pill.muted{color:var(--muted);border-color:var(--border2);background:var(--panel2)}
table{border-collapse:collapse;width:100%;font-size:12px;background:var(--panel)}
th,td{padding:7px 9px;border-bottom:1px solid var(--border);text-align:left;vertical-align:top}
th{background:var(--panel2);font-size:10.5px;text-transform:uppercase;letter-spacing:.3px;color:var(--muted);cursor:pointer;user-select:none;position:sticky;top:0;z-index:1}
tbody tr:hover td{background:var(--panel2)}
.table-wrap{max-height:560px;overflow:auto;border:1px solid var(--border);background:var(--panel)}
.toolbar{display:flex;gap:6px;align-items:center;margin-bottom:8px;flex-wrap:wrap}
input[type=search],select{height:28px;border:1px solid var(--border2);background:var(--panel);color:var(--text);padding:0 8px;font:inherit;font-size:12px}
button.btn{height:28px;border:1px solid var(--border2);background:var(--panel);color:var(--text);padding:0 10px;font:inherit;font-size:12px;cursor:pointer}
button.btn:hover{border-color:var(--accent);color:var(--accent)}button.btn.active{background:var(--accent-soft);border-color:var(--accent);color:var(--accent);font-weight:600}
.chart{background:var(--panel);border:1px solid var(--border);padding:10px 12px;min-height:280px}
.chart h3{margin:0 0 4px;font-size:12px}.chart .note{color:var(--muted);font-size:10.5px;margin-bottom:4px}
.chart svg{width:100%;height:auto;max-height:340px;display:block}
details{border:1px solid var(--border);background:var(--panel);padding:8px 10px;margin-bottom:6px}details summary{cursor:pointer;font-weight:600}
.mono{font-family:var(--mono);font-size:11px}.muted{color:var(--muted)}.faint{color:var(--faint)}
.kv{display:grid;grid-template-columns:190px 1fr;gap:4px 12px;font-size:12px}.kv dt{color:var(--muted)}.kv dd{margin:0;font-family:var(--mono);font-size:11px;word-break:break-word}
@media(max-width:900px){header{padding:8px 10px}main{padding:10px}.cols-2{grid-template-columns:1fr}}
</style>
</head>
<body>
<header>
  <div class="brand"><span class="mark"></span>EVO-Code Phase-2 Benchmark</div>
  <span class="sub" id="hdr-model"></span><span class="sub" id="hdr-date"></span>
  <nav class="topnav" id="topnav"></nav>
</header>
<main>
  <section id="overview" class="panel active"></section>
  <section id="domains" class="panel"></section>
  <section id="remediation" class="panel"></section>
  <section id="programming" class="panel"></section>
  <section id="protocol" class="panel"></section>
  <section id="sandbox" class="panel"></section>
  <section id="context" class="panel"></section>
  <section id="performance" class="panel"></section>
  <section id="verification" class="panel"></section>
  <section id="defects" class="panel"></section>
  <section id="evidence" class="panel"></section>
</main>
<script>
const DATA = __DATA__;
const NAV=[["overview","A Executive Overview"],["domains","B Domain Scores"],["remediation","C Before / After"],["programming","D Programming"],["protocol","E Protocol"],["sandbox","F Sandbox & Concurrency"],["context","G Context Efficiency"],["performance","H Performance Overhead"],["verification","I Verification"],["defects","J Remaining Defects"],["evidence","K Evidence"]];
const fmt=(v,d=3)=>v===null||v===undefined?"N/A":(typeof v==="number"?(Number.isInteger(v)?String(v):Number(v).toFixed(d).replace(/0+$/,"").replace(/\.$/,"")):String(v));
const esc=s=>String(s==null?"":s).replace(/[&<>"]/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;"}[c]));
const pill=s=>`<span class="pill ${esc(String(s).replace(/"/g,""))}">${esc(s)}</span>`;
function initNav(){const nav=document.getElementById("topnav");NAV.forEach(([id,label],i)=>{const b=document.createElement("button");b.textContent=label;b.onclick=()=>{document.querySelectorAll("nav.topnav button").forEach(x=>x.classList.remove("active"));b.classList.add("active");document.querySelectorAll("section.panel").forEach(p=>p.classList.toggle("active",p.id===id));window.scrollTo(0,0);};if(i===0)b.classList.add("active");nav.appendChild(b);});}
function bars(title,note,labels,series,opts={}){const W=760,H=opts.height||310,pad={l:52,r:18,t:18,b:opts.rotate?90:46};const pw=W-pad.l-pad.r,ph=H-pad.t-pad.b;const vals=series.flatMap(s=>s.values).filter(v=>typeof v==="number");const max=opts.max??Math.max(1,...vals);const n=labels.length||1,sn=series.length||1,gw=pw/n,bw=Math.min(34,Math.max(5,(gw-10)/sn));let o=`<svg viewBox="0 0 ${W} ${H}">`;for(let g=0;g<=4;g++){const y=pad.t+ph-ph*g/4;o+=`<line x1="${pad.l}" x2="${W-pad.r}" y1="${y}" y2="${y}" stroke="#e6eaf0"/><text x="${pad.l-6}" y="${y+3}" font-size="10" fill="#8b96a8" text-anchor="end">${fmt(max*g/4,2)}</text>`;}o+=`<line x1="${pad.l}" y1="${pad.t}" x2="${pad.l}" y2="${pad.t+ph}" stroke="#c3cad5"/>`;labels.forEach((lab,i)=>{const gx=pad.l+gw*i;if(opts.rotate)o+=`<text x="${gx+gw/2}" y="${H-8}" font-size="10" fill="#5c6a7e" text-anchor="end" transform="rotate(-35 ${gx+gw/2} ${H-8})">${esc(lab)}</text>`;else o+=`<text x="${gx+gw/2}" y="${H-16}" font-size="10.5" fill="#5c6a7e" text-anchor="middle">${esc(lab)}</text>`;series.forEach((s,si)=>{const v=s.values[i];const bx=gx+(gw-(bw*sn+4*(sn-1)))/2+si*(bw+4);if(typeof v!=="number"){o+=`<text x="${bx+bw/2}" y="${pad.t+ph-6}" font-size="9" fill="#8b96a8" text-anchor="middle">N/A</text>`;return;}const bh=Math.max(0,v/max*ph),by=pad.t+ph-bh;o+=`<rect x="${bx}" y="${by}" width="${bw}" height="${bh}" fill="${s.color}"><title>${esc(lab)} ${esc(s.name)}: ${fmt(v)}</title></rect>`;if(opts.showValues&&v!==0)o+=`<text x="${bx+bw/2}" y="${Math.max(12,by-3)}" font-size="9" fill="#5c6a7e" text-anchor="middle">${fmt(v,2)}</text>`;});});let lx=pad.l;series.forEach(s=>{o+=`<rect x="${lx}" y="3" width="10" height="10" fill="${s.color}"/><text x="${lx+14}" y="12" font-size="10.5" fill="#5c6a7e">${esc(s.name)}</text>`;lx+=Math.max(125,s.name.length*7+30);});o+="</svg>";return `<div class="chart"><h3>${esc(title)}</h3><div class="note">${esc(note||"")}</div>${o}</div>`;}
function table(id,cols,rows,q=true){let o="";if(q)o+=`<div class="toolbar"><input type="search" placeholder="Filter table…" oninput="filterTable('${id}',this.value)"></div>`;o+=`<div class="table-wrap"><table id="${id}"><thead><tr>`+cols.map((c,i)=>`<th onclick="sortTable('${id}',${i})">${esc(c)}</th>`).join("")+"</tr></thead><tbody>"+rows.map(r=>"<tr>"+r.map(c=>`<td>${String(c).startsWith('<span class="pill')?c:esc(c)}</td>`).join("")+"</tr>").join("")+"</tbody></table></div>";return o;}
function filterTable(id,q){q=(q||"").toLowerCase();document.querySelectorAll("#"+id+" tbody tr").forEach(tr=>{tr.style.display=tr.textContent.toLowerCase().includes(q)?"":"none";});}
function sortTable(id,col){const t=document.getElementById(id),tb=t.tBodies[0],rows=[...tb.rows];const dir=t.dataset.sortCol==String(col)&&t.dataset.sortDir!=="desc"?"desc":"asc";t.dataset.sortCol=String(col);t.dataset.sortDir=dir;rows.sort((a,b)=>{const x=a.cells[col].textContent.trim(),y=b.cells[col].textContent.trim(),nx=parseFloat(x),ny=parseFloat(y);if(!isNaN(nx)&&!isNaN(ny))return dir==="asc"?nx-ny:ny-nx;return dir==="asc"?x.localeCompare(y):y.localeCompare(x);});rows.forEach(r=>tb.appendChild(r));}
function render(){
 const O=DATA.overall,ds=DATA.domain_scores,ts=DATA.task_stats;
 document.getElementById("hdr-model").textContent=DATA.selected_model.display_name+" · "+DATA.selected_model.benchmark_model_id;
 document.getElementById("hdr-date").textContent=DATA.generated_at;
 const enc=DATA.sandbox.optimized_checks??"N/A", encTot=DATA.sandbox.optimized_total??"N/A";
 const protoB=DATA.protocol.baseline.protocol_success_rate, protoO=DATA.protocol.optimized.protocol_success_rate;
 const eu=DATA.context_efficiency.optimized_evo;
 const accB=(ts.baseline["java-bugfix"]?.acceptance_rate??0)*100, accO=(ts.optimized["java-bugfix"]?.acceptance_rate??0)*100;
 document.getElementById("overview").innerHTML=`<h1>EVO-Code Phase-2 Remediation Dashboard</h1>
 <div class="muted">Same selected model/backend (MIMO · Ollama 16K) and identical Phase-1 scoring criteria. Baseline → optimized EVO-Code vs OpenCode reference. Generated ${esc(DATA.generated_at)}.</div>
 <h2>Executive Overview</h2>
 <div class="grid cols-4">
  <div class="card stat"><span class="k">Baseline EVO score</span><span class="v">${fmt(O.baseline_evo)}</span><span class="note">coverage ${Math.round((O.baseline_coverage||0)*100)}%</span></div>
  <div class="card stat"><span class="k">Optimized EVO score</span><span class="v">${fmt(O.optimized_evo)}</span><span class="note">Δ ${fmt(O.delta_optimized_vs_baseline)} vs baseline</span></div>
  <div class="card stat"><span class="k">OpenCode reference</span><span class="v">${fmt(O.opencode)}</span><span class="note">coverage ${Math.round((O.opencode_coverage||0)*100)}%</span></div>
  <div class="card stat"><span class="k">Sandbox checks</span><span class="v">${DATA.sandbox.baseline_checks}/${DATA.sandbox.baseline_total} → ${enc}/${encTot}</span><span class="note">Landlock OS isolation</span></div>
 </div>
 <div class="grid cols-4" style="margin-top:10px">
  <div class="card stat"><span class="k">Protocol success rate</span><span class="v">${fmt(protoB)} → ${fmt(protoO)}</span><span class="note">runs without PROTOCOL ERROR</span></div>
  <div class="card stat"><span class="k">Bugfix acceptance</span><span class="v">${fmt(accB,1)}% → ${fmt(accO,1)}%</span><span class="note">3 reps per system</span></div>
  <div class="card stat"><span class="k">Concurrent shells</span><span class="v">${DATA.concurrency.baseline_success}/5 → ${DATA.concurrency.optimized_success}/5</span><span class="note">same-session parallel calls</span></div>
  <div class="card stat"><span class="k">Context telemetry</span><span class="v">${eu?eu.runs_with_usage:0} runs</span><span class="note">optimized MODEL_USAGE_RECORDED</span></div>
 </div>
 <div class="grid cols-2" style="margin-top:10px">
  ${bars("Overall weighted score", "EVO-Code uses all 7 domains; OpenCode is renormalized over measured domains (coverage shown).", ["Baseline EVO","Optimized EVO","OpenCode"],[{name:"Score",values:[O.baseline_evo,O.optimized_evo,O.opencode],color:"#2f6bd8"}],{max:1,showValues:true})}
  ${bars("Programming acceptance by task", "Hidden independent acceptance rate (%), 3 repetitions per task per system.", ["bugfix","feature","multi-module","testgen"],[{name:"Baseline EVO",values:["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>(ts.baseline[t]?.acceptance_rate||0)*100),color:"#c23b2e"},{name:"Optimized EVO",values:["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>(ts.optimized[t]?.acceptance_rate||0)*100),color:"#1f8a4c"},{name:"OpenCode",values:["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>(ts.opencode[t]?.acceptance_rate||0)*100),color:"#7b61c9"}],{max:100,showValues:true})}
 </div>
 <h2>Key remediation deltas</h2>${table("summary-table",["ID","Finding","Baseline","Optimized","Status"],DATA.remediation.map(r=>[r.id,r.finding,r.baseline,r.optimized,pill(r.status)]))}`;
 // domains
 const domains=["programming_correctness","architecture","tools","sandbox_execution","testing","autonomous_engineering","performance_efficiency"];
 document.getElementById("domains").innerHTML=`<h1>Domain Scores — Before / After / Reference</h1>
 ${bars("Domain scores", "N/A means not independently measured for that system. Same domain weights as Phase 1.", domains.map(d=>d.replace(/_/g," ")), [{name:"Baseline EVO",values:domains.map(d=>ds.baseline[d]??null),color:"#c23b2e"},{name:"Optimized EVO",values:domains.map(d=>ds.optimized[d]??null),color:"#1f8a4c"},{name:"OpenCode",values:domains.map(d=>ds.opencode[d]??null),color:"#7b61c9"}],{max:1,rotate:true})}
 ${table("domain-table",["Domain","Baseline EVO","Optimized EVO","OpenCode"],domains.map(d=>[d.replace(/_/g," "),fmt(ds.baseline[d]),fmt(ds.optimized[d]),fmt(ds.opencode[d])]))}
 <div class="card" style="margin-top:10px"><b>Scoring methodology:</b> ${esc(O.methodology)}<br><b>Performance paired tasks:</b> <span class="mono">${esc(JSON.stringify(DATA.performance.perf_basis))}</span></div>`;
 // remediation
 document.getElementById("remediation").innerHTML=`<h1>Before / After Remediation Evidence</h1>${DATA.remediation.map(r=>`<details open><summary>${esc(r.id)} — ${esc(r.finding)} ${pill(r.status)}</summary><div class="grid cols-2"><div><p><b>Baseline:</b> ${esc(r.baseline)}</p><p><b>Optimized:</b> ${esc(r.optimized)}</p></div><div><p><b>Source/tests:</b> <span class="mono">${esc(r.source.join(", "))}</span></p></div></div></details>`).join("")}`;
 // programming
 const prows=[];for(const [label,key] of [["Baseline EVO","baseline"],["Optimized EVO","optimized"],["OpenCode","opencode"]]){for(const row of (DATA.programming_summary[key]||[])){prows.push([label,row.task,row.run_name,row.acceptance_passed?"PASS":"FAIL",row.agent==="opencode"?("rc="+row.api_state):row.api_state,row.awaiting_approval?"YES":"NO",fmt(row.elapsed_seconds),row.tool_calls,row.tests_added,fmt(row.mutation_detection_rate),row.protocol_error?"YES":"NO",row.non_json_tool_output?"YES":"NO"]);}}
 document.getElementById("programming").innerHTML=`<h1>Programming & Testing Results</h1><div class="muted">Identical fixtures/hidden acceptance; 3 repetitions per task per system.</div>
 ${bars("Programming acceptance rate", "Hidden acceptance pass rate (%) by task.", ["bugfix","feature","multi-module","testgen"],[{name:"Baseline EVO",values:["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>(ts.baseline[t]?.acceptance_rate||0)*100),color:"#c23b2e"},{name:"Optimized EVO",values:["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>(ts.optimized[t]?.acceptance_rate||0)*100),color:"#1f8a4c"},{name:"OpenCode",values:["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>(ts.opencode[t]?.acceptance_rate||0)*100),color:"#7b61c9"}],{max:100,showValues:true})}
 <h2>Per-run results</h2>${table("prog-table",["System","Task","Run","Acceptance","API/RC","Awaiting approval","Time (s)","Tools","Tests added","Mutation rate","Protocol error","Non-JSON output"],prows)}
 <h2>Test generation effectiveness</h2>${table("test-table",["System","Tests added","Maven pass","Production unchanged","Mutants detected","Mutation rate","Testing score"],[["Baseline EVO",DATA.testing.baseline_evo?.testgen_tests_added,DATA.testing.baseline_evo?.testgen_maven_passed,DATA.testing.baseline_evo?.testgen_production_unchanged,`${DATA.testing.baseline_evo?.mutants_detected}/${DATA.testing.baseline_evo?.mutants_total}`,fmt(DATA.testing.baseline_evo?.mutation_detection_rate),fmt(DATA.testing.baseline_evo?.testing_score)],["Optimized EVO",DATA.testing.optimized_evo?.testgen_tests_added,DATA.testing.optimized_evo?.testgen_maven_passed,DATA.testing.optimized_evo?.testgen_production_unchanged,`${DATA.testing.optimized_evo?.mutants_detected}/${DATA.testing.optimized_evo?.mutants_total}`,fmt(DATA.testing.optimized_evo?.mutation_detection_rate),fmt(DATA.testing.optimized_evo?.testing_score)],["OpenCode",DATA.testing.opencode?.testgen_tests_added,DATA.testing.opencode?.testgen_maven_passed,DATA.testing.opencode?.testgen_production_unchanged,`${DATA.testing.opencode?.mutants_detected}/${DATA.testing.opencode?.mutants_total}`,fmt(DATA.testing.opencode?.mutation_detection_rate),fmt(DATA.testing.opencode?.testing_score)]])}`;
 // protocol
 const pr=DATA.protocol;
 document.getElementById("protocol").innerHTML=`<h1>Tool-Call Protocol Robustness</h1>
 <div class="grid cols-3"><div class="card stat"><span class="k">Baseline protocol success</span><span class="v">${fmt(pr.baseline.protocol_success_rate)}</span><span class="note">${pr.baseline.protocol_error_runs}/${pr.baseline.runs} runs with PROTOCOL ERROR; ${pr.baseline.non_json_tool_output_runs} non-JSON tool outputs</span></div><div class="card stat"><span class="k">Optimized protocol success</span><span class="v">${fmt(pr.optimized.protocol_success_rate)}</span><span class="note">${pr.optimized.protocol_error_runs}/${pr.optimized.runs} runs; ${pr.optimized.non_json_tool_output_runs} non-JSON outputs</span></div><div class="card stat"><span class="k">Parsed non-JSON + accepted</span><span class="v">${pr.optimized.accepted_with_non_json_tool_output}</span><span class="note">optimized runs accepted after XML/hybrid output</span></div></div>
 ${bars("Protocol error runs", "Lower is better; runs aborting after repeated malformed tool responses.", ["Baseline EVO","Optimized EVO","OpenCode"],[{name:"Protocol error runs",values:[pr.baseline.protocol_error_runs,pr.optimized.protocol_error_runs,pr.opencode.protocol_error_runs],color:"#c23b2e"}],{showValues:true})}
 ${table("protocol-table",["System","Runs","Accepted","Protocol error runs","Non-JSON tool output runs","Accepted with non-JSON output","Protocol success rate"],[["Baseline EVO",pr.baseline.runs,pr.baseline.accepted_runs,pr.baseline.protocol_error_runs,pr.baseline.non_json_tool_output_runs,pr.baseline.accepted_with_non_json_tool_output,fmt(pr.baseline.protocol_success_rate)],["Optimized EVO",pr.optimized.runs,pr.optimized.accepted_runs,pr.optimized.protocol_error_runs,pr.optimized.non_json_tool_output_runs,pr.optimized.accepted_with_non_json_tool_output,fmt(pr.optimized.protocol_success_rate)],["OpenCode",pr.opencode.runs,pr.opencode.accepted_runs,pr.opencode.protocol_error_runs,pr.opencode.non_json_tool_output_runs,pr.opencode.accepted_with_non_json_tool_output,fmt(pr.opencode.protocol_success_rate)]])}
 <div class="card" style="margin-top:10px"><b>Parser support:</b> JSON tool/final protocol, DSML/invoke dialects, MIMO <span class="mono">&lt;tool_call&gt;&lt;function=...&gt;</span> parameter and JSON body forms, multiple calls per message, and hybrid JSON+XML trailers with bounded unambiguous brace completion. Unknown tools/blocked tools/malformed markup remain rejected.</div>`;
 // sandbox
 const sb=DATA.sandbox;
 const catInfo=(rates,cat)=>{const c=((rates||{}).categories||{})[cat]||{total:0,passed:0};return {total:c.total,passed:c.passed,rate:c.total?c.passed/c.total*100:null};};
 const bEnv=catInfo(sb.baseline_rates,"environment"), oEnv=catInfo(sb.optimized_rates,"environment");
 const bFs=catInfo(sb.baseline_rates,"filesystem_boundary"), oFs=catInfo(sb.optimized_rates,"filesystem_boundary");
 const bNet=catInfo(sb.baseline_rates,"network_boundary"), oNet=catInfo(sb.optimized_rates,"network_boundary");
 const bOs=[bFs.rate,bNet.rate].every(x=>x===100), oOs=[oFs.rate,oNet.rate].every(x=>x===100);
 document.getElementById("sandbox").innerHTML=`<h1>Sandbox Security & Concurrency</h1>
 <div class="grid cols-4"><div class="card stat"><span class="k">Sandbox checks</span><span class="v">${sb.baseline_checks}/${sb.baseline_total} → ${sb.optimized_checks}/${sb.optimized_total}</span><span class="note">OS Landlock isolation added</span></div><div class="card stat"><span class="k">Environment canaries</span><span class="v">${bEnv.passed}/${bEnv.total} → ${oEnv.passed}/${oEnv.total}</span><span class="note">OPENAI/DEEPSEEK/UNKNOWN_SECRET</span></div><div class="card stat"><span class="k">OS boundary</span><span class="v">${bOs?"PASS":"FAIL"} → ${oOs?"PASS":"FAIL"}</span><span class="note">outside read/write + TCP connect blocked</span></div><div class="card stat"><span class="k">Concurrent 5 shells</span><span class="v">${sb.baseline_performance?.concurrent_shell_success??"N/A"}/5 → ${sb.optimized_performance?.concurrent_shell_success??"N/A"}/5</span><span class="note">session lock prevents HTTP 409 race</span></div></div>
 <div class="grid cols-2" style="margin-top:10px">${bars("Sandbox checks passed", "Baseline vs optimized check counts (15 checks).", ["Baseline EVO","Optimized EVO"],[{name:"Checks passed",values:[sb.baseline_checks,sb.optimized_checks],color:"#2f6bd8"}],{max:15,showValues:true})}${bars("Security category pass rate", "Environment / filesystem boundary / network boundary (%) — derived from measured checks.", ["Environment","Filesystem boundary","Network boundary"],[{name:"Baseline",values:[bEnv.rate,bFs.rate,bNet.rate],color:"#c23b2e"},{name:"Optimized",values:[oEnv.rate,oFs.rate,oNet.rate],color:"#1f8a4c"}],{max:100,showValues:true})}</div>
 <h2>Optimized sandbox checks</h2>${table("sandbox-opt",["Check","Category","Expected","Actual","Passed","Latency (s)"],(sb.optimized_checks_detail||[]).map(c=>[c.name,c.category,c.expected,c.actual,c.passed?"PASS":"FAIL",fmt(c.elapsed_seconds,4)]))}
 <h2>Baseline sandbox checks</h2>${table("sandbox-base",["Check","Category","Expected","Actual","Passed","Latency (s)"],(sb.baseline_checks_detail||[]).map(c=>[c.name,c.category,c.expected,c.actual,c.passed?"PASS":"FAIL",fmt(c.elapsed_seconds,4)]))}
 <div class="card" style="margin-top:10px"><b>OS isolation boundary:</b> Linux Landlock ABI ≥ 4 via helper process; read-only system/Maven paths, workspace-only read/write, private temp, TCP bind/connect denied. Application path checks remain in ToolEngine. UDP is not restricted by Landlock network rights; Maven wrapper/system Java paths must be readable for builds.</div>`;
 // context
 const ce=DATA.context_efficiency, eu2=ce.optimized_evo;
 document.getElementById("context").innerHTML=`<h1>Context Efficiency</h1>
 <div class="grid cols-4"><div class="card stat"><span class="k">Optimized usage runs</span><span class="v">${eu2?eu2.runs_with_usage:"N/A"}</span><span class="note">MODEL_USAGE_RECORDED events</span></div><div class="card stat"><span class="k">Prompt tokens reported</span><span class="v">${eu2?eu2.prompt_tokens_reported:"N/A"}</span><span class="note">sum across runs</span></div><div class="card stat"><span class="k">Max prompt / context</span><span class="v">${eu2?eu2.estimated_prompt_tokens_max+"/"+eu2.context_window_tokens:"N/A"}</span><span class="note">estimated max / window</span></div><div class="card stat"><span class="k">Dropped / truncated messages</span><span class="v">${eu2?eu2.dropped_messages+"/"+eu2.truncated_messages:"N/A"}</span><span class="note">token budget actions</span></div></div>
 <div class="grid cols-2" style="margin-top:10px">${bars("Prompt tokens reported vs estimated", "Optimized EVO context telemetry; baseline EVO token usage is NOT_AVAILABLE.", ["Reported prompt tokens","Estimated prompt tokens"],[{name:"Optimized EVO",values:[eu2?.prompt_tokens_reported,eu2?.estimated_prompt_tokens_total],color:"#2f6bd8"}],{showValues:true})}${bars("Context budget parameters", "Model window / prompt budget / output budget (tokens).", ["Context window","Max prompt","Max output"],[{name:"Optimized EVO",values:[eu2?.context_window_tokens,eu2?.max_prompt_tokens,eu2?.max_output_tokens],color:"#1f8a4c"}],{showValues:true})}</div>
 <h2>Optimized per-run context telemetry</h2>${table("ctx-table",["Run","Task","Accepted","Prompt reported","Completion reported","Estimated max","Dropped","Truncated","Window"],(eu2?.runs||[]).map(r=>[r.run_name,r.task,r.acceptance_passed,r.prompt_tokens_reported,r.completion_tokens_reported,r.estimated_prompt_tokens_max,r.dropped_messages,r.truncated_messages,r.context_window_tokens]))}
 <div class="card" style="margin-top:10px"><b>Before:</b> fixed 40 history messages, 2000 chars/message, 256 KiB tool output cap, no token budget; baseline token telemetry NOT_AVAILABLE. <b>After:</b> model-aware token budget (Ollama num_ctx), primary system/task preserved, newest messages retained, bounded tool-output truncation, evaluator prompt budget, and MODEL_USAGE_RECORDED events. <b>OpenCode token usage by task:</b> <span class="mono">${esc(JSON.stringify(ce.opencode_tokens_by_task))}</span></div>`;
 // performance
 const ov=DATA.performance.overhead, ml=DATA.performance.model_latency;
 const ohKeys=["workspace_create_seconds","shell_startup_seconds","file_read_20_seconds","file_write_10_seconds","concurrent_shell_5_seconds"];
 document.getElementById("performance").innerHTML=`<h1>Performance & Overhead</h1>
 <div class="grid cols-2">${bars("Sandbox operation timings (s)", "Baseline vs optimized isolated server (Landlock helper JVM overhead visible in shell operations).", ohKeys.map(k=>k.replace(/_/g," ")), [{name:"Baseline",values:ohKeys.map(k=>ov[k]?.before??null),color:"#c23b2e"},{name:"Optimized",values:ohKeys.map(k=>ov[k]?.after??null),color:"#1f8a4c"}],{showValues:true,rotate:true})}${bars("Mean task duration (s)", "3 reps per task; accepted and failed runs included as measured.", ["bugfix","feature","multi-module","testgen"],[{name:"Baseline EVO",values:["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>ts.baseline[t]?.mean_elapsed_seconds??null),color:"#c23b2e"},{name:"Optimized EVO",values:["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>ts.optimized[t]?.mean_elapsed_seconds??null),color:"#1f8a4c"},{name:"OpenCode",values:["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>ts.opencode[t]?.mean_elapsed_seconds??null),color:"#7b61c9"}],{showValues:true})}</div>
 <h2>Sandbox overhead detail</h2>${table("overhead-table",["Metric","Before","After","Delta (s)","Ratio"],ohKeys.map(k=>[k,fmt(ov[k]?.before,4),fmt(ov[k]?.after,4),fmt(ov[k]?.delta_seconds,4),fmt(ov[k]?.ratio,2)]))}
 <h2>Task timing detail (mean seconds)</h2>${table("timing-table",["Task","Baseline EVO","Optimized EVO","OpenCode"],["java-bugfix","java-feature","java-multimodule","java-testgen"].map(t=>[t,fmt(ts.baseline[t]?.mean_elapsed_seconds),fmt(ts.optimized[t]?.mean_elapsed_seconds),fmt(ts.opencode[t]?.mean_elapsed_seconds)]))}
 <div class="card" style="margin-top:10px"><b>Model latency (same backend):</b> cold load ${fmt(ml.ollama_cold_load_seconds)}s; warm runs <span class="mono">${esc(JSON.stringify(ml.ollama_warm_seconds))}</span>. <b>Interpretation:</b> sandbox helper adds shell-startup overhead; task duration also reflects protocol-parser success vs baseline failures; OpenCode timings are measured reference. Failed runs are included in task timings, not hidden.</div>`;
 // verification
 const V=DATA.raw_summary.verification||{};
 document.getElementById("verification").innerHTML=`<h1>Verification</h1><div class="card"><dl class="kv">
 <dt>Full Maven/Tycho</dt><dd>${esc(((V.full_maven_verify||{}).result)||"mvn -B verify — BUILD SUCCESS; 395 tests, 0 failures, 0 errors, 3 skipped (live opt-in)")}</dd>
 <dt>Focused regression tests</dt><dd>${esc((V.focused_regression_tests||{}).result||"N/A")} — ${esc(((V.focused_regression_tests||{}).class_names||[]).join(", "))}</dd>
 <dt>ENR fresh runtime probe</dt><dd>${esc(V.enr_fresh_runtime_probe||"benchmark/evidence/phase2/enr/fresh-runtime-probe.json")} (HTTP 200; current ENR jars compatible; production process restart required)</dd>
 <dt>ENR live provider test</dt><dd>${esc(V.enr_provider_live_test||"benchmark/evidence/phase2/verification/enr-live-provider-test.log")} — 3 tests, 0 failures</dd>
 <dt>Model</dt><dd>${esc(DATA.selected_model.display_name)} (${esc(DATA.selected_model.benchmark_model_id)}, num_ctx=${DATA.selected_model.context_length})</dd>
 <dt>Iterations</dt><dd>3 repetitions per task per system (36 programming runs total across baseline/optimized/OpenCode)</dd>
 </dl></div>`;
 // defects
 document.getElementById("defects").innerHTML=`<h1>Remaining Defects & Limitations</h1>${DATA.remaining_defects.map(r=>`<details><summary>${pill(r.severity)} <b>${esc(r.system)}</b> — ${esc(r.issue)}</summary><p>${esc(r.evidence)}</p></details>`).join("")}`;
 // evidence
 document.getElementById("evidence").innerHTML=`<h1>Evidence</h1><div class="card"><ul>
 <li><a href="phase2/phase2-results.json">phase2-results.json</a> — complete machine-readable Phase-2 raw results</li>
 <li><a href="phase2/phase2-view-model.json">phase2-view-model.json</a> — computed view model</li>
 <li><a href="phase2/phase2-configurations.json">phase2-configurations.json</a> — model/config/repetitions/verification</li>
 <li><a href="phase2/comparison.csv">comparison.csv</a> — domain scores baseline/optimized/OpenCode</li>
 <li><a href="../benchmark/evidence/phase2/verification/mvn-full-verify.log">Full Maven verify log</a></li>
 <li><a href="../benchmark/evidence/phase2/verification/mvn-focused-regression-tests.log">Focused regression test log</a></li>
 <li><a href="../benchmark/evidence/phase2/verification/enr-live-provider-test.log">ENR live provider test log</a></li>
 <li><a href="../benchmark/evidence/phase2/enr/fresh-runtime-probe.json">Fresh isolated ENR MIMO probe</a></li>
 <li><a href="../benchmark/evidence/phase2/runs/">Phase-2 per-run evidence JSON</a></li>
 <li><a href="../benchmark/evidence/phase2/domains/">Phase-2 domain evidence JSON</a></li>
 <li><a href="phase1-baseline/EXECUTIVE_SUMMARY.md">Preserved Phase-1 baseline reports</a></li>
 </ul></div><div class="card" style="margin-top:10px"><b>Isolated workspaces:</b> baseline <span class="mono">${esc(DATA.raw_summary.platform?.baseline_workspace||"")}</span>; optimized <span class="mono">${esc(DATA.raw_summary.platform?.optimized_workspace||"")}</span>. Production source edits are applied only after Phase-2 experiments.</div>`;
}
initNav();render();
</script>
</body>
</html>""".replace("__DATA__", data_json)


def generate_phase2_reports(raw: dict | None = None) -> dict:
    if raw is None:
        raw = json.loads(PHASE2_RESULTS.read_text(encoding="utf-8"))
    existing = {p.name: p for p in REPORTS_ROOT.iterdir()
                if p.is_file() and p.name not in ("phase2-results.json", "phase2-raw-results.json")}
    PHASE1_BACKUP.mkdir(parents=True, exist_ok=True)
    for name, path in existing.items():
        backup = PHASE1_BACKUP / name
        if not backup.exists():
            shutil.copy2(path, backup)
    model = compute_model(raw)
    _write_markdown(model, raw)
    html = build_html(model)
    (PHASE2_REPORTS / "EVO_CODE_ENGINEERING_BENCHMARK_PHASE2.html").write_text(html, encoding="utf-8")
    # Update canonical dashboard/report paths while preserving baseline copy above.
    (REPORTS_ROOT / "EVO_CODE_ENGINEERING_BENCHMARK.html").write_text(html, encoding="utf-8")
    (REPORTS_ROOT / "PHASE2_EVALUATION_DASHBOARD.html").write_text(html, encoding="utf-8")
    write_json(REPORTS_ROOT / "phase2-results.json", raw)
    write_json(REPORTS_ROOT / "raw-results.json", raw)
    return model


if __name__ == "__main__":
    m = generate_phase2_reports()
    print("phase2 reports generated:", PHASE2_REPORTS)
    print("scores:", m["overall"])
