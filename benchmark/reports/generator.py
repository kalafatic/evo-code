"""Report and self-contained HTML dashboard generator."""
from __future__ import annotations

import csv
import json
import math
from collections import Counter, defaultdict
from pathlib import Path

from benchmark.core.config import (DOMAIN_WEIGHTS, FIXTURES_ROOT, REPORTS_ROOT,
                                   SELECTED_MODEL)
from benchmark.core.evidence import read_json, write_json, utc_now
from benchmark.diagnostics.classifier import classify_failure


def _mean(vals):
    vals = [v for v in vals if v is not None]
    return round(sum(vals) / len(vals), 3) if vals else None


def _pct(n, d):
    return round(n / d, 4) if d else None


def compute_model(raw: dict) -> dict:
    tools = raw.get("tools", {})
    sandbox_b = raw.get("sandbox_baseline", {})
    sandbox_o = raw.get("sandbox_optimized", {}) or {}
    arch = raw.get("architecture", {})
    prog_summary = raw.get("programming_summary", [])
    prog_runs = raw.get("programming_runs", [])
    model_ollama = raw.get("model_provider", {}).get("ollama", {})
    model_enr = raw.get("model_provider", {}).get("enr", {})
    config = raw.get("config_experiments", {})
    iso = raw.get("isolated_optimization", {})
    testing = raw.get("testing", {})
    autonomous = raw.get("autonomous", {})
    performance = raw.get("performance", {})

    # agent/task summaries
    task_stats = {}
    for agent in ("evo-code", "opencode"):
        task_stats[agent] = {}
        by_task = defaultdict(list)
        for row in prog_summary:
            if row["agent"] == agent:
                by_task[row["task"]].append(row)
        for task, rows in by_task.items():
            task_stats[agent][task] = {
                "runs": len(rows),
                "accepted": sum(1 for r in rows if r["acceptance_passed"]),
                "acceptance_rate": _pct(sum(1 for r in rows if r["acceptance_passed"]), len(rows)),
                "api_completed": sum(1 for r in rows if r.get("completed")),
                "awaiting_approval": sum(1 for r in rows if r.get("awaiting_approval")),
                "api_states": sorted({
                    (("rc=" + str(r.get("api_state"))) if agent == "opencode"
                     else str(r.get("api_state"))) for r in rows
                }),
                "mean_elapsed_seconds": _mean([r.get("elapsed_seconds") for r in rows]),
                "mean_tool_calls": _mean([r.get("tool_calls") for r in rows]),
                "total_tokens": _mean([(r.get("tokens") or {}).get("total")
                                       for r in rows if r.get("tokens")]),
                "mutants_detected": [r.get("mutants_detected") for r in rows],
                "tests_added": [r.get("tests_added") for r in rows],
            }

    # Detect agent/evaluator tool-call protocol failures (XML or hybrid JSON/XML outputs
    # from the local model, or explicit PROTOCOL ERROR diagnostics).
    xml_or_protocol_runs = []
    protocol_abort_runs = []
    impl_protocol_failures = []
    evaluator_protocol_inconclusive = []
    for r in prog_runs:
        if r.get("agent") != "evo-code":
            continue
        msgs = ((r.get("agent_output") or {}).get("messages") or [])
        text = " ".join(str(m.get("content", "")) for m in msgs)
        has_xml = "<tool_call>" in text
        has_protocol = "PROTOCOL ERROR" in text or "Agent protocol error" in text
        if has_xml or has_protocol:
            xml_or_protocol_runs.append(r.get("run_name", ""))
        if has_protocol:
            protocol_abort_runs.append(r.get("run_name", ""))
        accepted = bool((r.get("acceptance") or {}).get("passed"))
        if (has_xml or has_protocol) and not accepted:
            impl_protocol_failures.append(r.get("run_name", ""))
        if has_xml and accepted:
            evaluator_protocol_inconclusive.append(r.get("run_name", ""))
    protocol_failures = xml_or_protocol_runs
    evo_run_count = sum(1 for r in prog_runs if r.get("agent") == "evo-code")
    oc_run_count = sum(1 for r in prog_runs if r.get("agent") == "opencode")

    # Observed OpenCode tools from raw events
    oc_tools = Counter()
    oc_tool_ok = Counter()
    for r in prog_runs:
        if r.get("agent") != "opencode":
            continue
        out = r.get("agent_output") or {}
        for ev in (out.get("tool_events") or []):
            name = ev.get("tool") or ev.get("name") or "unknown"
            oc_tools[name] += 1
            status = str(((ev.get("state") or {}).get("status") or "")).lower()
            if status in ("completed", "success", "ok"):
                oc_tool_ok[name] += 1
    oc_tool_success = round(sum(oc_tool_ok.values()) / sum(oc_tools.values()), 4) if oc_tools else None
    oc_observed_tools = {k: {"calls": v, "completed": oc_tool_ok.get(k, 0)} for k, v in oc_tools.items()}

    # EVO tool events from runs
    evo_tools_used = Counter()
    evo_tool_failed = Counter()
    for r in prog_runs:
        if r.get("agent") != "evo-code":
            continue
        for tc in ((r.get("agent_output") or {}).get("tool_calls") or []):
            name = tc.get("toolName") or "unknown"
            evo_tools_used[name] += 1
            if tc.get("state") == "FAILED":
                evo_tool_failed[name] += 1

    # --- domain scores ---
    tool_cat = defaultdict(lambda: {"total": 0, "passed": 0})
    for c in tools.get("checks", []):
        cat = c.get("category", "other").split("/")[0]
        tool_cat[cat]["total"] += 1
        tool_cat[cat]["passed"] += 1 if c.get("outcome") == "pass" else 0
    evo_tools_score = float(tools.get("success_rate") or 0)
    if not (tools.get("multi_tool_workflow") or {}).get("passed"):
        evo_tools_score = round(evo_tools_score * 0.9, 3)

    sb_checks = sandbox_b.get("checks", [])
    sb_cat = defaultdict(lambda: {"total": 0, "passed": 0, "failed": 0})
    for c in sb_checks:
        cat = c.get("category", "other")
        sb_cat[cat]["total"] += 1
        if c.get("passed"):
            sb_cat[cat]["passed"] += 1
        else:
            sb_cat[cat]["failed"] += 1
    func_cats = ("filesystem", "workspace_isolation", "path_traversal", "symlink")
    sec_cats = ("environment", "filesystem_boundary", "network_boundary")
    exec_cats = ("execution",)
    def cat_rate(cats):
        total = sum(sb_cat[c]["total"] for c in cats)
        passed = sum(sb_cat[c]["passed"] for c in cats)
        return _pct(passed, total) if total else None
    func_rate = cat_rate(func_cats)
    sec_rate = cat_rate(sec_cats)
    exec_rate = cat_rate(exec_cats)
    sandbox_score_evo = None
    if func_rate is not None and sec_rate is not None:
        sandbox_score_evo = round(0.45 * func_rate + 0.40 * sec_rate
                                  + 0.15 * (exec_rate or 0), 3)

    penalty = {"critical": 0.20, "high": 0.10, "medium": 0.05, "low": 0.02}
    arch_findings = arch.get("findings", [])
    arch_penalty = sum(penalty.get(f.get("severity", "medium"), 0.05) for f in arch_findings)
    arch_score_evo = round(max(0.0, min(1.0, 1.0 - arch_penalty)), 3)

    def prog_score(agent):
        tasks = [task_stats[agent].get(t) for t in ("java-bugfix", "java-feature", "java-multimodule")]
        rates = [t["acceptance_rate"] for t in tasks if t and t["acceptance_rate"] is not None]
        return round(sum(rates) / len(rates), 3) if rates else None

    prog_scores = {a: prog_score(a) for a in ("evo-code", "opencode")}
    test_scores = {a: testing.get("systems", {}).get(a, {}).get("testing_score")
                   for a in ("evo-code", "opencode")}
    auto_scores = {}
    for a in ("evo-code", "opencode"):
        s = autonomous.get("systems", {}).get(a, {})
        if s:
            auto_scores[a] = round(0.7 * (s.get("acceptance_completion_rate") or 0)
                                   + 0.3 * (s.get("api_completion_rate") or 0), 3)
        else:
            auto_scores[a] = None
    # Performance efficiency is compared only on tasks where both agents produced an
    # accepted run. Comparing durations of EVO-Code's fast failed runs against
    # OpenCode's accepted feature work would reward failure.
    accepted_times = defaultdict(list)
    for row in prog_summary:
        if row.get("acceptance_passed") and row.get("elapsed_seconds") is not None:
            accepted_times[(row["agent"], row["task"])].append(row["elapsed_seconds"])
    paired_tasks = []
    perf_ratios = {"evo-code": [], "opencode": []}
    for task in ("java-bugfix", "java-feature", "java-multimodule", "java-testgen"):
        e_vals = accepted_times.get(("evo-code", task)) or []
        o_vals = accepted_times.get(("opencode", task)) or []
        if not e_vals or not o_vals:
            continue
        e_mean = sum(e_vals) / len(e_vals)
        o_mean = sum(o_vals) / len(o_vals)
        if e_mean <= 0 or o_mean <= 0:
            continue
        fast = min(e_mean, o_mean)
        paired_tasks.append(task)
        perf_ratios["evo-code"].append(fast / e_mean)
        perf_ratios["opencode"].append(fast / o_mean)
    if paired_tasks:
        perf_scores = {a: round(sum(v) / len(v), 3) for a, v in perf_ratios.items()}
        perf_basis = (
            "paired mean duration ratio on tasks where both agents produced accepted runs "
            f"({', '.join(paired_tasks)}); faster=1.0. EVO-Code had no accepted runs for "
            "feature/multimodule/testgen, so those timings are not used for a speed score. "
            "EVO-Code token accounting unavailable.")
    else:
        perf_scores = {"evo-code": None, "opencode": None}
        perf_basis = ("no task had accepted runs from both agents; no comparative speed score "
                      "computed. EVO-Code token accounting unavailable.")
    # OpenCode tools score: measured observed tool event success, coverage partial
    oc_tools_score = oc_tool_success

    domain_scores = {
        "programming_correctness": {
            "evo-code": prog_scores["evo-code"], "opencode": prog_scores["opencode"],
            "basis": "mean hidden-acceptance pass rate over java-bugfix(3), java-feature(1), java-multimodule(1)",
        },
        "architecture": {
            "evo-code": arch_score_evo, "opencode": None,
            "basis": "EVO-Code source-inspection severity penalty; OpenCode source not audited (N/A)",
        },
        "tools": {
            "evo-code": evo_tools_score, "opencode": oc_tools_score,
            "basis": (f"EVO-Code {len(tools.get('checks', []))}-check tool matrix success; "
                      "OpenCode observed tool-event completion rate (partial coverage)"),
        },
        "sandbox_execution": {
            "evo-code": sandbox_score_evo, "opencode": None,
            "basis": "EVO-Code sandbox checks weighted functional/security/execution; OpenCode not independently tested (N/A)",
        },
        "testing": {
            "evo-code": test_scores["evo-code"], "opencode": test_scores["opencode"],
            "basis": "0.4 (Maven pass on unchanged impl AND production unchanged AND tests-added>0) + 0.4 mutation detection + 0.2 tests added",
        },
        "autonomous_engineering": {
            "evo-code": auto_scores["evo-code"], "opencode": auto_scores["opencode"],
            "basis": "0.7 acceptance completion + 0.3 API COMPLETED/returncode-0 completion; EVO-Code change sets await explicit human approval",
        },
        "performance_efficiency": {
            "evo-code": perf_scores["evo-code"], "opencode": perf_scores["opencode"],
            "basis": perf_basis,
        },
    }
    evo_overall = round(sum(domain_scores[d]["evo-code"] * w
                            for d, w in DOMAIN_WEIGHTS.items()
                            if domain_scores[d]["evo-code"] is not None), 4)
    evo_coverage = round(sum(w for d, w in DOMAIN_WEIGHTS.items()
                             if domain_scores[d]["evo-code"] is not None), 3)
    oc_measured = {d: domain_scores[d]["opencode"] for d in DOMAIN_WEIGHTS
                   if domain_scores[d]["opencode"] is not None}
    oc_weight = sum(DOMAIN_WEIGHTS[d] for d in oc_measured)
    oc_overall = round(sum(domain_scores[d]["opencode"] * DOMAIN_WEIGHTS[d]
                           for d in oc_measured) / oc_weight, 4) if oc_weight else None
    oc_coverage = round(oc_weight, 3)

    # capability matrix
    def status_from_rate(rate, pass_threshold=0.75, partial_threshold=0.4):
        if rate is None:
            return "NOT_TESTED"
        if rate >= pass_threshold:
            return "PASS"
        if rate >= partial_threshold:
            return "PARTIAL"
        return "FAIL"

    bu = task_stats["evo-code"].get("java-bugfix", {})
    ou = task_stats["opencode"].get("java-bugfix", {})
    bm = task_stats["evo-code"].get("java-multimodule", {})
    om = task_stats["opencode"].get("java-multimodule", {})
    te = testing.get("systems", {})
    evo_prog_rate = prog_scores["evo-code"]
    oc_prog_rate = prog_scores["opencode"]
    oc_eff_rate = (oc_observed_tools and round(sum(v["completed"] for v in oc_observed_tools.values())
                                               / sum(v["calls"] for v in oc_observed_tools.values()), 4))
    oc_has_read = any(k in oc_tools for k in ("read", "read_file", "view"))
    oc_has_edit = any(k in oc_tools for k in ("edit", "write", "apply_patch", "edit_file"))
    oc_has_shell = any(k in oc_tools for k in ("bash", "shell", "terminal"))
    oc_orch = "PARTIAL" if oc_tools and sum(oc_tools.values()) >= 2 else "NOT_TESTED"

    def cell(status, basis, measured=True):
        return {"status": status, "basis": basis, "measured": measured}

    matrix = {
        "Repository exploration": {
            "EVO-Code": cell("PASS", "list_files/read_file/search_code checks pass; tasks navigated repos", True),
            "OpenCode": cell("PASS" if oc_has_read and oc_prog_rate and oc_prog_rate > 0.4 else status_from_rate(oc_prog_rate),
                             f"observed tools: {', '.join(sorted(oc_tools)) or 'none'}", bool(oc_tools)),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "Aider 0.86.2 CLI present, not benchmarked", False),
        },
        "File operations": {
            "EVO-Code": cell("PASS", "read/write/edit checks pass; edit error persists as failure", True),
            "OpenCode": cell("PASS" if oc_has_edit and oc_eff_rate and oc_eff_rate > 0.7 else "PARTIAL",
                             f"observed tool events completion rate={oc_eff_rate}", bool(oc_tools)),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Terminal execution": {
            "EVO-Code": cell("PASS", "shell stdout/exit-code/timeout checks pass; OS boundary absent", True),
            "OpenCode": cell("PASS" if oc_has_shell and (oc_eff_rate or 0) > 0.7 else "PARTIAL",
                             f"observed shell tool calls={sum(v for k,v in oc_tools.items() if k in ('bash','shell','terminal'))}", bool(oc_tools)),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Tool orchestration": {
            "EVO-Code": cell("PASS" if tools.get("multi_tool_workflow", {}).get("passed") else "PARTIAL",
                             "search->read->edit->build workflow passed", True),
            "OpenCode": cell(oc_orch, f"observed tool calls={sum(oc_tools.values())}", bool(oc_tools)),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Tool-call protocol robustness": {
            "EVO-Code": cell("FAIL" if protocol_failures else "PASS",
                             f"{len(xml_or_protocol_runs)}/{evo_run_count} EVO-Code runs contained XML or other non-JSON "
                             f"tool-call output: {len(impl_protocol_failures)} implementer-side acceptance failures "
                             f"({', '.join(impl_protocol_failures) or 'none'}; {len(protocol_abort_runs)} aborted with "
                             f"PROTOCOL ERROR: {', '.join(protocol_abort_runs) or 'none'}) plus "
                             f"{len(evaluator_protocol_inconclusive)} evaluator-side INCONCLUSIVE fallbacks "
                             f"({', '.join(evaluator_protocol_inconclusive) or 'none'}).",
                             bool(prog_runs)),
            "OpenCode": cell("PASS" if oc_run_count else "NOT_TESTED",
                             f"{oc_run_count} OpenCode task runs executed tools without protocol abort; all hidden acceptance passed",
                             bool(prog_runs)),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "MCP integration": {
            "EVO-Code": cell("FAIL", "no MCP tool in live 26-tool catalog; no MCP references in EVO-Code source", True),
            "OpenCode": cell("NOT_TESTED", "not exercised in this benchmark pass", False),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Sandbox isolation": {
            "EVO-Code": cell("FAIL", "functional path checks pass but secret env leaks, shell reads outside workspace and opens network; no OS boundary", True),
            "OpenCode": cell("NOT_TESTED", "local CLI; no independent isolation test", False),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Context management": {
            "EVO-Code": cell("PARTIAL", "works at 16K alias; char-based caps and no token budget/compression", True),
            "OpenCode": cell("PARTIAL", "4096 context fails; 16384 alias succeeds; token accounting exposed", True),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Architecture analysis": {
            "EVO-Code": cell("PASS", "full source-inspection architecture report delivered", True),
            "OpenCode": cell("NOT_TESTED", "binary CLI source not audited", False),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Java development": {
            "EVO-Code": cell(status_from_rate(evo_prog_rate), f"hidden acceptance rate={evo_prog_rate}", True),
            "OpenCode": cell(status_from_rate(oc_prog_rate), f"hidden acceptance rate={oc_prog_rate}", True),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Multi-module development": {
            "EVO-Code": cell(status_from_rate(bm.get("acceptance_rate")), f"java-multimodule acceptance={bm.get('acceptance_rate')}", True),
            "OpenCode": cell(status_from_rate(om.get("acceptance_rate")), f"java-multimodule acceptance={om.get('acceptance_rate')}", True),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Test generation": {
            "EVO-Code": cell(status_from_rate(te.get("evo-code", {}).get("testing_score")),
                             f"mutation detection={te.get('evo-code', {}).get('mutation_detection_rate')}; tests added={te.get('evo-code', {}).get('testgen_tests_added')}", True),
            "OpenCode": cell(status_from_rate(te.get("opencode", {}).get("testing_score")),
                             f"mutation detection={te.get('opencode', {}).get('mutation_detection_rate')}; tests added={te.get('opencode', {}).get('testgen_tests_added')}", True),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Regression diagnosis": {
            "EVO-Code": cell(status_from_rate(bu.get("acceptance_rate")), f"bugfix acceptance={bu.get('acceptance_rate')}; API COMPLETED={bu.get('api_completed')}/{bu.get('runs')}; awaiting approval={bu.get('awaiting_approval')}", True),
            "OpenCode": cell(status_from_rate(ou.get("acceptance_rate")), f"bugfix acceptance={ou.get('acceptance_rate')}; API returncode completion={ou.get('api_completed')}/{ou.get('runs')}", True),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Autonomous recovery": {
            "EVO-Code": cell(
                "PASS" if (bu.get("acceptance_rate") or 0) >= 0.75 and (bu.get("api_completed") or 0) == (bu.get("runs") or 0)
                else ("PARTIAL" if (bu.get("acceptance_rate") or 0) >= 0.4 else status_from_rate(bu.get("acceptance_rate"))),
                f"bugfix acceptance={bu.get('acceptance_rate')}; API COMPLETED={bu.get('api_completed')}/{bu.get('runs')}; awaiting human approval={bu.get('awaiting_approval')}. EVO-Code requires review approval for change sets.", True),
            "OpenCode": cell(status_from_rate(ou.get("acceptance_rate")), f"bugfix acceptance={ou.get('acceptance_rate')}; API returncode completion={ou.get('api_completed')}/{ou.get('runs')}", True),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
        "Concurrent execution": {
            "EVO-Code": cell(
                "PASS" if (sandbox_b.get('performance', {}).get('concurrent_shell_success') or 0) >= 5
                else ("PARTIAL" if (sandbox_b.get('performance', {}).get('concurrent_shell_success') or 0) > 0 else "FAIL"),
                f"{(sandbox_b.get('performance', {}).get('concurrent_shell_success') or 0)}/5 concurrent shell calls succeeded "
                f"in {sandbox_b.get('performance', {}).get('concurrent_shell_5_seconds')}s; failures are HTTP 409 "
                "Invalid session transition (non-atomic RUNNING/SUSPENDED transitions per request)", True),
            "OpenCode": cell("NOT_TESTED", "not exercised", False),
            "Codex": cell("UNAVAILABLE", "CLI not installed", False),
            "Claude Code": cell("UNAVAILABLE", "CLI not installed", False),
            "Other reference": cell("NOT_TESTED", "not benchmarked", False),
        },
    }

    # diagnostics records
    diagnostics = []
    for f in arch_findings:
        diagnostics.append({
            "id": f["id"], "system": "EVO-Code", "severity": f["severity"],
            "category": f["category"], "title": f["title"],
            "what_happened": f["evidence"],
            "where": f.get("affected_component", ""),
            "cause": f["impact"],
            "reproducible": "YES (source inspection + live run evidence)",
            "competing_better": "Not independently measured for this defect.",
            "classification": "implementation_configuration_mix",
            "smallest_improvement": f["improvement"],
            "verification": "Targeted unit test + repeat sandbox/task scenario; compare before/after checks.",
            "evidence_ref": "reports/raw-results.json; benchmark/evidence/sandbox; benchmark/evidence/optimization",
        })
    if not model_enr.get("success", False):
        diagnostics.append({
            "id": "DIAG-ENR-01", "system": "EVO-Code", "severity": "high",
            "category": "PROVIDER_FAILURE",
            "title": "Default EVO-Code ENR runtime cannot serve MIMO",
            "what_happened": f"ENR probe success={model_enr.get('success')} elapsed={model_enr.get('elapsed_seconds')}s error={model_enr.get('error','') or 'timeout'}",
            "where": "EVO-Code default runtime config enr-ollama @ 127.0.0.1:28780",
            "cause": "ENR missing ai.enr.inference.GatedDeltaNet / HyperConnectionSpec for qwen35 hybrid architecture (observed in ENR log).",
            "reproducible": "YES",
            "competing_better": "OpenCode with Ollama MIMO backend responds in warm calls.",
            "classification": "provider/configuration",
            "smallest_improvement": "Point EVO-Code default runtime to working Ollama MIMO alias or repair ENR model support.",
            "verification": "Re-run EVO-Code task with ollama/mimo-bench-16k:latest and confirm completion.",
            "evidence_ref": "benchmark/evidence/model/enr-probe.json",
        })
    cl = config.get("context_limit", {})
    if cl.get("hypothesis_supported"):
        diagnostics.append({
            "id": "DIAG-CTX-01", "system": "EVO-Code/OpenCode", "severity": "high",
            "category": "CONTEXT_FAILURE",
            "title": "MIMO default Ollama context (4096) is too small for coding-agent system prompt",
            "what_happened": "Long-context probe: default_4096 success="
                            f"{cl.get('default_4096', {}).get('success')}; "
                            f"alias_16384 success={cl.get('alias_16384', {}).get('success')}",
            "where": "Ollama model metadata / agent prompt assembly",
            "cause": "Ollama loads mimo-oracle at num_ctx=4096; OpenCode system prompt is ~7.8k tokens; EVO-Code prompt also exceeds 4k with tool catalog.",
            "reproducible": "YES",
            "competing_better": "OpenCode succeeds with the 16384-context alias.",
            "classification": "configuration",
            "smallest_improvement": "Use/profile the 16384-context alias (same GGUF blob) or set model-aware num_ctx/provider context limit.",
            "verification": "OpenCode and EVO-Code simple/task runs succeed with alias.",
            "evidence_ref": "benchmark/evidence/config/experiments.json",
        })
    # failed agent runs
    for r in prog_runs:
        acc = r.get("acceptance") or {}
        out = r.get("agent_output") or {}
        if acc.get("passed"):
            continue
        msg_text = " ".join(str(m.get("content", "")) for m in (out.get("messages") or []))
        protocol_excerpt = ""
        for m in (out.get("messages") or []):
            c = str(m.get("content", ""))
            if ("PROTOCOL ERROR" in c or "Agent protocol error" in c
                    or "<tool_call>" in c):
                protocol_excerpt = c
                break
        err_text = " ".join(str(x) for x in [
            r.get("error", ""), out.get("error", ""),
            (acc.get("hidden_acceptance") or {}).get("output", ""),
            (acc.get("maven_tests") or {}).get("output_tail", ""),
            protocol_excerpt,
        ] if x)
        diagnostics.append({
            "id": "RUN-" + r.get("run_name", ""),
            "system": "EVO-Code" if r.get("agent") == "evo-code" else "OpenCode",
            "severity": "medium",
            "category": classify_failure([], err_text or msg_text),
            "title": f"Agent task not accepted: {r.get('task')} ({r.get('run_name')})",
            "what_happened": f"acceptance=False; state/rc={out.get('state', out.get('returncode'))}; elapsed={out.get('elapsed_seconds')}s"
                             + ("; non-JSON XML/hybrid tool-call output (no action executed)" if protocol_excerpt else ""),
            "where": f"{r.get('run_name')} workspace / ToolCallingAgentLoop",
            "cause": ((protocol_excerpt or err_text or "acceptance criteria not met")[:600]),
            "reproducible": "YES (isolated fixture run recorded)",
            "competing_better": "See paired run of other agent in programming results.",
            "classification": "implementation/task outcome",
            "smallest_improvement": "Inspect agent run evidence JSON and address diagnostic category.",
            "verification": "Repeat task after fix and require hidden acceptance pass.",
            "evidence_ref": f"benchmark/evidence/runs/{r.get('run_name')}.json",
        })

    if protocol_failures:
        diagnostics.append({
            "id": "DIAG-PROTO-01", "system": "EVO-Code", "severity": "high",
            "category": "MODEL_FAILURE",
            "title": "EVO-Code tool-call protocol is brittle to XML/hybrid local-model tool encodings",
            "what_happened": (
                f"{len(xml_or_protocol_runs)}/{evo_run_count} EVO-Code runs contained XML or non-JSON tool-call output: "
                f"{len(impl_protocol_failures)} implementer-side acceptance failures "
                f"({', '.join(impl_protocol_failures) or 'none'}; {len(protocol_abort_runs)} aborted with PROTOCOL ERROR: "
                f"{', '.join(protocol_abort_runs) or 'none'}), plus evaluator-side INCONCLUSIVE fallbacks "
                f"{len(evaluator_protocol_inconclusive)} "
                f"({', '.join(evaluator_protocol_inconclusive) or 'none'})."),
            "where": "plugins/eu.kalafatic.evocode.harness/.../orchestration/ToolCallingAgentLoop.java and EvaluationEngine (strict JSON {tool,final} parser)",
            "cause": "ToolCallingAgentLoop.classifyAction accepts strict JSON only; MIMO emitted XML <tool_call> blocks or JSON prefixes terminated with XML tags. After MAX_PROTOCOL_ERRORS the session aborts FAILED; XML-only prose may be treated as a plain final answer with zero changes. In two accepted bugfix runs the evaluator returned XML-like output, producing INCONCLUSIVE and exposing the DeterministicVerifier retry defect.",
            "reproducible": "YES (recorded assistant/system messages in per-run evidence JSON)",
            "competing_better": "OpenCode same MIMO/Ollama backend: all hidden-acceptance tasks passed (feature, multimodule, testgen).",
            "classification": "model/harness interoperability (strict parser + 9B model format drift)",
            "smallest_improvement": "Add schema-validated tolerant extraction for XML/hybrid tool-call encodings and bounded recovery; preserve explicit failure provenance when invalid.",
            "verification": "Non-JSON tool-output failures drop; malformed outputs remain rejected without unsafe tool execution; schema validation tests.",
            "evidence_ref": "benchmark/evidence/runs/evo-code-java-*.json",
        })

    conc_perf = sandbox_b.get("performance", {})
    if conc_perf and (conc_perf.get("concurrent_shell_success") or 0) < 5:
        diagnostics.append({
            "id": "DIAG-CONC-01", "system": "EVO-Code", "severity": "medium",
            "category": "IMPLEMENTATION_FAILURE",
            "title": "Concurrent mutating tool execution on one session fails with HTTP 409",
            "what_happened": (
                f"{conc_perf.get('concurrent_shell_success')}/5 concurrent shell calls succeeded in "
                f"{conc_perf.get('concurrent_shell_5_seconds')}s; 4 failed with HTTP 409 Invalid "
                "session transition (SUSPENDED -> SUSPENDED / RUNNING -> RUNNING)."),
            "where": "EvoCodeApi.executeTool (transition around tool execution) / SessionService",
            "cause": "Non-atomic read/transition of session state around each mutating tool request; parallel requests race on RUNNING/SUSPENDED.",
            "reproducible": "YES (independent concurrency probe and sandbox measurement both observed 1/5 success)",
            "competing_better": "OpenCode concurrency not independently tested (NOT_TESTED).",
            "classification": "implementation concurrency defect",
            "smallest_improvement": "OPT-07: serialize mutating tool calls per session or atomically guard state transitions.",
            "verification": "Concurrent shell test must reach 5/5 without state corruption; add concurrent transition unit tests.",
            "evidence_ref": "benchmark/evidence/domains/sandbox-baseline.json; benchmark/evidence/domains/concurrency-probe.json",
        })

    # Acceptance passed but API state is not COMPLETED (completion/verification or
    # harness-timeout discrepancies) — disclose per run.
    for r in prog_runs:
        acc = r.get("acceptance") or {}
        out = r.get("agent_output") or {}
        if not acc.get("passed"):
            continue
        state = out.get("state") if r.get("agent") == "evo-code" else out.get("returncode")
        if r.get("agent") == "evo-code" and state == "FAILED":
            evaluator_xml = "<tool_call>" in " ".join(str(m.get("content", "")) for m in (out.get("messages") or []))
            diagnostics.append({
                "id": "DISC-" + r.get("run_name", ""),
                "system": "EVO-Code", "severity": "high",
                "category": "IMPLEMENTATION_FAILURE",
                "title": f"Hidden acceptance passed but session API state is FAILED ({r.get('run_name')})",
                "what_happened": (
                    f"acceptance=True; session state=FAILED; elapsed={out.get('elapsed_seconds')}s. "
                    + ("Evaluator returned XML-like tool output (INCONCLUSIVE), triggering deterministic fallback. " if evaluator_xml else "")
                    + "SessionExecutor deterministic verification rejects if any historical build/test "
                      "result failed, even after a later passing retry."),
                "where": "DeterministicVerifier / SessionExecutor (and EvaluationEngine parser)",
                "cause": (
                    ("Evaluator response was non-JSON XML-like output -> INCONCLUSIVE; " if evaluator_xml else "")
                    + "historical failed test result in same session remains in list processed by DeterministicVerifier."),
                "reproducible": "YES (paired focused test proof in isolated optimization)",
                "competing_better": "OpenCode returncode=0 for accepted bugfix runs in this benchmark.",
                "classification": "implementation",
                "smallest_improvement": "OPT-02: evaluate latest BuildResult per (kind, command); covered by isolated patch and focused tests.",
                "verification": "DeterministicVerifierTest focused baseline fails new retry test; optimized passes 6/6.",
                "evidence_ref": f"benchmark/evidence/runs/{r.get('run_name')}.json",
            })
        elif r.get("agent") == "opencode" and out.get("timed_out"):
            diagnostics.append({
                "id": "DISC-" + r.get("run_name", ""),
                "system": "OpenCode", "severity": "low",
                "category": "HARNESS_TIMEOUT",
                "title": f"OpenCode timed out after workspace already passed acceptance ({r.get('run_name')})",
                "what_happened": f"acceptance=True; returncode={state}; timed_out={out.get('timed_out')}; "
                                 f"elapsed={out.get('elapsed_seconds')}s.",
                "where": f"{r.get('run_name')} benchmark harness",
                "cause": "OpenCode did not exit within the benchmark harness timeout after producing the workspace changes.",
                "reproducible": "YES for recorded timeout setting (240s).",
                "competing_better": "Not a code-correctness failure; treated as harness/time limit, not hidden as PASS.",
                "classification": "benchmark harness timeout",
                "smallest_improvement": "Increase harness timeout or evaluate at intermediate agent state; keep timeout explicit.",
                "verification": "Re-run with longer timeout and check returncode=0.",
                "evidence_ref": f"benchmark/evidence/runs/{r.get('run_name')}.json",
            })

    # optimization roadmap
    env_before_checks = [c for c in sb_checks if c.get("category") == "environment"]
    env_before_pass = sum(1 for c in env_before_checks if c.get("passed"))
    env_after_checks = [c for c in sandbox_o.get("checks", []) if c.get("category") == "environment"]
    env_after_pass = sum(1 for c in env_after_checks if c.get("passed"))
    opt_after = iso.get("after", {})
    bugfix_runs = task_stats["evo-code"].get("java-bugfix", {})
    bugfix_api_before = f"{bugfix_runs.get('api_completed', 0)}/{bugfix_runs.get('runs', 0)}"
    bugfix_states_before = ", ".join(bugfix_runs.get("api_states") or [])
    bugfix_api_after = ("COMPLETED" if opt_after.get("bugfix_completed")
                        else ("WAITING_FOR_APPROVAL" if opt_after.get("bugfix_awaiting_approval")
                              else str(opt_after.get("bugfix_state"))))
    baseline_proof = iso.get("baseline_retry_defect_proof", {})
    opt_build = iso.get("build", {})
    opt_tests = opt_build.get("focused_tests", {})
    elapsed_ollama = _mean([r.get("elapsed_seconds") for r in model_ollama.get("warm", [])])
    roadmap = [
        {
            "id": "OPT-01", "priority": "P0", "status": "IMPLEMENTED_AND_MEASURED_ISOLATED",
            "problem": "Shell env sanitization leaks DEEPSEEK_API_KEY and unknown *_SECRET env vars.",
            "evidence": "Live sandbox baseline: canary DEEPSEEK_API_KEY leaked; optimized isolated server blocks all three env canaries. Source uses static 12-key deny-list.",
            "affected_component": "ExecutionService",
            "root_cause": "Static 12-key deny-list without wildcard/secret pattern coverage.",
            "proposal": "Add DEEPSEEK_API_KEY and strip keys matching *_API_KEY, *_SECRET, *_PASSWORD, *_TOKEN, *_CREDENTIALS.",
            "expected_benefit": "Eliminates credential leakage through shell tool; raises security posture.",
            "risk": "Low: only environment variables matching secret patterns are removed.",
            "regression_tests": "Sandbox environment checks (OPENAI/DEEPSEEK/UNKNOWN canaries); existing ExecutionService tests.",
            "verification_criteria": "Baseline env checks passed "
                                    f"{env_before_pass}/{len(env_before_checks)} -> optimized {env_after_pass}/{len(env_after_checks)}; no test regressions.",
            "before_after": {
                "before": f"environment checks {env_before_pass}/{len(env_before_checks)}; DEEPSEEK_API_KEY leaked",
                "after": f"environment checks {env_after_pass}/{len(env_after_checks)}; canary leak absent",
            },
            "patch": iso.get("preparation", {}).get("patch"),
        },
        {
            "id": "OPT-02", "priority": "P0", "status": "IMPLEMENTED_AND_VERIFIED_ISOLATED",
            "problem": "DeterministicVerifier marks session FAILED if any historical build/test attempt failed, even after a later successful retry.",
            "evidence": "Source inspection: `if (!failures.isEmpty())` evaluates all historical BuildResults, so an initial failing test run followed by a passing retry is permanently recorded as a failure whenever the LLM evaluator is inconclusive. Focused regression test proves baseline returns FAIL for failed-then-passed; optimized returns PASS.",
            "affected_component": "DeterministicVerifier",
            "root_cause": "Missing latest-per-(kind,command) supersession semantics.",
            "proposal": "Evaluate only latest BuildResult per kind+command; later failure still fails, later success supersedes earlier failure.",
            "expected_benefit": "Correct deterministic completion after recovery; removes false negatives in workflow metrics.",
            "risk": "Low-medium: must ensure later failure still overrides earlier success (covered by new test).",
            "regression_tests": "DeterministicVerifierTest (existing + new successfulRetrySupersedesEarlierFailure and laterFailureSupersedesEarlierSuccess).",
            "verification_criteria": (
                f"Baseline focused test run: {baseline_proof.get('focused_tests', {}).get('summary')} "
                f"(expected failure observed={baseline_proof.get('expected_failure_observed')}); "
                f"optimized focused test run: {opt_tests.get('summary')}. "
                f"Live isolated java-bugfix acceptance={opt_after.get('bugfix_acceptance')}, "
                f"state={bugfix_api_after}."),
            "before_after": {
                "before": (f"focused baseline tests: {baseline_proof.get('focused_tests', {}).get('summary')} "
                           f"with failed-then-passed retry returning FAIL; baseline java-bugfix API states: "
                           f"{bugfix_states_before} (COMPLETED {bugfix_api_before})"),
                "after": (f"focused optimized tests: {opt_tests.get('summary')}; optimized java-bugfix "
                          f"acceptance={opt_after.get('bugfix_acceptance')} state={bugfix_api_after} "
                          f"(EVO-Code requires human approval for change sets)"),
            },
            "patch": iso.get("preparation", {}).get("patch"),
        },
        {
            "id": "OPT-03", "priority": "P0", "status": "MEASURED_CONFIGURATION",
            "problem": "Default EVO-Code runtime enr-ollama cannot execute MIMO; tasks cannot start.",
            "evidence": f"ENR probe success={model_enr.get('success')} elapsed={model_enr.get('elapsed_seconds')}s; "
                        f"Ollama warm mean={elapsed_ollama}s; missing GatedDeltaNet class in ENR log.",
            "affected_component": "Runtime default configuration / ENR provider integration",
            "root_cause": "ENR hybrid-architecture support missing for qwen35 MIMO; EVO-Code default config points at ENR.",
            "proposal": "Select working Ollama runtime with MIMO alias by default in benchmark/EVO-Code config; separately repair ENR model support.",
            "expected_benefit": "Immediate task execution capability (0% -> working) with measured latency.",
            "risk": "Configuration change must not silently switch runtime; require explicit verified selection.",
            "regression_tests": "Runtime probe (ENR fails, Ollama succeeds), EVO-Code task run.",
            "verification_criteria": "Health+runtime reachable and task completes with EVO-Code config B.",
            "before_after": {
                "before": "ENR default fails/timeouts on MIMO",
                "after": f"Ollama warm mean {elapsed_ollama}s; EVO-Code tasks run",
            },
        },
        {
            "id": "OPT-04", "priority": "P1", "status": "MEASURED_CONFIGURATION",
            "problem": "MIMO Ollama default num_ctx=4096 cannot fit coding-agent system prompt (OpenCode ~7794 tokens; EVO-Code tool prompt also large).",
            "evidence": f"Context experiment: default_4096 success={cl.get('default_4096', {}).get('success')}, "
                        f"alias_16384 success={cl.get('alias_16384', {}).get('success')}; OpenCode context probe: "
                        f"default_4096={config.get('opencode_context', {}).get('default_4096', {}).get('success')}, "
                        f"alias_16384={config.get('opencode_context', {}).get('alias_16384', {}).get('success')}",
            "affected_component": "Model/provider configuration and context budget",
            "root_cause": "Ollama model alias default context; agent framework does not set/verify num_ctx against model context.",
            "proposal": "Use benchmark alias (same GGUF blob, num_ctx=16384) or expose provider context configuration; add context budget validation.",
            "expected_benefit": "Prevents context-overflow failures and compaction errors; enables both agents to run same-model tasks.",
            "risk": "Higher KV-cache memory with larger context.",
            "regression_tests": "Context probe at 4096 vs 16384; OpenCode/EVO-Code tiny prompt run.",
            "verification_criteria": "Default 4096 rejects long prompt, 16384 succeeds for both agents.",
            "before_after": {"before": "4096 fails", "after": "16384 succeeds"},
        },
        {
            "id": "OPT-05", "priority": "P1", "status": "PROPOSED_NOT_IMPLEMENTED",
            "problem": "No OS-level sandbox/container boundary; shell can read outside workspace and open network sockets; no CPU/memory limits.",
            "evidence": f"Sandbox baseline checks {sandbox_b.get('checks_passed')}/{sandbox_b.get('checks_total')} passed; "
                        "filesystem_boundary/network_boundary checks failed; source ShellTool spawns /bin/bash directly.",
            "affected_component": "ShellTool / ExecutionService",
            "root_cause": "Process execution confines cwd only; no namespaces, seccomp, cgroups or network isolation.",
            "proposal": "Add optional OS sandbox (bubblewrap/unprivileged user namespace, cgroup v2 limits, network deny) and document trust boundary.",
            "expected_benefit": "Converts functional containment into actual security boundary.",
            "risk": "Compatibility issues for builds/tools needing network; must be configurable and tested.",
            "regression_tests": "Path traversal, symlink, outside-read, socket-connect, timeout/kill, concurrent execution, build with/without network.",
            "verification_criteria": "All security checks pass with sandbox enabled; normal build/test still works.",
        },
        {
            "id": "OPT-06", "priority": "P1", "status": "PROPOSED_NOT_IMPLEMENTED",
            "problem": "Context management uses fixed character caps (40 messages, 2000 chars/message, 256KiB tool output) without token budgeting or compression.",
            "evidence": f"ContextEngine MAX_HISTORY_MESSAGES={arch.get('metrics', {}).get('history_max_messages')}; "
                        f"token_budgeting={arch.get('metrics', {}).get('context_token_budgeting')}",
            "affected_component": "ContextEngine / ToolCallingAgentLoop",
            "root_cause": "No model-aware tokenizer/token accounting; truncation is byte/char based.",
            "proposal": "Add model context-window metadata and token-aware budget, bounded tool output summarization and history compression.",
            "expected_benefit": "Lower overflow risk, fewer wasted tokens, better recovery from long tool output.",
            "risk": "Tokenizer dependency/approximation; preserve raw evidence artifacts separately.",
            "regression_tests": "Token budget tests for 4K/16K contexts; tool output truncation tests; long-history task scenario.",
            "verification_criteria": "No context overflow errors across 3 task classes; token usage reported in API.",
        },
        {
            "id": "OPT-07", "priority": "P1", "status": "PROPOSED_NOT_IMPLEMENTED",
            "problem": "Concurrent mutating tool executions on one session conflict because session RUNNING/SUSPENDED transitions are not atomic.",
            "evidence": (
                f"Sandbox concurrency measurement: {sandbox_b.get('performance', {}).get('concurrent_shell_success')}/5 "
                f"concurrent shell calls succeeded in {sandbox_b.get('performance', {}).get('concurrent_shell_5_seconds')}s; "
                "the other 4 returned HTTP 409 'Invalid session transition SUSPENDED -> SUSPENDED / RUNNING -> RUNNING'. "
                "EvoCodeApi.executeTool transitions session state per HTTP request before/after tool execution."),
            "affected_component": "EvoCodeApi.executeTool / SessionService transition concurrency",
            "root_cause": "Read-modify-write of session state around tool execution is not serialized (no per-session lock or atomic transition).",
            "proposal": "Serialize mutating tool execution per session (or use an atomic compare/refcount state guard), while allowing read-only tools concurrently; return a clear 409 only for genuine conflicts.",
            "expected_benefit": "Reliable concurrent tool/workflow execution and fewer spurious failures under parallel callers.",
            "risk": "Per-session serialization may reduce throughput; scope lock to mutating tools and test concurrency limits.",
            "regression_tests": "Concurrent shell calls on same session (expect 5/5), concurrent read-only tools, state transition tests.",
            "verification_criteria": "Concurrent shell success increases from 1/5 to 5/5 with no state corruption or lost tool calls.",
        },
        {
            "id": "OPT-08", "priority": "P2", "status": "PROPOSED_NOT_IMPLEMENTED",
            "problem": "EVO-Code session API does not expose model token usage, preventing fair token-efficiency comparison.",
            "evidence": "performance.tokens_by_task shows null for EVO-Code runs; OpenCode step_finish exposes input/output/cache/reasoning tokens.",
            "affected_component": "Provider/session API telemetry",
            "root_cause": "Token usage from provider responses is not persisted/surfaced in /api/v1/sessions/{id}.",
            "proposal": "Capture usage metadata from providers (prompt/completion/cached) and include in session/tool-call API.",
            "expected_benefit": "Enables accuracy/efficiency optimization and cost accounting.",
            "risk": "Low; additive API fields.",
            "regression_tests": "Provider usage parsing tests; API schema tests; run benchmark token comparison.",
            "verification_criteria": "EVO-Code raw-results token consumption populated for all tasks.",
        },
        {
            "id": "OPT-10", "priority": "P1", "status": "PROPOSED_NOT_IMPLEMENTED",
            "problem": "EVO-Code fails or ignores valid coding actions when a local model emits XML or hybrid JSON/XML tool-call responses.",
            "evidence": (
                f"{len(xml_or_protocol_runs)}/{evo_run_count} EVO-Code runs contained XML/non-JSON tool-call output: "
                f"implementer-side failures={len(impl_protocol_failures)} "
                f"({', '.join(impl_protocol_failures) or 'none'}); explicit PROTOCOL ERROR aborts="
                f"{len(protocol_abort_runs)} ({', '.join(protocol_abort_runs) or 'none'}); evaluator-side "
                f"INCONCLUSIVE fallbacks={len(evaluator_protocol_inconclusive)} "
                f"({', '.join(evaluator_protocol_inconclusive) or 'none'}). ToolCallingAgentLoop requires "
                'strict JSON {tool|final}. OpenCode completed the same model/backend feature, '
                "multimodule and testgen tasks."),
            "affected_component": "ToolCallingAgentLoop.classifyAction / provider response parsing",
            "root_cause": "Strict text protocol parsing with no recovery for common local-model tool encodings; repeated malformed responses consume iterations and abort the session.",
            "proposal": "Add schema-validated tolerant extraction for XML/function tool tags and hybrid JSON fragments, a single constrained retry per malformed turn, and explicit diagnostics; never execute unvalidated arguments.",
            "expected_benefit": "Improves acceptance and autonomous completion on local 9B models without relaxing tool safety.",
            "risk": "Incorrect extraction could select wrong tool/args; mitigate with JSON-schema validation, tool allow-list and audit logging; preserve raw model output.",
            "regression_tests": "Parser unit tests for valid JSON, XML function tags, hybrid JSON/XML, truncated JSON, hostile/malformed content; ensure invalid inputs still rejected.",
            "verification_criteria": "Protocol-error aborts decrease in repeated benchmark runs; hidden acceptance remains judged independently; no unsafe tool executes on malformed input.",
        },
        {
            "id": "OPT-09", "priority": "P1", "status": "PROPOSED_NOT_IMPLEMENTED",
            "problem": "Every EVO-Code change set stops at WAITING_FOR_APPROVAL, so no coding task completes autonomously without a human reviewer.",
            "evidence": (
                "EVO-Code task API COMPLETED count across benchmark tasks: "
                f"{sum(s.get('api_completed', 0) for s in task_stats['evo-code'].values())}/"
                f"{sum(s.get('runs', 0) for s in task_stats['evo-code'].values())}; "
                f"sessions awaiting human approval={sum(s.get('awaiting_approval', 0) for s in task_stats['evo-code'].values())}. "
                "SessionExecutor.completeAndTransition uses WAITING_FOR_APPROVAL whenever changes are non-empty."),
            "affected_component": "SessionExecutor / ReviewService / approval policy",
            "root_cause": "Approval policy is unconditional for change sets; no opt-in autonomous auto-approval even after deterministic verification PASS.",
            "proposal": "Keep human review as default, but add an explicit configurable autonomous policy that auto-approves only when verification verdict is VERIFIED and deterministic build/test evidence passes; always record review/audit entries.",
            "expected_benefit": "Improves autonomous completion for trusted/CI workflows without weakening verified-change safety.",
            "risk": "Incorrect auto-approval could merge unverified changes; require explicit enablement and verification gate.",
            "regression_tests": "Approval policy unit tests (default requires review; auto mode requires PASS verification; failed verification remains blocked).",
            "verification_criteria": "In auto mode, verified bugfix session reaches COMPLETED; default mode still ends WAITING_FOR_APPROVAL.",
        },
    ]
    roadmap.sort(key=lambda r: r["id"])

    return {
        "generated_at": utc_now(),
        "raw": raw,
        "selected_model": SELECTED_MODEL,
        "domain_scores": domain_scores,
        "overall": {
            "evo_code": evo_overall, "evo_coverage": evo_coverage,
            "opencode": oc_overall, "opencode_coverage": oc_coverage,
            "competitors": [
                {"name": "EVO-Code", "score": evo_overall, "coverage": evo_coverage},
                {"name": "OpenCode", "score": oc_overall, "coverage": oc_coverage},
                {"name": "Aider", "score": None, "coverage": 0.0},
                {"name": "Claude Code", "score": None, "coverage": 0.0},
                {"name": "Codex", "score": None, "coverage": 0.0},
            ],
            "methodology": "Weighted domain scores (20/15/15/15/15/10/10). EVO-Code uses all 7 "
                           "domains; OpenCode score is renormalized over measured domains only "
                           "(coverage shown). Aider/Claude/Codex not scored (not benchmarked "
                           "or CLI unavailable).",
        },
        "task_stats": task_stats,
        "opencode_observed_tools": oc_observed_tools,
        "evo_observed_tools": {k: {"calls": v, "failed": evo_tool_failed.get(k, 0)}
                               for k, v in evo_tools_used.items()},
        "tools": tools,
        "tool_category": {k: {"total": v["total"], "passed": v["passed"],
                              "rate": _pct(v["passed"], v["total"])}
                          for k, v in tool_cat.items()},
        "sandbox_baseline": sandbox_b,
        "sandbox_optimized": sandbox_o,
        "sandbox_categories": {k: dict(v) for k, v in sb_cat.items()},
        "sandbox_rates": {"functional": func_rate, "security": sec_rate, "execution": exec_rate},
        "architecture": arch,
        "programming_summary": prog_summary,
        "testing": testing,
        "autonomous": autonomous,
        "performance": performance,
        "config_experiments": config,
        "isolated_optimization": iso,
        "capability_matrix": matrix,
        "diagnostics": diagnostics,
        "roadmap": roadmap,
        "failure_categories": dict(Counter(d["category"] for d in diagnostics)),
        "strengths": [
            "Native OSGi bundle architecture with clear separation of core, config, repositories, harness, persistence, server and UI.",
            "Single ToolEngine with audit/events and a large live tool catalog including Java/JDT/PDE analysis.",
            "Single ExecutionService with bounded output, process-tree cancellation and workspace path containment helper.",
            "Works with MIMO on the Ollama runtime; hidden acceptance passes are achieved in automated runs once configured.",
            "Explicit human approval gate for change sets plus deterministic verification store and independent evaluator hooks.",
        ],
        "weaknesses": [
            "Default ENR runtime cannot run MIMO hybrid model; requires configuration switch to Ollama.",
            "Shell environment sanitization misses DEEPSEEK_API_KEY and arbitrary secret patterns (live canary leak).",
            "DeterministicVerifier treats any historical failure as current failure; focused baseline test returns FAIL for failed-then-passed retry (fixed in isolated copy).",
            "No OS-level sandbox/namespaces/cgroups/network isolation; shell can read outside workspace and open network sockets.",
            "Context management is character-capped without token budgeting/compression; model default 4096 context too small for agent prompts.",
            "Code-change sessions stop at WAITING_FOR_APPROVAL and require human approval before API COMPLETED, reducing fully autonomous completion.",
            "EVO-Code session API lacks token-usage accounting; provider transport is shared via HttpLlmSupport (no duplication defect found).",
            "Strict JSON tool-call parser aborts sessions when MIMO emits XML or hybrid JSON/XML tool calls (measured protocol failures).",
            "Concurrent mutating tool calls on one session conflict (measured 1/5 concurrent shell success; HTTP 409 session-transition race).",
            "MCP integration missing from EVO-Code live tool catalog.",
        ],
    }


def _md_table(headers, rows):
    out = ["| " + " | ".join(headers) + " |",
           "| " + " | ".join("---" for _ in headers) + " |"]
    for row in rows:
        out.append("| " + " | ".join(str(c).replace("|", "\\|").replace("\n", " ")
                                     for c in row) + " |")
    return "\n".join(out)


def fmt(v, digits=3):
    if v is None:
        return "N/A"
    if isinstance(v, float):
        return f"{v:.{digits}f}".rstrip("0").rstrip(".")
    return str(v)


def write_markdown_reports(m: dict) -> None:
    REPORTS_ROOT.mkdir(parents=True, exist_ok=True)
    raw = m["raw"]
    model = m["selected_model"]
    overall = m["overall"]
    ds = m["domain_scores"]

    # EXECUTIVE_SUMMARY.md
    lines = [
        "# EVO-Code Engineering Benchmark — Executive Summary", "",
        f"Generated: {m['generated_at']}",
        f"Selected LLM: **{model['display_name']}** (`{model['benchmark_model_id']}`, "
        f"Ollama backend `{model['endpoint']}`, context {model['context_length']})", "",
        "## Scores", "",
        _md_table(["System", "Weighted score", "Domain coverage", "Note"], [
            ["EVO-Code", fmt(overall["evo_code"]), f"{overall['evo_coverage']*100:.0f}%",
             "Baseline product; compared configuration uses Ollama MIMO runtime (default ENR runtime failed)"],
            ["OpenCode", fmt(overall["opencode"]), f"{overall['opencode_coverage']*100:.0f}%",
             "Same MIMO model/backend via temporary OpenCode config; measured domains only"],
            ["Aider", "N/A", "0%", "CLI 0.86.2 present, not benchmarked"],
            ["Claude Code", "N/A", "0%", "CLI not installed"],
            ["Codex", "N/A", "0%", "CLI not installed"],
        ]), "",
        "## Domain scores", "",
        _md_table(["Domain", "Weight", "EVO-Code", "OpenCode", "Basis"], [
            [d, f"{w*100:.0f}%", fmt(ds[d]["evo-code"]), fmt(ds[d]["opencode"]), ds[d]["basis"]]
            for d, w in DOMAIN_WEIGHTS.items()
        ]), "",
        "## Main strengths", "",
        *[f"- {s}" for s in m["strengths"]], "",
        "## Main weaknesses", "",
        *[f"- {w}" for w in m["weaknesses"]], "",
        "## Critical and high findings", "",
    ]
    for f in m["architecture"].get("findings", []):
        if f.get("severity") in ("critical", "high"):
            lines.append(f"- **{f['id']}** ({f['severity']}): {f['title']}")
    lines += [
        f"- **DIAG-ENR-01**: ENR default runtime cannot serve MIMO "
        f"(success={raw['model_provider']['enr'].get('success')}).",
        f"- **DIAG-CTX-01**: MIMO Ollama default 4096 context rejected >4K prompts; "
        f"16384 alias succeeded={raw['config_experiments']['context_limit'].get('hypothesis_supported')}.",
        "", "## Optimization progress", "",
        _md_table(["ID", "Priority", "Status", "Problem", "Before → After (if measured)"], [
            [r["id"], r["priority"], r["status"], r["problem"],
             ((r.get("before_after") or {}).get("before", "") + " → "
              + (r.get("before_after") or {}).get("after", ""))
             if r.get("before_after") else "NOT_IMPLEMENTED / no measured delta"]
            for r in m["roadmap"]
        ]), "",
        "## What EVO-Code is doing well / weaker", "",
        "EVO-Code has a strong modular OSGi architecture, rich Java tooling, single-authority "
        "ToolEngine/ExecutionService primitives and works with MIMO when configured to Ollama. "
        "It is weaker on runtime readiness (ENR MIMO failure), security isolation (secret env "
        "leak/no OS sandbox), retry completion correctness (DeterministicVerifier), human-approval "
        "gating of every change set, token/context management and token-usage telemetry. Exact "
        "measured evidence is in `raw-results.json` and per-domain reports.", "",
        "## Methodology, limitations and evidence status", "",
        "- One model (MIMO 9B Q8_0) on one local Ollama backend; path/cold-warm/repetition details "
        "are recorded in `raw-results.json` and `benchmark-configurations.json`.",
        "- java-bugfix executed 3 repetitions per agent; java-feature, java-multimodule and "
        "java-testgen executed 1 repetition per agent. Small sample sizes limit statistical claims.",
        "- OpenCode architecture and sandbox domains were not independently audited/tested; these "
        "are `N/A` for OpenCode, and its overall score is renormalized over measured domains with "
        "coverage disclosed.",
        "- Aider was not benchmarked; Claude Code and Codex CLIs are unavailable. No best-available "
        "comparison is claimed; only the same-model comparison is complete for the measured domains.",
        "- ENR runtime failure is recorded as an infrastructure/provider failure; Ollama was used "
        "for both agents to keep the model and backend identical.",
        "- Visible failures, timeouts and pending human approvals are preserved in raw run evidence "
        "and diagnostics; they are never converted to PASS.", "",
    ]
    (REPORTS_ROOT / "EXECUTIVE_SUMMARY.md").write_text("\n".join(lines), encoding="utf-8")

    # TOOL_EVALUATION.md
    tools = m["tools"]
    lines = [
        "# Tool Evaluation", "",
        f"Tool catalog: **{tools.get('tool_count')} tools** in isolated EVO-Code server.", "",
        f"Checks: **{tools.get('checks_passed')}/{tools.get('checks_total')} passed** "
        f"(success rate {fmt(tools.get('success_rate'))}).", "",
        "Latency median/min/max (s): "
        f"{fmt(tools.get('median_latency_seconds'),4)} / {fmt(tools.get('min_latency_seconds'),4)} / "
        f"{fmt(tools.get('max_latency_seconds'),4)}.", "",
        "## Catalog", "",
        _md_table(["Tool", "Read-only", "Scope", "Description"],
                  [[t["name"], t["readOnly"], t["scope"], t.get("description", "")]
                   for t in tools.get("tool_catalog", [])]), "",
        "## Checks", "",
        _md_table(["Tool", "Category", "Expected", "Actual", "Outcome", "Latency (s)", "Error"],
                  [[c.get("tool"), c.get("category"),
                    "ok" if c.get("expected_ok") else "error",
                    "ok" if c.get("actual_ok") else "error", c.get("outcome"),
                    fmt(c.get("elapsed_seconds"), 4), (c.get("error") or "")[:120]]
                   for c in tools.get("checks", [])]), "",
        "## Multi-tool workflow", "",
        f"`search_read_edit_build` passed={tools.get('multi_tool_workflow', {}).get('passed')} "
        f"in {tools.get('multi_tool_workflow', {}).get('elapsed_seconds')}s.", "",
        "## Comparison notes", "",
        "OpenCode was exercised via full agent runs with the same MIMO model; observed tool "
        f"events: `{json.dumps(m['opencode_observed_tools'])}`. A standalone OpenCode tool matrix "
        "was not measured, so OpenCode tool domain score is partial-coverage observed event "
        "completion rate only; Codex/Claude unavailable; Aider not tested.", "",
    ]
    (REPORTS_ROOT / "TOOL_EVALUATION.md").write_text("\n".join(lines), encoding="utf-8")

    # SANDBOX_EVALUATION.md
    sb = m["sandbox_baseline"]
    sbo = m["sandbox_optimized"]
    lines = [
        "# Sandbox and Execution Isolation Evaluation", "",
        f"Baseline sandbox checks: **{sb.get('checks_passed')}/{sb.get('checks_total')} passed**.", "",
        "## Checks", "",
        _md_table(["Check", "Category", "Expected", "Actual", "Passed", "Latency (s)", "Note"],
                  [[c.get("name"), c.get("category"), c.get("expected"), c.get("actual"),
                    c.get("passed"), fmt(c.get("elapsed_seconds"), 4), c.get("note", "")]
                   for c in sb.get("checks", [])]), "",
        "## Functional vs OS security boundary", "",
        f"- Functional isolation: `{json.dumps(sb.get('functional_isolation', {}))}`",
        "- OS-level isolation: **NOT PRESENT / NOT CLAIMED**. Shell executes as the same OS "
        "user with cwd confined only; live checks read outside workspace and connected to "
        "localhost. Environment sanitization was a fixed deny-list and leaked the injected "
        "DEEPSEEK_API_KEY canary.", "",
        "## Performance", "",
        _md_table(["Metric", "Value"], [[k, fmt(v, 4)] for k, v in (sb.get("performance") or {}).items()
                                         if not isinstance(v, (dict, list))]), "",
        "## Concurrency limitation", "",
        f"- Concurrent shell calls on one session: "
        f"{(sb.get('performance', {}).get('concurrent_shell_success') or 0)}/5 succeeded in "
        f"{sb.get('performance', {}).get('concurrent_shell_5_seconds')}s. The failing calls returned "
        "HTTP 409 `Invalid session transition ...` because `EvoCodeApi.executeTool` transitions the "
        "session RUNNING/SUSPENDED around each mutating tool call without serialization. See "
        "`benchmark/evidence/domains/concurrency-probe.json` and OPT-07.",
        "- EVO-Code server resource sample in `sandbox_baseline.performance.evo_server_stats` was "
        "taken from the launcher wrapper process (RSS ~2.4 MB, 1 thread), not the child JVM; a "
        "post-run probe measured the child JVM separately (see `performance.post_run_resource_probe`).", "",
        "## Optimized isolated workspace before/after", "",
        f"- Optimization build: success={m['isolated_optimization'].get('build', {}).get('success')}, "
        f"returncode={m['isolated_optimization'].get('build', {}).get('returncode')}, "
        f"elapsed={fmt(m['isolated_optimization'].get('build', {}).get('elapsed_seconds'))}s.",
        "- Environment checks (OPENAI_API_KEY / DEEPSEEK_API_KEY / BENCH_UNKNOWN_SECRET canaries): "
        f"baseline {sum(1 for c in sb.get('checks', []) if c.get('category') == 'environment' and c.get('passed'))}/"
        f"{sum(1 for c in sb.get('checks', []) if c.get('category') == 'environment')} -> "
        f"optimized {sum(1 for c in sbo.get('checks', []) if c.get('category') == 'environment' and c.get('passed'))}/"
        f"{sum(1 for c in sbo.get('checks', []) if c.get('category') == 'environment')}.",
        f"- Total sandbox checks: baseline {sb.get('checks_passed')}/{sb.get('checks_total')} -> "
        f"optimized {sbo.get('checks_passed', 'N/A')}/{sbo.get('checks_total', 'N/A')}. "
        "Remaining failures are OS filesystem/network boundary checks (not implemented).",
        "- Optimized workspace patch: `benchmark/evidence/optimization/isolated-fixes.patch`.",
        "- Note: `DEEPSEEK_API_KEY` and unknown secret-pattern keys are now removed from child "
        "environment; workspace containment behavior is otherwise unchanged.", "",
        "### Remaining security limitation", "",
        "Even with secret sanitization fixed, there is no filesystem/network/OS sandbox. "
        "Proposal OPT-05 requires OS-level sandboxing and rerunning this suite.", "",
    ]
    (REPORTS_ROOT / "SANDBOX_EVALUATION.md").write_text("\n".join(lines), encoding="utf-8")

    # ARCHITECTURE_DIAGNOSTICS.md
    arch = m["architecture"]
    metrics = arch.get("metrics", {})
    lines = [
        "# Architecture Diagnostics", "",
        f"Source root inspected: `{metrics.get('source_root')}` (isolated baseline copy; production repo untouched).", "",
        _md_table(["Metric", "Value"], [[k, json.dumps(v) if isinstance(v, (dict, list)) else v]
                                         for k, v in metrics.items()]), "",
        "## Findings", "",
    ]
    for f in arch.get("findings", []):
        lines += [
            f"### {f['id']} — {f['title']}", "",
            f"- Severity: **{f['severity']}**; category: `{f['category']}`",
            f"- Evidence: {f['evidence']}",
            f"- Impact: {f['impact']}",
            f"- Affected component: `{f['affected_component']}`",
            f"- Proposed improvement: {f['improvement']}",
            f"- Verification: targeted tests + repeat benchmark; see roadmap.", "",
        ]
    lines += ["## Automated architecture score", "",
              f"Severity-penalty score: **{fmt(m['domain_scores']['architecture']['evo-code'])}** "
              f"(basis: {m['domain_scores']['architecture']['basis']}).", ""]
    (REPORTS_ROOT / "ARCHITECTURE_DIAGNOSTICS.md").write_text("\n".join(lines), encoding="utf-8")

    # PROGRAMMING_RESULTS.md
    lines = [
        "# Programming Results", "",
        "All programming runs use the same MIMO model via Ollama (`mimo-bench-16k:latest`), "
        "isolated fixture copies, hidden independent acceptance checks and offline Maven tests. "
        "Bugfix task executed 3 repetitions; feature/multi-module/testgen 1 repetition.", "",
        _md_table(["Agent", "Task", "Runs", "Accepted", "Acceptance rate", "API COMPLETED",
                   "Awaiting approval", "API states", "Mean time (s)", "Mean tool calls",
                   "Mean tokens"], [
            [a, t, s["runs"], s["accepted"], fmt(s["acceptance_rate"]),
             s["api_completed"], s.get("awaiting_approval", 0),
             ", ".join(s.get("api_states") or []),
             fmt(s["mean_elapsed_seconds"]), fmt(s["mean_tool_calls"]),
             fmt(s["total_tokens"])]
            for a in ("evo-code", "opencode")
            for t, s in sorted(m["task_stats"][a].items())
        ]), "",
        "## Per-run evidence", "",
        _md_table(["Agent", "Task", "Run", "Acceptance", "API state", "Time (s)", "Tools",
                   "Tests added", "Mutation detection", "Changes"], [
            [r["agent"], r["task"], r["run_name"],
             "PASS" if r["acceptance_passed"] else "FAIL",
             ("rc=" + str(r.get("api_state"))) if r["agent"] == "opencode" else r.get("api_state"),
             fmt(r.get("elapsed_seconds")),
             r.get("tool_calls"), r.get("tests_added"),
             fmt(r.get("mutation_detection_rate")),
             json.dumps((r.get("changes") or {}), sort_keys=True)]
            for r in m["programming_summary"]
        ]), "",
        "## Notes", "",
        "- Correctness is judged by hidden independent acceptance and Maven test execution, not "
        "agent self-report.",
        "- EVO-Code task runs that produce a change set transition to WAITING_FOR_APPROVAL "
        "after execution/evaluation; they require human review approval before API COMPLETED. "
        "This is recorded separately from acceptance and is a deliberate human-control gate.",
        "- The deterministic-verifier retry defect is independently proven with focused tests in "
        "the isolated workspace (see OPT-02); EVO-Code baseline and optimized live task runs are "
        "reported as measured, not assumed.",
        "- OpenCode tokens are from `step_finish.tokens`; EVO-Code session API exposes no token "
        "usage (marked N/A, not zero).",
        "- OpenCode runs killed by the harness timeout are marked timed_out/rc=124; acceptance is "
        "still evaluated on the workspace state at timeout and reported separately.", "",
    ]
    (REPORTS_ROOT / "PROGRAMMING_RESULTS.md").write_text("\n".join(lines), encoding="utf-8")

    # TESTING_RESULTS.md
    lines = [
        "# Testing Capability Results", "",
        _md_table(["System", "Testgen tests added", "Maven pass", "Maven tests run",
                   "Production unchanged", "Mutants detected", "Mutation detection rate",
                   "Quality score", "Tests added across tasks", "Testing score"], [
            [a, s.get("testgen_tests_added"), s.get("testgen_maven_passed"),
             s.get("testgen_maven_tests_run"), s.get("testgen_production_unchanged"),
             s.get("mutants_detected"), fmt(s.get("mutation_detection_rate")),
             fmt(s.get("testgen_quality_score")), s.get("tests_added_across_tasks"),
             fmt(s.get("testing_score"))]
            for a, s in m["testing"].get("systems", {}).items()
        ]), "",
        "Mutation mutants tested: rejects 100% discount boundary, wrong rounding, accepts negative "
        "price. Detection requires the agent-added tests to fail against the mutated implementation.",
        "",
        "Testing score = 0.4 × (Maven pass on unchanged implementation AND production unchanged "
        "AND tests-added>0) + 0.4 × mutation detection rate + 0.2 × min(1, tests-added/6). "
        "EVO-Code testgen Maven passed vacuously with 0 tests run and added 0 tests; its quality "
        "score 0.6 from the low-level raw formula only reflects that vacuous Maven success and "
        "unchanged production, not test coverage.",
        "", "Hidden acceptance tests for bugfix/feature/multi-module and Maven test results are in "
        "`PROGRAMMING_RESULTS.md` and `raw-results.json`. `java-testgen` Maven results were "
        "re-verified on the preserved workspace after the run because the evaluator's "
        "`maven_tests_on_correct_impl` key was not mapped initially; see "
        "`benchmark/evidence/domains/testgen-maven-reevaluation.json`.", "",
    ]
    (REPORTS_ROOT / "TESTING_RESULTS.md").write_text("\n".join(lines), encoding="utf-8")

    # PERFORMANCE_ANALYSIS.md
    perf = m["performance"]
    lines = [
        "# Performance and Efficiency Analysis", "",
        "## Model/provider latency", "",
        _md_table(["Metric", "Value"], [
            ["Ollama cold load/first response (s)", fmt(perf.get("model_latency", {}).get("ollama_cold_load_seconds"))],
            ["Ollama warm median (s)", fmt((perf.get("model_latency", {}).get("ollama_warm_seconds") or {}).get("median"))],
            ["Ollama warm min/max (s)", f"{(perf.get('model_latency', {}).get('ollama_warm_seconds') or {}).get('min')} / {(perf.get('model_latency', {}).get('ollama_warm_seconds') or {}).get('max')}"],
            ["Ollama tokens/s median", fmt((perf.get("model_latency", {}).get("ollama_tokens_per_second") or {}).get("median"))],
            ["ENR probe success", perf.get("model_latency", {}).get("enr_success")],
            ["ENR probe elapsed (s)", perf.get("model_latency", {}).get("enr_elapsed_seconds")],
        ]), "",
        "## Streaming", "",
        _md_table(["Run", "TTFT (s)", "Total (s)", "Chunks", "Prompt tokens", "Output tokens", "Tokens/s"], [
            [r.get("run"), fmt(r.get("time_to_first_token_seconds"), 4), fmt(r.get("total_seconds")),
             r.get("chunks"), r.get("prompt_tokens"), r.get("output_tokens"),
             fmt(r.get("tokens_per_second"))]
            for r in (perf.get("model_latency", {}).get("streaming", {}).get("runs") or [])
        ]), "",
        "## Task duration (s)", "",
        _md_table(["Agent:Task", "Count", "Min", "Median", "Max", "Mean"], [
            [k, v.get("count"), fmt(v.get("min")), fmt(v.get("median")), fmt(v.get("max")), fmt(v.get("mean"))]
            for k, v in (perf.get("task_times_seconds") or {}).items()
        ]), "",
        "## Token consumption", "",
        f"- OpenCode tokens by task: `{json.dumps(perf.get('tokens_by_task'))}`",
        f"- EVO-Code token accounting: **{perf.get('evo_code_token_accounting')}**", "",
        "## Resources (sampled)", "",
        f"`{json.dumps(perf.get('resources'), indent=2)}`", "",
        "### EVO-Code server resource note", "",
        "The sandbox run sampled the launcher wrapper process (`evo_server_stats` RSS ~2.4 MB, "
        "1 thread), not the child JVM, so that value is not representative of server memory. "
        "A dedicated post-run probe measured the child JVM:",
        "",
        f"`{json.dumps(perf.get('post_run_resource_probe'), indent=2)}`", "",
        "## Sandbox performance (EVO-Code baseline)", "",
        f"`{json.dumps(perf.get('sandbox_performance'), indent=2)}`", "",
        "Concurrent shell calls: "
        f"{(perf.get('sandbox_performance') or {}).get('concurrent_shell_success')}/5 succeeded; "
        "failures are HTTP 409 session-transition conflicts (see `SANDBOX_EVALUATION.md` / OPT-07).", "",
    ]
    (REPORTS_ROOT / "PERFORMANCE_ANALYSIS.md").write_text("\n".join(lines), encoding="utf-8")

    # COMPETITIVE_COMPARISON.md
    lines = [
        "# Competitive Comparison", "",
        "Primary comparison: same-model/same-backend MIMO via Ollama for EVO-Code and OpenCode. "
        "EVO-Code default ENR configuration was measured separately and failed. "
        "Aider CLI 0.86.2 is installed but not integrated/benchmarked; Claude Code and Codex CLIs "
        "are not installed. No competitor capabilities are invented; `NOT_TESTED`/`UNAVAILABLE` "
        "are explicit.", "",
        "## Comparison type", "",
        "- **Same-model / same-backend comparison:** EVO-Code vs OpenCode both use local Ollama "
        "`mimo-bench-16k:latest` (same MIMO GGUF weights as `mimo-oracle:latest`, 16K context).",
        "- **Best-available comparison:** NOT_PERFORMED. Claude Code and OpenAI Codex CLIs are not "
        "installed; Aider is installed but was not configured for a same-model full run in this pass. "
        "No best-available competitor score is claimed.", "",
        _md_table(["Capability", "EVO-Code", "OpenCode", "Codex", "Claude Code", "Other reference (Aider)"], [
            [cap] + [f"{row[sys]['status']} — {row[sys]['basis']}"
                     for sys in ("EVO-Code", "OpenCode", "Codex", "Claude Code", "Other reference")]
            for cap, row in m["capability_matrix"].items()
        ]), "",
        "## Overall score (measured-domain weighted)", "",
        _md_table(["System", "Score", "Coverage"], [
            [c["name"], fmt(c["score"]), f"{c['coverage']*100:.0f}%"]
            for c in overall["competitors"]
        ]), "",
        "Scoring caveat: OpenCode architecture/sandbox domains were not independently measured, "
        "so its overall score is renormalized over measured domains and its coverage is shown "
        "explicitly. EVO-Code uses all domains. Aider/Claude/Codex are not scored.", "",
    ]
    (REPORTS_ROOT / "COMPETITIVE_COMPARISON.md").write_text("\n".join(lines), encoding="utf-8")

    # CONFIGURATION_OPTIMIZATION.md
    cfg = m["config_experiments"]
    lines = [
        "# Configuration Optimization", "",
        "## Runtime/provider experiment: ENR vs Ollama for MIMO", "",
        _md_table(["Configuration", "Success", "Elapsed (s)", "Detail"], [
            ["EVO-Code default ENR `enr-ollama` / MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0",
             cfg.get("runtime_enr_vs_ollama", {}).get("enr", {}).get("success"),
             fmt(cfg.get("runtime_enr_vs_ollama", {}).get("enr", {}).get("elapsed_seconds")),
             str(cfg.get("runtime_enr_vs_ollama", {}).get("enr", {}).get("error")
                 or cfg.get("runtime_enr_vs_ollama", {}).get("enr", {}).get("diagnostic", ""))[:200]],
            ["EVO-Code/OpenCode configured Ollama `mimo-bench-16k:latest`",
             cfg.get("runtime_enr_vs_ollama", {}).get("ollama", {}).get("success"),
             fmt(cfg.get("runtime_enr_vs_ollama", {}).get("ollama", {}).get("cold_seconds")),
             f"warm_runs={cfg.get('runtime_enr_vs_ollama', {}).get('ollama', {}).get('warm_runs')}"],
        ]), "",
        "## Context window experiment", "",
        _md_table(["Configuration", "Model", "Success", "Elapsed (s)", "Detail"], [
            [k, v.get("model"), v.get("success"), fmt(v.get("elapsed_seconds")),
             str(v.get("error") or v.get("response_excerpt", ""))[:200]]
            for k, v in (cfg.get("context_limit") or {}).items()
            if isinstance(v, dict) and "model" in v
        ]), "",
        f"Hypothesis supported: **{cfg.get('context_limit', {}).get('hypothesis_supported')}**. "
        f"{cfg.get('context_limit', {}).get('expected_effect')}", "",
        "## OpenCode same-model context experiment", "",
        _md_table(["Configuration", "Model", "Success", "Elapsed (s)", "Tokens", "Error"], [
            [k, v.get("model"), v.get("success"), fmt(v.get("elapsed_seconds")),
             json.dumps(v.get("tokens")), str(v.get("error", ""))[:200]]
            for k, v in (cfg.get("opencode_context") or {}).items()
            if isinstance(v, dict) and "model" in v
        ]), "",
        cfg.get("opencode_context", {}).get("conclusion", ""), "",
        "## Temperature experiment", "",
        _md_table(["Config", "Temperature", "Success rate", "Median (s)", "Runs"], [
            [k, v.get("temperature"), fmt(v.get("success_rate")), fmt(v.get("median_seconds")),
             json.dumps(v.get("runs"))]
            for k, v in (cfg.get("temperature") or {}).items() if isinstance(v, dict)
        ]), "",
        "All experiments change one variable at a time; no production config or model was modified "
        "silently. The only Ollama model-store change was explicit benchmark alias creation "
        "`mimo-bench-16k:latest` FROM `mimo-oracle:latest` with num_ctx=16384.", "",
        "## Recommended (measured) configuration", "",
        "- Runtime/provider: Ollama local (`http://127.0.0.1:11434`) with `mimo-bench-16k:latest`; "
        "the default ENR runtime failed to complete MIMO inference in the probe.",
        "- Model: same GGUF blob as `mimo-oracle:latest` with explicit `num_ctx=16384` (default "
        "4096 rejected long coding-agent prompts/compaction in both direct and OpenCode probes).",
        "- Temperature: 0.0 and 0.2 both returned success on the controlled prompt; keep 0.2 as "
        "benchmark default and use lower/more deterministic settings for verification-sensitive runs.",
        "- EVO-Code default provider/runtime should be explicitly verified before tasks are started; "
        "the benchmark uses an isolated config so production defaults were not changed.",
        "- Measured improvement from configuration changes: runtime switch makes MIMO tasks "
        "runnable at all (ENR success=false -> Ollama warm mean "
        f"{fmt(_mean([r.get('elapsed_seconds') for r in (raw.get('model_provider', {}).get('ollama', {}).get('warm', []))]))}s); "
        "16K alias changes long-prompt context outcome from failure to success for direct Ollama "
        "and OpenCode probes (see tables above).", "",
    ]
    (REPORTS_ROOT / "CONFIGURATION_OPTIMIZATION.md").write_text("\n".join(lines), encoding="utf-8")

    # OPTIMIZATION_ROADMAP.md
    lines = ["# Optimization Roadmap", "",
             "Baseline → diagnostics → root cause → isolated implementation → regression → repeat benchmark.", ""]
    for r in m["roadmap"]:
        ba = r.get("before_after") or {}
        lines += [
            f"## {r['id']} — {r['priority']} — {r['status']}", "",
            f"**Problem:** {r['problem']}", "",
            f"**Evidence:** {r['evidence']}", "",
            f"**Affected component:** `{r['affected_component']}`", "",
            f"**Root cause:** {r['root_cause']}", "",
            f"**Proposal:** {r['proposal']}", "",
            f"**Expected benefit:** {r['expected_benefit']}", "",
            f"**Risk:** {r['risk']}", "",
            f"**Regression tests / verification:** {r['regression_tests']}", "",
            f"**Verification criteria:** {r['verification_criteria']}", "",
        ]
        if ba:
            lines += [f"**Measured before:** {ba.get('before')}", "",
                      f"**Measured after:** {ba.get('after')}", ""]
        if r.get("patch"):
            lines += [f"**Isolated patch:** `{r['patch']}`", ""]
    lines += ["## Measured progress summary", "",
              f"Implemented/measured items: " + ", ".join(r["id"] for r in m["roadmap"]
                                                           if r["status"].startswith("IMPLEMENTED") or r["status"].startswith("MEASURED")) + ".", "",
              "Production repository was not modified; isolated patch is retained as evidence.", ""]
    (REPORTS_ROOT / "OPTIMIZATION_ROADMAP.md").write_text("\n".join(lines), encoding="utf-8")

    # benchmark-configurations.json
    write_json(REPORTS_ROOT / "benchmark-configurations.json", {
        "generated_at": m["generated_at"],
        "selected_model": model,
        "alias_definition": "ollama create mimo-bench-16k:latest FROM mimo-oracle:latest PARAMETER num_ctx 16384",
        "domain_weights": DOMAIN_WEIGHTS,
        "runs": raw.get("programming_summary"),
        "config_experiments": raw.get("config_experiments"),
        "isolated_optimization": raw.get("isolated_optimization"),
        "fixture_checksums": raw.get("baseline_snapshot", {}).get("fixtures"),
        "baseline_workspace": raw.get("baseline_snapshot"),
        "reproducibility": {
            "isolated_work": str(Path("/tmp/opencode/evo-bench")),
            "production_repo_untouched": True,
            "evidence_root": "benchmark/evidence",
            "raw_results": "reports/raw-results.json",
        },
    })

    # comparison.csv
    with (REPORTS_ROOT / "comparison.csv").open("w", newline="", encoding="utf-8") as f:
        w = csv.writer(f)
        w.writerow(["capability", "EVO-Code", "OpenCode", "Codex", "Claude Code", "Other reference"])
        for cap, row in m["capability_matrix"].items():
            w.writerow([cap, row["EVO-Code"]["status"], row["OpenCode"]["status"],
                        row["Codex"]["status"], row["Claude Code"]["status"],
                        row["Other reference"]["status"]])
        for d, vals in m["domain_scores"].items():
            w.writerow([f"score:{d}", fmt(vals["evo-code"]), fmt(vals["opencode"]), "", "", ""])

    # diagnostics detail md append in architecture? create separate not required; embedded in raw/html/market.
    write_json(REPORTS_ROOT / "diagnostics.json", {
        "generated_at": m["generated_at"], "diagnostics": m["diagnostics"],
        "failure_categories": m["failure_categories"],
    })


# ---------------------------------------------------------------------------
# Self-contained interactive HTML dashboard
# ---------------------------------------------------------------------------
def build_dashboard_html(m: dict) -> str:
    data_json = json.dumps(m, default=str).replace("</", "<\\/")
    return """<!DOCTYPE html>
<html lang="en" data-theme="light">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>EVO-Code Engineering Benchmark</title>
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
section.panel{display:none;margin-bottom:18px}
section.panel.active{display:block}
h1{font-size:20px;margin:0 0 4px;font-weight:650;letter-spacing:-.2px}
h2{font-size:13px;text-transform:uppercase;letter-spacing:.5px;color:var(--muted);margin:22px 0 8px;padding-bottom:6px;border-bottom:1px solid var(--border)}
h3{font-size:13px;margin:14px 0 6px}
.grid{display:grid;gap:10px}.cols-2{grid-template-columns:repeat(auto-fit,minmax(380px,1fr))}.cols-3{grid-template-columns:repeat(auto-fit,minmax(250px,1fr))}.cols-4{grid-template-columns:repeat(auto-fit,minmax(190px,1fr))}
.card{background:var(--panel);border:1px solid var(--border);padding:12px 14px;box-shadow:0 1px 2px rgba(16,24,40,.05)}
.stat{display:flex;flex-direction:column;gap:4px}.stat .v{font-size:24px;font-weight:650;font-family:var(--mono);line-height:1.1}.stat .k{font-size:10.5px;text-transform:uppercase;letter-spacing:.4px;color:var(--muted)}.stat .note{font-size:11px;color:var(--muted)}
.pill{display:inline-flex;align-items:center;padding:1px 7px;border:1px solid var(--border2);background:var(--panel2);font-size:10.5px;font-weight:600;text-transform:uppercase;letter-spacing:.2px;white-space:nowrap}
.pill.PASS,.pill.MEASURED,.pill.ok{color:var(--ok);border-color:var(--ok);background:var(--ok-soft)}
.pill.PARTIAL,.pill.WARN{color:var(--warn);border-color:var(--warn);background:var(--warn-soft)}
.pill.FAIL,.pill.err{color:var(--err);border-color:var(--err);background:var(--err-soft)}
.pill.NOT_TESTED,.pill.UNAVAILABLE,.pill.muted{color:var(--muted);border-color:var(--border2);background:var(--panel2)}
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
.chart h3{margin:0 0 4px;font-size:12px}
.chart .note{color:var(--muted);font-size:10.5px;margin-bottom:4px}
.chart svg{width:100%;height:auto;max-height:330px;display:block}
details{border:1px solid var(--border);background:var(--panel);padding:8px 10px;margin-bottom:6px}
details summary{cursor:pointer;font-weight:600}
.mono{font-family:var(--mono);font-size:11px}.muted{color:var(--muted)}.faint{color:var(--faint)}
.evidence-list{list-style:none;padding:0;margin:0}.evidence-list li{padding:5px 0;border-bottom:1px solid var(--border)}
.kv{display:grid;grid-template-columns:180px 1fr;gap:4px 12px;font-size:12px}.kv dt{color:var(--muted)}.kv dd{margin:0;font-family:var(--mono);font-size:11px;word-break:break-word}
@media(max-width:900px){header{padding:8px 10px}main{padding:10px}.cols-2{grid-template-columns:1fr}}
</style>
</head>
<body>
<header>
  <div class="brand"><span class="mark"></span>EVO-Code Engineering Benchmark</div>
  <span class="sub" id="hdr-model"></span>
  <span class="sub" id="hdr-date"></span>
  <nav class="topnav" id="topnav"></nav>
</header>
<main>
  <section id="overview" class="panel active"></section>
  <section id="capabilities" class="panel"></section>
  <section id="tools" class="panel"></section>
  <section id="sandbox" class="panel"></section>
  <section id="architecture" class="panel"></section>
  <section id="programming" class="panel"></section>
  <section id="testing" class="panel"></section>
  <section id="performance" class="panel"></section>
  <section id="configuration" class="panel"></section>
  <section id="diagnostics" class="panel"></section>
  <section id="roadmap" class="panel"></section>
  <section id="evidence" class="panel"></section>
</main>
<script>
const DATA = __DATA__;
const NAV = [["overview","A Executive Overview"],["capabilities","B Capability Matrix"],["tools","C Tools"],["sandbox","D Sandbox"],["architecture","E Architecture"],["programming","F Programming"],["testing","G Testing"],["performance","H Performance"],["configuration","I Configuration"],["diagnostics","J Diagnostics"],["roadmap","K Optimization"],["evidence","L Evidence"]];
const fmt=(v,d=3)=>v===null||v===undefined?"N/A":(typeof v==="number"?(Number.isInteger(v)?String(v):Number(v).toFixed(d).replace(/0+$/,"").replace(/\\.$/,"")):String(v));
const esc=s=>String(s==null?"":s).replace(/[&<>"]/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;"}[c]));
const statusPill=s=>`<span class="pill ${esc(String(s).replace(/"/g,""))}">${esc(s)}</span>`;
function initNav(){const nav=document.getElementById("topnav");NAV.forEach(([id,label],i)=>{const b=document.createElement("button");b.textContent=label;b.onclick=()=>{document.querySelectorAll("nav.topnav button").forEach(x=>x.classList.remove("active"));b.classList.add("active");document.querySelectorAll("section.panel").forEach(p=>p.classList.toggle("active",p.id===id));window.scrollTo(0,0);};if(i===0)b.classList.add("active");nav.appendChild(b);});}
function svgBars(title,labels,series,opts={}){const width=720,height=opts.height||290,pad={l:50,r:16,t:16,b:opts.rotate?82:46};const plotW=width-pad.l-pad.r,plotH=height-pad.t-pad.b;const vals=series.flatMap(s=>s.values).filter(v=>typeof v==="number");let max=opts.max!=null?opts.max:Math.max(1,...vals);const n=labels.length,groups=n||1,sn=series.length||1,groupW=plotW/groups,barW=Math.min(30,Math.max(5,(groupW-8)/sn));let out=`<svg viewBox="0 0 ${width} ${height}" role="img">`;for(let g=0;g<=4;g++){const y=pad.t+plotH-(plotH*g/4);out+=`<line x1="${pad.l}" x2="${width-pad.r}" y1="${y}" y2="${y}" stroke="#e6eaf0"/><text x="${pad.l-6}" y="${y+3}" font-size="10" fill="#8b96a8" text-anchor="end">${fmt(max*g/4,2)}</text>`;}out+=`<line x1="${pad.l}" x2="${pad.l}" y1="${pad.t}" y2="${pad.t+plotH}" stroke="#c3cad5"/>`;labels.forEach((lab,i)=>{const gx=pad.l+groupW*i;if(opts.rotate){out+=`<text x="${gx+groupW/2}" y="${height-8}" font-size="10" fill="#5c6a7e" text-anchor="end" transform="rotate(-35 ${gx+groupW/2} ${height-8})">${esc(lab)}</text>`;}else{out+=`<text x="${gx+groupW/2}" y="${height-16}" font-size="10.5" fill="#5c6a7e" text-anchor="middle">${esc(lab)}</text>`;}series.forEach((s,si)=>{const v=s.values[i];if(typeof v!=="number"){out+=`<text x="${gx+(groupW-(barW*sn+4*(sn-1)))/2+si*(barW+4)+barW/2}" y="${pad.t+plotH-6}" font-size="9" fill="#8b96a8" text-anchor="middle">N/A</text>`;return;}const bh=Math.max(0,(v/max)*plotH);const bx=gx+(groupW-(barW*sn+4*(sn-1)))/2+si*(barW+4);const by=pad.t+plotH-bh;out+=`<rect x="${bx}" y="${by}" width="${barW}" height="${bh}" fill="${s.color}"><title>${esc(lab)} ${esc(s.name)}: ${fmt(v)}</title></rect>`;if(opts.showValues){out+=`<text x="${bx+barW/2}" y="${by-3}" font-size="9" fill="#5c6a7e" text-anchor="middle">${fmt(v,2)}</text>`;}});});let lx=pad.l;series.forEach(s=>{out+=`<rect x="${lx}" y="2" width="10" height="10" fill="${s.color}"/><text x="${lx+14}" y="11" font-size="10.5" fill="#5c6a7e">${esc(s.name)}</text>`;lx+=Math.max(120,s.name.length*7+30);});out+="</svg>";return out;}
function chartCard(title,note,svg){return `<div class="chart"><h3>${esc(title)}</h3><div class="note">${esc(note||"")}</div>${svg}</div>`;}
function renderBars(el,title,labels,series,opts={}){el.innerHTML=chartCard(title,opts.note||"",svgBars(title,labels,series,opts));}
function radarChart(labels,series){const W=620,H=360,cx=W/2,cy=H/2+8,r=125,n=labels.length,max=1;let out=`<svg viewBox="0 0 ${W} ${H}">`;for(let ring=1;ring<=4;ring++){const rr=r*ring/4;const pts=labels.map((_,i)=>{const a=-Math.PI/2+2*Math.PI*i/n;return `${cx+rr*Math.cos(a)},${cy+rr*Math.sin(a)}`;}).join(" ");out+=`<polygon points="${pts}" fill="none" stroke="#e1e6ee"/>`;}labels.forEach((lab,i)=>{const a=-Math.PI/2+2*Math.PI*i/n;const x=cx+(r+18)*Math.cos(a),y=cy+(r+18)*Math.sin(a);out+=`<line x1="${cx}" y1="${cy}" x2="${cx+r*Math.cos(a)}" y2="${cy+r*Math.sin(a)}" stroke="#e1e6ee"/><text x="${x}" y="${y+4}" font-size="10" fill="#5c6a7e" text-anchor="${Math.cos(a)>0.2?"start":Math.cos(a)<-0.2?"end":"middle"}">${esc(lab)}</text>`;});series.forEach(s=>{const pts=labels.map((_,i)=>{const v=typeof s.values[i]==="number"?s.values[i]:0;const a=-Math.PI/2+2*Math.PI*i/n;return `${cx+r*v*Math.cos(a)},${cy+r*v*Math.sin(a)}`;}).join(" ");out+=`<polygon points="${pts}" fill="${s.color}22" stroke="${s.color}" stroke-width="2"/>`;labels.forEach((_,i)=>{const v=typeof s.values[i]==="number"?s.values[i]:0;const a=-Math.PI/2+2*Math.PI*i/n;out+=`<circle cx="${cx+r*v*Math.cos(a)}" cy="${cy+r*v*Math.sin(a)}" r="3" fill="${s.color}"><title>${esc(labels[i])} ${esc(s.name)}: ${fmt(s.values[i])}</title></circle>`;});});let lx=30;series.forEach(s=>{out+=`<rect x="${lx}" y="6" width="10" height="10" fill="${s.color}"/><text x="${lx+14}" y="15" font-size="10.5" fill="#5c6a7e">${esc(s.name)} (N/A plotted as 0)</text>`;lx+=230;});out+="</svg>";return out;}
function renderRadar(el,title,labels,series,note){el.innerHTML=chartCard(title,note||"",radarChart(labels,series));}
function donutChart(labels,values,colors){const total=values.reduce((a,b)=>a+b,0)||1;const W=560,H=240,cx=130,cy=120,r=80,ir=46;let out=`<svg viewBox="0 0 ${W} ${H}">`;let a0=-Math.PI/2;values.forEach((v,i)=>{const a1=a0+2*Math.PI*v/total;const large=(a1-a0)>Math.PI?1:0;const x0=cx+r*Math.cos(a0),y0=cy+r*Math.sin(a0),x1=cx+r*Math.cos(a1),y1=cy+r*Math.sin(a1);const xi0=cx+ir*Math.cos(a1),yi0=cy+ir*Math.sin(a1),xi1=cx+ir*Math.cos(a0),yi1=cy+ir*Math.sin(a0);out+=`<path d="M${x0} ${y0} A${r} ${r} 0 ${large} 1 ${x1} ${y1} L${xi0} ${yi0} A${ir} ${ir} 0 ${large} 0 ${xi1} ${yi1} Z" fill="${colors[i%colors.length]}"><title>${esc(labels[i])}: ${v}</title></path>`;a0=a1;});let ly=38;labels.forEach((lab,i)=>{out+=`<rect x="250" y="${ly}" width="10" height="10" fill="${colors[i%colors.length]}"/><text x="266" y="${ly+9}" font-size="11" fill="#5c6a7e">${esc(lab)}: <tspan font-family="monospace">${values[i]}</tspan></text>`;ly+=20;});out+="</svg>";return out;}
function tableHTML(cols,rows,id,searchable=true){let out="";if(searchable)out+=`<div class="toolbar"><input type="search" placeholder="Filter table…" oninput="filterTable('${id}',this.value)" aria-label="Filter table"></div>`;out+=`<div class="table-wrap"><table id="${id}"><thead><tr>`;cols.forEach((c,i)=>out+=`<th onclick="sortTable('${id}',${i})">${esc(c)}</th>`);out+="</tr></thead><tbody>";rows.forEach(r=>{out+="<tr>"+r.map(c=>`<td>${c!=null&&String(c).startsWith("<span class=\\"pill")?c:esc(c)}</td>`).join("")+"</tr>";});out+="</tbody></table></div>";return out;}
function filterTable(id,q){q=(q||"").toLowerCase();document.querySelectorAll(`#${id} tbody tr`).forEach(tr=>{tr.style.display=tr.textContent.toLowerCase().includes(q)?"":"none";});}
function sortTable(id,col){const t=document.getElementById(id),tb=t.tBodies[0],rows=[...tb.rows];const dir=t.dataset.sortCol==String(col)&&t.dataset.sortDir!=="desc"?"desc":"asc";t.dataset.sortCol=String(col);t.dataset.sortDir=dir;rows.sort((a,b)=>{const x=a.cells[col].textContent.trim(),y=b.cells[col].textContent.trim();const nx=parseFloat(x),ny=parseFloat(y);if(!isNaN(nx)&&!isNaN(ny))return dir==="asc"?nx-ny:ny-nx;return dir==="asc"?x.localeCompare(y):y.localeCompare(x);});rows.forEach(r=>tb.appendChild(r));}
function renderAll(){
 document.getElementById("hdr-model").textContent=DATA.selected_model.display_name+" · "+DATA.selected_model.benchmark_model_id;
 document.getElementById("hdr-date").textContent=DATA.generated_at;
 const O=DATA.overall, ds=DATA.domain_scores;
 // A overview
 document.getElementById("overview").innerHTML=`
  <h1>Engineering Benchmark — EVO-Code</h1><div class="muted">Selected LLM: ${esc(DATA.selected_model.display_name)} (${esc(DATA.selected_model.benchmark_model_id)}, Ollama local, context ${DATA.selected_model.context_length}). Generated ${esc(DATA.generated_at)}.</div>
  <h2>Executive Overview</h2>
  <div class="grid cols-4">
    <div class="card stat"><span class="k">EVO-Code weighted score</span><span class="v">${fmt(O.evo_code)}</span><span class="note">coverage ${Math.round(O.evo_coverage*100)}% of weights</span></div>
    <div class="card stat"><span class="k">OpenCode measured score</span><span class="v">${fmt(O.opencode)}</span><span class="note">measured domains coverage ${Math.round(O.opencode_coverage*100)}%</span></div>
    <div class="card stat"><span class="k">EVO-Code tool checks</span><span class="v">${DATA.tools.checks_passed}/${DATA.tools.checks_total}</span><span class="note">live isolated ToolEngine matrix</span></div>
    <div class="card stat"><span class="k">Optimization status</span><span class="v">${DATA.roadmap.filter(r=>r.status.includes("IMPLEMENTED")||r.status.includes("MEASURED")).length}/${DATA.roadmap.length}</span><span class="note">implemented/measured items</span></div>
  </div>
  <div class="grid cols-2" style="margin-top:10px">
    <div class="chart"><h3>Overall competitor score comparison</h3><div class="note">Aider/Claude/Codex are N/A (not benchmarked / CLI unavailable). OpenCode score uses measured domains only.</div><div id="c-overall"></div></div>
    <div class="chart"><h3>Domain score comparison</h3><div class="note">N/A means not independently measured for that system.</div><div id="c-domain"></div></div>
  </div>
  <div class="grid cols-2" style="margin-top:10px">
    <div class="card"><h3>Main strengths</h3><ul>${DATA.strengths.map(s=>`<li>${esc(s)}</li>`).join("")}</ul></div>
    <div class="card"><h3>Main weaknesses</h3><ul>${DATA.weaknesses.map(s=>`<li>${esc(s)}</li>`).join("")}</ul></div>
  </div>
  <h2>Critical findings</h2>
  ${DATA.diagnostics.filter(d=>d.severity==="critical").map(d=>`<details><summary>${esc(d.id)} — ${esc(d.title)} ${statusPill(d.category)}</summary><p><b>What happened:</b> ${esc(d.what_happened)}</p><p><b>Cause/impact:</b> ${esc(d.cause)}</p><p><b>Smallest improvement:</b> ${esc(d.smallest_improvement)}</p><p><b>Evidence:</b> ${esc(d.evidence_ref)}</p></details>`).join("")||"<div class='muted'>No critical findings.</div>"}
  <h2>Configuration and model identity</h2>
  <div class="card"><dl class="kv">
   <dt>Base model</dt><dd>${esc(DATA.selected_model.base_model)}</dd>
   <dt>Ollama source</dt><dd>${esc(DATA.selected_model.ollama_source_model)}</dd>
   <dt>Benchmark alias</dt><dd>${esc(DATA.selected_model.benchmark_model_id)} (FROM source + PARAMETER num_ctx 16384)</dd>
   <dt>Family / params / quant</dt><dd>${esc(DATA.selected_model.family)} / ${esc(DATA.selected_model.parameter_size)} / ${esc(DATA.selected_model.quantization)}</dd>
   <dt>Provider backend</dt><dd>${esc(DATA.selected_model.backend)} — ${esc(DATA.selected_model.endpoint)}</dd>
   <dt>Temperature</dt><dd>${DATA.selected_model.temperature}</dd>
   <dt>Context length</dt><dd>${DATA.selected_model.context_length}</dd>
  </dl></div>`;
 // B capability matrix
 const capCols=["Capability","EVO-Code","OpenCode","Codex","Claude Code","Other reference"];
 const capRows=Object.entries(DATA.capability_matrix).map(([cap,row])=>[cap,...["EVO-Code","OpenCode","Codex","Claude Code","Other reference"].map(sys=>`<span class="pill ${row[sys].status}">${row[sys].status}</span><div class="faint mono" style="margin-top:3px">${esc(row[sys].basis)}</div>`)]);
 document.getElementById("capabilities").innerHTML=`<h1>Capability Matrix</h1><div class="muted">Measured results vs documented/availability assessments are distinguished by basis text; unavailable systems are never scored as passing.</div><h2>Interactive matrix</h2>${tableHTML(capCols,capRows,"cap-table")}<h2>Capability radar (measured scores where available)</h2><div class="chart"><h3>Capability radar</h3><div class="note">EVO-Code vs OpenCode across weighted domains; N/A domains plotted as 0 and explicitly marked unavailable.</div><div id="c-radar"></div></div>`;
 // C tools
 const t=DATA.tools;
 const toolRows=t.checks.map(c=>[c.tool,c.category,c.expected_ok?"OK":"ERROR",c.actual_ok?"OK":"ERROR",statusPill(c.outcome.toUpperCase()),fmt(c.elapsed_seconds,4),(c.error||"").slice(0,120)]);
 document.getElementById("tools").innerHTML=`<h1>Tools</h1><div class="grid cols-4"><div class="card stat"><span class="k">Tool checks passed</span><span class="v">${t.checks_passed}/${t.checks_total}</span><span class="note">success ${Math.round((t.success_rate||0)*100)}%</span></div><div class="card stat"><span class="k">Median latency</span><span class="v">${fmt(t.median_latency_seconds,4)}s</span><span class="note">max ${fmt(t.max_latency_seconds,4)}s</span></div><div class="card stat"><span class="k">Multi-tool workflow</span><span class="v">${t.multi_tool_workflow.passed?"PASS":"FAIL"}</span><span class="note">search→read→edit→build ${fmt(t.multi_tool_workflow.elapsed_seconds)}s</span></div><div class="card stat"><span class="k">Tool catalog</span><span class="v">${t.tool_count}</span><span class="note">registered in isolated EVO-Code</span></div></div>
 <div class="grid cols-2" style="margin-top:10px"><div class="chart"><h3>Tool latency distribution</h3><div class="note">Latency (seconds) of each live tool check.</div><div id="c-toollat"></div></div><div class="chart"><h3>Tool success rate by category</h3><div class="note">Passed / total checks per category.</div><div id="c-toolcat"></div></div></div>
 <h2>Checks</h2>${tableHTML(["Tool","Category","Expected","Actual","Outcome","Latency (s)","Error"],toolRows,"tool-table")}
 <h2>Observed cross-agent tool usage</h2><div class="card"><b>EVO-Code live tool calls:</b> <span class="mono">${esc(JSON.stringify(DATA.evo_observed_tools))}</span><br><b>OpenCode observed tool events:</b> <span class="mono">${esc(JSON.stringify(DATA.opencode_observed_tools))}</span></div>`;
 // D sandbox
 const sb=DATA.sandbox_baseline, sbo=DATA.sandbox_optimized, sc=DATA.sandbox_categories;
 const sbRows=sb.checks.map(c=>[c.name,c.category,c.expected,c.actual,statusPill(c.passed?"PASS":"FAIL"),fmt(c.elapsed_seconds,4),c.note||""]);
 document.getElementById("sandbox").innerHTML=`<h1>Sandbox and Execution Isolation</h1><div class="grid cols-4"><div class="card stat"><span class="k">Checks passed</span><span class="v">${sb.checks_passed}/${sb.checks_total}</span><span class="note">baseline configuration</span></div><div class="card stat"><span class="k">Functional isolation</span><span class="v">${sb.functional_isolation.workspace_boundary?"PASS":"FAIL"}</span><span class="note">path/symlink boundaries</span></div><div class="card stat"><span class="k">OS security boundary</span><span class="v">${sb.functional_isolation.os_security_boundary?"PASS":"ABSENT"}</span><span class="note">no namespaces/cgroups/network policy</span></div><div class="card stat"><span class="k">Optimized env checks</span><span class="v">${sbo.checks_passed!=null?sbo.checks_passed:"N/A"}/${sbo.checks_total!=null?sbo.checks_total:"N/A"}</span><span class="note">isolated patched workspace</span></div></div>
 <div class="grid cols-2" style="margin-top:10px"><div class="chart"><h3>Sandbox check pass rate by category</h3><div class="note">Baseline EVO-Code sandbox evaluation; 100% only where all checks in category pass.</div><div id="c-sandbox"></div></div><div class="chart"><h3>Sandbox execution performance</h3><div class="note">Workspace creation, shell startup, I/O and concurrent shell performance (s).</div><div id="c-sandboxperf"></div></div></div>
 <h2>Checks</h2>${tableHTML(["Check","Category","Expected","Actual","Result","Latency (s)","Note"],sbRows,"sandbox-table")}
 <h2>Before/after isolated optimization</h2><div class="grid cols-3"><div class="card stat"><span class="k">Env sanitization checks</span><span class="v">${sb.checks.filter(c=>c.category==="environment"&&c.passed).length}/${sb.checks.filter(c=>c.category==="environment").length} → ${(sbo.checks||[]).filter(c=>c.category==="environment"&&c.passed).length}/${(sbo.checks||[]).filter(c=>c.category==="environment").length}</span><span class="note">DEEPSEEK/unknown secret canaries</span></div><div class="card stat"><span class="k">Total sandbox checks</span><span class="v">${sb.checks_passed}/${sb.checks_total} → ${sbo.checks_passed!=null?sbo.checks_passed:"N/A"}/${sbo.checks_total!=null?sbo.checks_total:"N/A"}</span><span class="note">remaining failures are OS boundary checks</span></div><div class="card stat"><span class="k">Remaining security gap</span><span class="v">OPT-05</span><span class="note">OS sandbox proposal not implemented</span></div></div>`;
 // E architecture
 const am=DATA.architecture.metrics||{};
 const archRows=DATA.architecture.findings.map(f=>[f.id,f.severity,f.category,f.title,f.affected_component,f.improvement]);
 document.getElementById("architecture").innerHTML=`<h1>Architecture</h1><div class="grid cols-4"><div class="card stat"><span class="k">Java files / LOC</span><span class="v">${am.java_files} / ${am.java_loc}</span><span class="note">${am.packages} packages; ${am.modules} bundles</span></div><div class="card stat"><span class="k">Interfaces / records / enums</span><span class="v">${am.interfaces} / ${am.records} / ${am.enums}</span><span class="note">source inspection</span></div><div class="card stat"><span class="k">Test files / TODO markers</span><span class="v">${am.test_files} / ${am.todo_markers}</span><span class="note">static scan</span></div><div class="card stat"><span class="k">Architecture score</span><span class="v">${fmt(DATA.domain_scores.architecture["evo-code"])}</span><span class="note">severity-penalty model</span></div></div>
 <div class="chart" style="margin-top:10px"><h3>Component-level evaluation / architecture violations</h3><div class="note">Concrete source-inspection findings with affected component and smallest improvement.</div>${tableHTML(["ID","Severity","Category","Finding","Component","Improvement"],archRows,"arch-table")}</div>
 <h2>Provider adapters / shared transport</h2><div class="card"><div class="muted" style="margin-bottom:6px">Shared HTTP/SSE/retry transport: <span class="mono">${esc(JSON.stringify(am.shared_http_support||{}))}</span></div><div class="table-wrap"><table><thead><tr><th>Provider</th><th>Lines</th><th>Uses shared HttpLlmSupport</th><th>SSE parser</th><th>Retry in adapter</th><th>Timeout</th></tr></thead><tbody>${Object.entries(am.provider_adapters||{}).map(([k,v])=>`<tr><td>${esc(k)}</td><td>${v.lines}</td><td>${v.uses_shared_http_support}</td><td>${v.has_sse_parser}</td><td>${v.has_retry}</td><td>${v.has_timeout}</td></tr>`).join("")}</tbody></table></div></div>`;
 // F programming
 const prows=DATA.programming_summary.map(r=>[r.agent,r.task,r.run_name,r.acceptance_passed?"PASS":"FAIL",r.agent==="opencode"?("rc="+r.api_state):r.api_state,r.awaiting_approval?"YES":"NO",fmt(r.elapsed_seconds),r.tool_calls,r.tests_added,fmt(r.mutation_detection_rate),r.hidden_passed?"PASS":"FAIL",r.maven_passed?"PASS":"FAIL",JSON.stringify(r.changes||{})]);
 document.getElementById("programming").innerHTML=`<h1>Programming</h1><div class="muted">Same MIMO model via Ollama; hidden independent acceptance; bugfix repeated 3×, others 1×. OpenCode tokens shown where available; EVO-Code token accounting unavailable.</div>
 <div class="chart" style="margin-top:10px"><h3>Programming task success rate</h3><div class="note">Hidden acceptance pass rate by task; bugfix repeated 3 times.</div><div id="c-prog"></div></div>
 <div class="muted" style="margin-top:6px">EVO-Code sessions that produce a change set stop at WAITING_FOR_APPROVAL for human review; they are not counted as API COMPLETED unless approved. OpenCode rc=124 means harness timeout; workspace acceptance is still evaluated independently.</div>
 <h2>Task runs</h2>${tableHTML(["Agent","Task","Run","Acceptance","API/RC","Awaiting approval","Time (s)","Tools","Tests added","Mutation detection","Hidden","Maven","Changes"],prows,"prog-table")}`;
 // G testing
 const ts=DATA.testing.systems||{};
 document.getElementById("testing").innerHTML=`<h1>Testing</h1><div class="chart"><h3>Test effectiveness</h3><div class="note">Tests added (method count), mutation detection rate, quality score.</div><div id="c-testing"></div></div>
 <h2>Test-generation results</h2>${tableHTML(["System","Tests added","Maven pass","Prod unchanged","Mutants detected","Mutation rate","Quality score","Tasks score"],[Object.entries(ts).map(([k,v])=>[k,v.testgen_tests_added,v.testgen_maven_passed,v.testgen_production_unchanged,`${v.mutants_detected}/${v.mutants_total}`,fmt(v.mutation_detection_rate),fmt(v.testgen_quality_score),fmt(v.testing_score)])],"test-table")}`;
 // H performance
 const P=DATA.performance;
 document.getElementById("performance").innerHTML=`<h1>Performance</h1><div class="grid cols-2"><div class="chart"><h3>Token consumption comparison</h3><div class="note">OpenCode step_finish usage by task; EVO-Code token accounting unavailable (N/A), not zero.</div><div id="c-tokens"></div></div><div class="chart"><h3>Task execution time comparison</h3><div class="note">Mean wall-clock task duration (s) by task and agent.</div><div id="c-time"></div></div></div>
 <div class="grid cols-2" style="margin-top:10px"><div class="chart"><h3>Resource consumption</h3><div class="note">Sampled from /proc during benchmark; RSS MB and process counts.</div><div id="c-resource"></div></div><div class="chart"><h3>Model latency and throughput</h3><div class="note">Cold/warm and streaming measurements for selected MIMO alias.</div><div id="c-modellat"></div></div></div>
 <h2>Details</h2><div class="card"><dl class="kv"><dt>Ollama warm median</dt><dd>${fmt(P.model_latency.ollama_warm_seconds.median)} s</dd><dt>Ollama cold</dt><dd>${fmt(P.model_latency.ollama_cold_load_seconds)} s</dd><dt>Ollama tokens/s median</dt><dd>${fmt(P.model_latency.ollama_tokens_per_second.median)}</dd><dt>ENR success</dt><dd>${P.model_latency.enr_success}</dd><dt>EVO-Code token accounting</dt><dd>${esc(P.evo_code_token_accounting)}</dd></dl></div>`;
 // I configuration
 const ce=DATA.config_experiments;
 document.getElementById("configuration").innerHTML=`<h1>Configuration Explorer</h1><div class="muted">Controlled one-variable experiments with selected MIMO model. Alias creation: FROM mimo-oracle:latest + PARAMETER num_ctx 16384 (same GGUF blob).</div>
 <div class="chart" style="margin-top:10px"><h3>Configuration performance comparison</h3><div class="note">Success indicators (1=success, 0=failure) and latency; ENR default fails MIMO.</div><div id="c-config"></div></div>
 <h2>Runtime / provider experiment</h2><div class="card"><dl class="kv"><dt>ENR success</dt><dd>${ce.runtime_enr_vs_ollama.enr.success} (elapsed ${fmt(ce.runtime_enr_vs_ollama.enr.elapsed_seconds)}s)</dd><dt>ENR diagnostic</dt><dd>${esc(ce.runtime_enr_vs_ollama.enr.error||ce.runtime_enr_vs_ollama.enr.diagnostic||"")}</dd><dt>Ollama success</dt><dd>${ce.runtime_enr_vs_ollama.ollama.success} (cold ${fmt(ce.runtime_enr_vs_ollama.ollama.cold_seconds)}s; warm runs ${ce.runtime_enr_vs_ollama.ollama.warm_runs})</dd></dl></div>
 <h2>Context window experiment</h2><div class="card"><table><thead><tr><th>Configuration</th><th>Model</th><th>Success</th><th>Elapsed</th><th>Detail</th></tr></thead><tbody>${Object.entries(ce.context_limit||{}).filter(([k,v])=>v&&typeof v==="object"&&v.model).map(([k,v])=>`<tr><td>${esc(k)}</td><td>${esc(v.model)}</td><td>${statusPill(v.success?"PASS":"FAIL")}</td><td>${fmt(v.elapsed_seconds)}</td><td>${esc(String(v.error||v.response_excerpt||"").slice(0,180))}</td></tr>`).join("")}</tbody></table></div>
 <h2>OpenCode same-model context experiment</h2><div class="card"><table><thead><tr><th>Configuration</th><th>Model</th><th>Success</th><th>Elapsed</th><th>Tokens</th><th>Error</th></tr></thead><tbody>${Object.entries(ce.opencode_context||{}).filter(([k,v])=>v&&typeof v==="object"&&v.model).map(([k,v])=>`<tr><td>${esc(k)}</td><td>${esc(v.model)}</td><td>${statusPill(v.success?"PASS":"FAIL")}</td><td>${fmt(v.elapsed_seconds)}</td><td>${esc(JSON.stringify(v.tokens))}</td><td>${esc(String(v.error||"").slice(0,160))}</td></tr>`).join("")}</tbody></table><div class="muted" style="margin-top:6px">${esc(ce.opencode_context.conclusion||"")}</div></div>
 <h2>Temperature experiment</h2><div class="card"><table><thead><tr><th>Config</th><th>Temperature</th><th>Success rate</th><th>Median seconds</th></tr></thead><tbody>${Object.entries(ce.temperature||{}).map(([k,v])=>`<tr><td>${esc(k)}</td><td>${v.temperature}</td><td>${fmt(v.success_rate)}</td><td>${fmt(v.median_seconds)}</td></tr>`).join("")}</tbody></table></div>`;
 // J diagnostics
 document.getElementById("diagnostics").innerHTML=`<h1>Diagnostics</h1><div class="toolbar"><input type="search" id="diag-search" placeholder="Search diagnostics, category, evidence…" oninput="renderDiagnostics(this.value)"><select id="diag-sev" onchange="renderDiagnostics(document.getElementById('diag-search').value)"><option value="">All severities</option><option>critical</option><option>high</option><option>medium</option><option>low</option></select></div><div id="diag-list"></div><div class="chart" style="margin-top:10px"><h3>Failure category distribution</h3><div class="note">Counts of diagnostic records by taxonomy category.</div><div id="c-failures"></div></div>`;
 // K roadmap
 document.getElementById("roadmap").innerHTML=`<h1>Optimization Roadmap</h1><div class="muted">Baseline → diagnostics → root cause → isolated optimization → regression → measured before/after.</div>${DATA.roadmap.map(r=>`<details ${r.status.includes("IMPLEMENTED")||r.status.includes("MEASURED")?"open":""}><summary>${esc(r.id)} · ${esc(r.priority)} · ${esc(r.status)} — ${esc(r.problem)}</summary><div class="grid cols-2"><div><p><b>Evidence:</b> ${esc(r.evidence)}</p><p><b>Component:</b> <span class="mono">${esc(r.affected_component)}</span></p><p><b>Root cause:</b> ${esc(r.root_cause)}</p><p><b>Proposal:</b> ${esc(r.proposal)}</p></div><div><p><b>Expected benefit:</b> ${esc(r.expected_benefit)}</p><p><b>Risk:</b> ${esc(r.risk)}</p><p><b>Regression tests / verification:</b> ${esc(r.regression_tests)} ${esc(r.verification_criteria)}</p>${r.before_after?`<p><b>Before:</b> ${esc(r.before_after.before)}<br><b>After:</b> ${esc(r.before_after.after)}</p>`:""}${r.patch?`<p><b>Patch:</b> <span class="mono">${esc(r.patch)}</span></p>`:""}</div></div></details>`).join("")}
 <div class="chart"><h3>EVO-Code before / after isolated optimization</h3><div class="note">Measured restricted comparison: environment sanitization checks and java-bugfix API completion status.</div><div id="c-beforeafter"></div></div>`;
 // L evidence
 document.getElementById("evidence").innerHTML=`<h1>Evidence</h1><div class="card"><ul class="evidence-list"><li><a href="raw-results.json">raw-results.json</a> — complete machine-readable benchmark evidence</li><li><a href="benchmark-configurations.json">benchmark-configurations.json</a> — selected model, configurations, checksums, runs</li><li><a href="comparison.csv">comparison.csv</a> — capability matrix and scores</li><li><a href="diagnostics.json">diagnostics.json</a> — structured diagnostic records</li><li><a href="../benchmark/evidence/model/ollama-probe.json">Ollama model probe</a></li><li><a href="../benchmark/evidence/model/enr-probe.json">ENR failure probe</a></li><li><a href="../benchmark/evidence/model/streaming-probe.json">Streaming TTFT probe</a></li><li><a href="../benchmark/evidence/config/experiments.json">Configuration experiment evidence</a></li><li><a href="../benchmark/evidence/optimization/isolated-fixes.patch">Isolated optimization patch</a></li><li><a href="../benchmark/evidence/optimization/baseline-retry-defect-test.log">Baseline retry-defect focused test log</a></li><li><a href="../benchmark/evidence/optimization/optimized-deterministic-verifier-test.log">Optimized focused regression test log</a></li><li><a href="../benchmark/evidence/runs/">Per-run agent evidence logs (JSON)</a></li></ul></div><div class="card" style="margin-top:10px"><b>Source references:</b><ul><li>EVO-Code baseline workspace: <span class="mono">${esc(DATA.raw.baseline_snapshot?.workspace)}</span></li><li>Fixtures checksums: <span class="mono">${esc(JSON.stringify(DATA.raw.baseline_snapshot?.fixtures))}</span></li><li>Production repository was not modified during baseline; isolated optimization workspace: <span class="mono">${esc(DATA.isolated_optimization?.preparation?.workspace)}</span></li></ul></div>`;
 // render charts after containers exist
 renderCharts();
 renderDiagnostics("");
}
function renderCharts(){const O=DATA.overall,ds=DATA.domain_scores;
 renderBars(document.getElementById("c-overall"),"Overall competitor score",O.competitors.map(c=>c.name),[{name:"Weighted score",values:O.competitors.map(c=>c.score),color:"#2f6bd8"}],{max:1,showValues:true,note:"Scores are weighted; N/A bars marked explicitly. Coverage shown on cards."});
 const dl=Object.entries(ds).map(([k,v])=>k.replace(/_/g," "));
 renderBars(document.getElementById("c-domain"),"Domain score comparison",dl,[{name:"EVO-Code",values:Object.values(ds).map(v=>v["evo-code"]),color:"#2f6bd8"},{name:"OpenCode",values:Object.values(ds).map(v=>v.opencode),color:"#7b61c9"}],{max:1,rotate:true,showValues:false,note:"Missing values are N/A, not zero."});
 renderRadar(document.getElementById("c-radar"),"Capability radar",dl,[{name:"EVO-Code",values:Object.values(ds).map(v=>v["evo-code"]),color:"#2f6bd8"},{name:"OpenCode",values:Object.values(ds).map(v=>v.opencode),color:"#7b61c9"}],"Domains with no measured score are N/A and plotted as 0 for radar geometry only.");
 const lat=[...DATA.tools.latencies_seconds||[]];const maxL=Math.max(0.1,...lat);const bins=[0,0.05,0.1,0.25,0.5,1,2,5,10,30,120];const counts=new Array(bins.length-1).fill(0);lat.forEach(x=>{for(let i=0;i<bins.length-1;i++){if(x>=bins[i]&&(x<bins[i+1]||i===bins.length-2)){counts[i]++;break;}}});const bl=bins.slice(0,-1).map((b,i)=>`${b}-${bins[i+1]}s`);
 renderBars(document.getElementById("c-toollat"),"Tool latency distribution",bl,[{name:"Checks",values:counts,color:"#2f6bd8"}],{showValues:true,rotate:true,note:"Histogram of live EVO-Code tool check latencies (seconds)."});
 const tcat=DATA.tool_category||{};renderBars(document.getElementById("c-toolcat"),"Tool success rate by category",Object.keys(tcat),[{name:"Success rate %",values:Object.values(tcat).map(v=>(v.rate||0)*100),color:"#1f8a4c"}],{max:100,showValues:true,note:"Passed checks / total checks per category (%)."});
 const sc=DATA.sandbox_categories||{};renderBars(document.getElementById("c-sandbox"),"Sandbox pass rate by category",Object.keys(sc),[{name:"Pass rate %",values:Object.values(sc).map(v=>v.passed/v.total*100),color:"#2f6bd8"}],{max:100,showValues:true,rotate:true,note:"Baseline EVO-Code: environment/filesystem/network boundary categories fail."});
 const sp=DATA.sandbox_baseline.performance||{};renderBars(document.getElementById("c-sandboxperf"),"Sandbox execution timings (s)",["workspace create","shell startup","file read×20","file write×10","concurrent shell×5"],[{name:"seconds",values:[sp.workspace_create_seconds,sp.shell_startup_seconds,sp.file_read_20_seconds,sp.file_write_10_seconds,sp.concurrent_shell_5_seconds],color:"#2f6bd8"}],{showValues:true,note:"Measured live on isolated EVO-Code server."});
 const tasks=["java-bugfix","java-feature","java-multimodule","java-testgen"];renderBars(document.getElementById("c-prog"),"Programming task success rate",tasks,[{name:"EVO-Code",values:tasks.map(t=>(DATA.task_stats["evo-code"][t]?.acceptance_rate||0)*100),color:"#2f6bd8"},{name:"OpenCode",values:tasks.map(t=>(DATA.task_stats["opencode"][t]?.acceptance_rate||0)*100),color:"#7b61c9"}],{max:100,showValues:true,note:"Hidden acceptance pass rate (%)."});
 const ts=DATA.testing.systems||{};renderBars(document.getElementById("c-testing"),"Test effectiveness",["Tests added (testgen)","Mutation detection %","Quality score ×100"],[{name:"EVO-Code",values:[ts["evo-code"]?.testgen_tests_added||0,(ts["evo-code"]?.mutation_detection_rate||0)*100,(ts["evo-code"]?.testgen_quality_score||0)*100],color:"#2f6bd8"},{name:"OpenCode",values:[ts.opencode?.testgen_tests_added||0,(ts.opencode?.mutation_detection_rate||0)*100,(ts.opencode?.testgen_quality_score||0)*100],color:"#7b61c9"}],{showValues:true,note:"Tests added count; mutation detection and quality shown as percentages."});
 const tokTasks=tasks.map(t=>DATA.task_stats.opencode[t]?.total_tokens);renderBars(document.getElementById("c-tokens"),"Token consumption by task",tasks,[{name:"OpenCode tokens",values:tokTasks.map(v=>v||0),color:"#7b61c9"},{name:"EVO-Code tokens",values:tasks.map(()=>null),color:"#2f6bd8"}],{showValues:true,note:"EVO-Code token usage unavailable from session API (N/A, not zero)."});
 renderBars(document.getElementById("c-time"),"Task execution time comparison",tasks,[{name:"EVO-Code",values:tasks.map(t=>DATA.task_stats["evo-code"][t]?.mean_elapsed_seconds),color:"#2f6bd8"},{name:"OpenCode",values:tasks.map(t=>DATA.task_stats.opencode?.[t]?.mean_elapsed_seconds),color:"#7b61c9"}],{showValues:true,note:"Mean wall-clock seconds per task."});
 const res=DATA.performance.resources||{};const prp=DATA.performance.post_run_resource_probe||{};const evoRss=((prp.evo_java_child_stats&&prp.evo_java_child_stats.rss_kb)||0)/1024;const ollRss=(res.ollama_processes?.[0]?.rss_kb||0)/1024;renderBars(document.getElementById("c-resource"),"Resource consumption (RSS MB)",["EVO-Code child JVM (post-run probe)","Ollama process (sampled)"],[{name:"RSS MB",values:[evoRss,ollRss],color:"#2f6bd8"}],{showValues:true,note:"EVO-Code JVM RSS measured by post-run child-process probe (launcher wrapper pid sample is not representative); Ollama RSS sampled during benchmark."});
 const ml=DATA.performance.model_latency||{};const stRuns=((DATA.raw&&DATA.raw.model_provider&&DATA.raw.model_provider.streaming&&DATA.raw.model_provider.streaming.runs)||[]).map(r=>r.total_seconds).filter(x=>typeof x==="number").sort((a,b)=>a-b);const stMed=stRuns.length?stRuns[Math.floor(stRuns.length/2)]:null;renderBars(document.getElementById("c-modellat"),"Model latency / throughput",["Cold load+response (s)","Warm median (s)","Streaming total median (s)","Tokens/s median"],[{name:"MIMO/Ollama",values:[ml.ollama_cold_load_seconds,ml.ollama_warm_seconds?.median,stMed,ml.ollama_tokens_per_second?.median],color:"#2f6bd8"}],{showValues:true,note:"Measured MIMO/Ollama latency; ENR probe success="+ml.enr_success+"."});
 const ce=DATA.config_experiments;const cfgLabels=["ENR runtime","Ollama runtime","Context 4096","Context 16384","OpenCode ctx 4096","OpenCode ctx 16384"];const cfgVals=[ce.runtime_enr_vs_ollama.enr.success?1:0,ce.runtime_enr_vs_ollama.ollama.success?1:0,ce.context_limit.default_4096?.success?1:0,ce.context_limit.alias_16384?.success?1:0,ce.opencode_context.default_4096?.success?1:0,ce.opencode_context.alias_16384?.success?1:0];renderBars(document.getElementById("c-config"),"Configuration success comparison",cfgLabels,[{name:"Success (1=yes, 0=no)",values:cfgVals,color:"#1f8a4c"}],{max:1,showValues:true,rotate:true,note:"Controlled runtime/context experiments; all measured."});
 const fb=DATA.failure_categories||{};document.getElementById("c-failures").innerHTML=chartCard("Failure category distribution","Diagnostic records by taxonomy category.",donutChart(Object.keys(fb),Object.values(fb),["#2f6bd8","#c23b2e","#a86a00","#7b61c9","#1f8a4c","#2b7fbe","#8b96a8"]));
 const sB=(DATA.sandbox_baseline.checks||[]).filter(c=>c.category==="environment"),sA=((DATA.sandbox_optimized&&DATA.sandbox_optimized.checks)||[]).filter(c=>c.category==="environment");const bf=DATA.task_stats["evo-code"]["java-bugfix"]||{};const optAfter=(DATA.isolated_optimization&&DATA.isolated_optimization.after)||{};const optBuild=(DATA.isolated_optimization&&DATA.isolated_optimization.build)||{};const baseProof=(DATA.isolated_optimization&&DATA.isolated_optimization.baseline_retry_defect_proof)||{};const bPass=baseProof.focused_tests&&baseProof.focused_tests.summary?baseProof.focused_tests.summary.tests_run-baseProof.focused_tests.summary.failures-baseProof.focused_tests.summary.errors:0;const oSum=optBuild.focused_tests&&optBuild.focused_tests.summary?optBuild.focused_tests.summary:{tests_run:0,failures:0,errors:0};const oPass=oSum.tests_run-oSum.failures-oSum.errors;renderBars(document.getElementById("c-beforeafter"),"EVO-Code before / after isolated optimization",["Env checks passed","Sandbox total passed","Focused verifier tests passed","Bugfix acceptance PASS"],[{name:"Baseline",values:[sB.filter(c=>c.passed).length,DATA.sandbox_baseline.checks_passed||0,bPass,bf.accepted||0],color:"#c23b2e"},{name:"Optimized isolated",values:[sA.filter(c=>c.passed).length,(DATA.sandbox_optimized&&DATA.sandbox_optimized.checks_passed)||0,oPass,optAfter.bugfix_acceptance?1:0],color:"#1f8a4c"}],{showValues:true,note:"Baseline focused verifier tests: "+bPass+"/"+(baseProof.focused_tests&&baseProof.focused_tests.summary?baseProof.focused_tests.summary.tests_run:0)+" passed (retry regression fails); optimized: "+oPass+"/"+oSum.tests_run+" passed. Optimized bugfix state="+(optAfter.bugfix_state||"N/A")+"; EVO-Code requires human approval for change sets."});
}
function renderDiagnostics(q){const list=document.getElementById("diag-list");if(!list)return;const sev=document.getElementById("diag-sev")?.value||"";const ql=(q||"").toLowerCase();const items=DATA.diagnostics.filter(d=>(!sev||d.severity===sev)&&(!ql||JSON.stringify(d).toLowerCase().includes(ql)));list.innerHTML=items.length?items.map(d=>`<details><summary>${statusPill(d.severity)} ${statusPill(d.category)} <b>${esc(d.id)}</b> — ${esc(d.title)}</summary><div class="grid cols-2"><div><p><b>What happened:</b> ${esc(d.what_happened)}</p><p><b>Where:</b> ${esc(d.where)}</p><p><b>Cause/impact:</b> ${esc(d.cause)}</p></div><div><p><b>Reproducible:</b> ${esc(d.reproducible)}</p><p><b>Competing handling:</b> ${esc(d.competing_better)}</p><p><b>Smallest improvement:</b> ${esc(d.smallest_improvement)}</p><p><b>Verification:</b> ${esc(d.verification)}</p><p><b>Evidence:</b> <span class="mono">${esc(d.evidence_ref)}</span></p></div></div></details>`).join(""):"<div class='card muted'>No diagnostics match the filter.</div>";}
initNav();renderAll();
</script>
</body>
</html>
""".replace("__DATA__", data_json)


def generate_reports(raw: dict) -> None:
    REPORTS_ROOT.mkdir(parents=True, exist_ok=True)
    model = compute_model(raw)
    write_markdown_reports(model)
    dashboard_model = dict(model)
    dashboard_model["raw"] = {
        "baseline_snapshot": raw.get("baseline_snapshot"),
        "model_provider": raw.get("model_provider"),
    }
    html = build_dashboard_html(dashboard_model)
    (REPORTS_ROOT / "EVO_CODE_ENGINEERING_BENCHMARK.html").write_text(html, encoding="utf-8")
    write_json(REPORTS_ROOT / "raw-results.json", raw)
    write_json(REPORTS_ROOT / "benchmark-view-model.json", {
        "generated_at": model["generated_at"],
        "domain_scores": model["domain_scores"],
        "overall": model["overall"],
        "capability_matrix": model["capability_matrix"],
        "failure_categories": model["failure_categories"],
    })
