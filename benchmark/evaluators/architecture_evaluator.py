"""Domain C — evidence-based architecture evaluation of EVO-Code source."""
from __future__ import annotations

import re
from collections import Counter
from pathlib import Path

from benchmark.core.config import REPO_ROOT, BASE_WORKSPACE


def _root() -> Path:
    # Prefer the isolated source copy so baseline measurement never mutates production.
    base = BASE_WORKSPACE / "plugins"
    if base.exists():
        return BASE_WORKSPACE
    return REPO_ROOT


def evaluate_architecture(source_root: Path | None = None) -> dict:
    root = Path(source_root) if source_root else _root()
    plugins = root / "plugins"
    java_files = [p for p in plugins.rglob("*.java")
                  if "/target/" not in str(p) and "/src/" in str(p)]
    loc = 0
    classes = interfaces = records = enums = 0
    todos = test_files = 0
    packages: Counter[str] = Counter()
    class_names: Counter[str] = Counter()
    method_names: Counter[str] = Counter()
    synchronized_count = 0
    for p in java_files:
        try:
            text = p.read_text(encoding="utf-8", errors="replace")
        except Exception:
            continue
        lines = text.splitlines()
        loc += len(lines)
        todos += len(re.findall(r"\b(TODO|FIXME|XXX)\b", text))
        interfaces += len(re.findall(r"\binterface\s+\w+", text))
        records += len(re.findall(r"\brecord\s+\w+", text))
        enums += len(re.findall(r"\benum\s+\w+", text))
        synchronized_count += len(re.findall(r"\bsynchronized\b", text))
        m = re.search(r"^\s*package\s+([\w.]+);", text, re.M)
        if m:
            packages[m.group(1)] += 1
        for cm in re.finditer(r"\b(?:class|record|interface|enum)\s+(\w+)", text):
            class_names[cm.group(1)] += 1
        for mm in re.finditer(r"\b(?:public|private|protected)?\s*(?:static\s+)?"
                              r"(?:final\s+)?[\w<>\[\], ?]+\s+(\w+)\s*\([^;{]*\)\s*(?:throws [^{]+)?\{",
                              text):
            method_names[mm.group(1)] += 1
    test_root = root / "tests"
    if test_root.exists():
        test_files = len([p for p in test_root.rglob("*Test.java") if "/target/" not in str(p)])
    module_count = len([p for p in plugins.iterdir() if p.is_dir()]) if plugins.exists() else 0
    plugin_dirs = sorted(p.name for p in plugins.iterdir() if p.is_dir()) if plugins.exists() else []
    duplicate_class_names = {k: v for k, v in class_names.items()
                             if v > 1 and k not in ("Builder", "Factory", "Main", "Test")}
    duplicate_method_names = {k: v for k, v in method_names.items()
                              if v >= 30 and len(k) > 3}

    # Inspect concrete implementation facts used as diagnostic evidence.
    def file_text(rel: str) -> str:
        p = root / rel
        return p.read_text(encoding="utf-8", errors="replace") if p.exists() else ""

    exec_text = file_text("plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/process/ExecutionService.java")
    verifier_text = file_text("plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/evaluation/DeterministicVerifier.java")
    loop_text = file_text("plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/orchestration/ToolCallingAgentLoop.java")
    context_text = file_text("plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/context/ContextEngine.java")
    provider_texts = {}
    for name in ("OllamaProvider.java", "OpenAiCompatibleProvider.java", "EnrProvider.java",
                 "HttpLlmSupport.java"):
        matches = list((root / "plugins/eu.kalafatic.evocode.config").rglob(name))
        if matches:
            provider_texts[name] = matches[0].read_text(encoding="utf-8", errors="replace")

    sanitized = re.search(r"SANITIZED_ENV_KEYS\s*=\s*Set\.of\((.*?)\);", exec_text, re.S)
    sanitized_keys = re.findall(r'"([A-Z0-9_]+)"', sanitized.group(1)) if sanitized else []
    has_deepseek = "DEEPSEEK_API_KEY" in sanitized_keys
    wildcard_sanitization = bool(re.search(r"endsWith\(|startsWith\(|contains\(\"_KEY", exec_text))
    verifier_any_failure = "if (!failures.isEmpty())" in verifier_text
    max_iterations_match = re.search(r"DEFAULT_MAX_ITERATIONS\s*=\s*(\d+)", loop_text)
    max_iterations = int(max_iterations_match.group(1)) if max_iterations_match else None
    history_cap = re.search(r"MAX_HISTORY_MESSAGES\s*=\s*(\d+)", context_text)
    history_cap = int(history_cap.group(1)) if history_cap else None
    char_bounds = "content.length() > 2000" in context_text
    token_budget = bool(re.search(r"token.*budget|countTokens|tokenizer", context_text, re.I))
    provider_adapters = {}
    shared_http = provider_texts.get("HttpLlmSupport.java", "")
    for n in ("OllamaProvider.java", "OpenAiCompatibleProvider.java", "EnrProvider.java"):
        t = provider_texts.get(n, "")
        provider_adapters[n] = {
            "lines": len(t.splitlines()),
            "uses_shared_http_support": "HttpLlmSupport" in t,
            "has_sse_parser": "data:" in t or "SSE" in t or "stream" in t.lower(),
            "has_timeout": "timeout" in t.lower(),
            "has_retry": bool(re.search(r"retry|attempt", t, re.I)),
        }
    shared_http_metrics = {
        "shared_http_support_present": bool(shared_http),
        "shared_http_support_lines": len(shared_http.splitlines()) if shared_http else 0,
        "shared_http_support_has_retry": bool(re.search(r"retry|MAX_RETRIES|attempt",
                                                        shared_http, re.I)),
    }
    protocol_parser_strict = ("MAX_PROTOCOL_ERRORS" in loop_text
                              and "classifyAction" in loop_text
                              and "MALFORMED_TOOL" in loop_text)
    parser_text = file_text("plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/orchestration/ToolCallParser.java")
    evoCodeApiText = file_text("plugins/eu.kalafatic.evocode.server/src/eu/kalafatic/evocode/server/EvoCodeApi.java")
    sandbox_text = file_text("plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/process/ProcessSandbox.java")
    concurrency_non_atomic = ("sessions.transition" in evoCodeApiText
                              and "withSessionLock" not in evoCodeApiText)
    env_sanitization_fixed = (has_deepseek
                              and ("isSecretEnvironmentKey" in exec_text)
                              and ("SANITIZED_ENV_SUFFIXES" in exec_text
                                   or "endsWith(" in exec_text))
    verifier_retry_fixed = ("latest.values()" in verifier_text
                            or "VerificationKey" in verifier_text)
    context_budget_fixed = ("ContextBudget" in context_text
                            and "fitToBudget" in context_text
                            and "truncateToTokens" in context_text)
    protocol_parser_fixed = ("parseMimoToolCalls" in parser_text
                             and "parseHybridJsonAction" in parser_text
                             and "parseHybridJsonAction" in loop_text)
    os_sandbox_fixed = ("ProcessSandbox" in exec_text
                        and "SandboxLauncher" in sandbox_text
                        and "landlock" in sandbox_text.lower())
    concurrency_fixed = ("withSessionLock" in evoCodeApiText
                         and "withSessionLock" in file_text(
                             "plugins/eu.kalafatic.evocode.persistence/src/eu/kalafatic/evocode/persistence/service/SqliteSessionService.java"))
    fixes = {
        "env_sanitization": env_sanitization_fixed,
        "deterministic_verifier_retry": verifier_retry_fixed,
        "token_aware_context_budget": context_budget_fixed,
        "tolerant_tool_call_protocol": protocol_parser_fixed,
        "os_level_sandbox": os_sandbox_fixed,
        "session_concurrency_lock": concurrency_fixed,
    }

    findings = []
    if not env_sanitization_fixed:
        findings.append({
            "id": "ARCH-01",
            "severity": "critical",
            "category": "SANDBOX_FAILURE",
            "title": "Shell environment sanitization is a fixed deny-list missing DEEPSEEK_API_KEY",
            "evidence": "ExecutionService.SANITIZED_ENV_KEYS=" + ", ".join(sanitized_keys)
                        + f"; DEEPSEEK_API_KEY included={has_deepseek}; wildcard/pattern "
                        + f"sanitization={wildcard_sanitization}. Live sandbox test observed "
                          "canary value leaking to shell tool.",
            "impact": "Secrets present in the server process environment are readable by "
                      "agent shell commands.",
            "affected_component": "plugins/eu.kalafatic.evocode.harness/.../ExecutionService.java",
            "improvement": "Replace static deny-list with deny-list plus suffix/pattern "
                           "filtering (_API_KEY, _TOKEN, _SECRET, _PASSWORD) and explicit "
                           "DEEPSEEK_API_KEY coverage.",
        })
    if not verifier_retry_fixed:
        findings.append({
            "id": "ARCH-02",
            "severity": "high",
            "category": "IMPLEMENTATION_FAILURE",
            "title": "DeterministicVerifier fails a session if any historical build/test run failed",
            "evidence": f"DeterministicVerifier contains `if (!failures.isEmpty())`={verifier_any_failure}; "
                        "it returns FAIL before checking later successful retries. Live java-bugfix "
                        "run: initial test failed, agent fixed source, final test passed, session still ended FAILED.",
            "impact": "Retry-then-success workflows are falsely marked failed and cannot reach COMPLETED.",
            "affected_component": "plugins/eu.kalafatic.evocode.harness/.../DeterministicVerifier.java",
            "improvement": "Evaluate latest verdict per (repository, kind, command) group so a "
                           "later successful verification supersedes an earlier failed attempt.",
        })
    # ARCH-03 remains a runtime/environment compatibility risk independent of source edits:
    # the default configuration still seeds ENR; production ENR process must be current.
    findings.append({
        "id": "ARCH-03",
        "severity": "high",
        "category": "PROVIDER_FAILURE",
        "title": "Default ENR runtime configuration remains a MIMO compatibility risk",
        "evidence": "EVO-Code default runtime seed is ENR at 127.0.0.1:28780. Phase-1 production "
                    "ENR process returned NoClassDefFoundError ai/enr/inference/GatedDeltaNet / "
                    "missing ArchitectureDescriptor$HyperConnectionSpec because the long-running "
                    "process used stale jars. Fresh ENR source/jars in an isolated runtime "
                    "completed MIMO requests via EVO-Code EnrProvider; the production process "
                    "still requires restart/replacement.",
        "impact": "A stale ENR runtime makes the default provider fail for MIMO until restarted "
                  "or switched to Ollama.",
        "affected_component": "runtime configuration / ENR process deployment",
        "improvement": "Run current ENR build/jars and restart the production ENR service; verify "
                       "with EnrProvider live MIMO request before selecting ENR as default.",
    })
    if not context_budget_fixed:
        findings.append({
            "id": "ARCH-04",
            "severity": "medium",
            "category": "CONTEXT_FAILURE",
            "title": "Context management lacks token budgeting/compression and uses char caps",
            "evidence": f"ContextEngine MAX_HISTORY_MESSAGES={history_cap}; fixed 2000-char "
                        f"per-message truncation={char_bounds}; token budget/tokenizer "
                        f"references={token_budget}.",
            "impact": "Context can overflow 9B/16K models or waste budget; truncation can "
                      "remove critical verification evidence.",
            "affected_component": "ContextEngine / ToolCallingAgentLoop",
            "improvement": "Add model-aware token accounting and bounded summarization using "
                           "the selected model context limit.",
        })
    if not protocol_parser_fixed:
        findings.append({
            "id": "ARCH-05",
            "severity": "high",
            "category": "MODEL_FAILURE",
            "title": "Tool-call protocol parser accepts strict JSON only; malformed local-model tool outputs abort sessions",
            "evidence": f"ToolCallingAgentLoop strict action classification "
                        f"(classifyAction={'classifyAction' in loop_text}, "
                        f"MALFORMED_TOOL={'MALFORMED_TOOL' in loop_text}, "
                        f"MAX_PROTOCOL_ERRORS={protocol_parser_strict}); ToolCallParser supports "
                        f"invoke/DSML only (parseMimoToolCalls={'parseMimoToolCalls' in parser_text}, "
                        f"parseHybridJsonAction={'parseHybridJsonAction' in parser_text}). "
                        "Benchmark task runs recorded MIMO XML/hybrid tool calls causing protocol aborts.",
            "impact": "Local models that drift in tool-call formatting fail tasks despite valid "
                      "coding capability; acceptance drops without code change.",
            "affected_component": "ToolCallingAgentLoop / ToolCallParser",
            "improvement": "Add schema-validated tolerant extraction for XML/hybrid tool-call "
                           "encodings with bounded recovery and safe rejection.",
        })
    if not os_sandbox_fixed:
        findings.append({
            "id": "ARCH-06",
            "severity": "medium",
            "category": "SANDBOX_FAILURE",
            "title": "No OS-level sandbox/container boundary for tool execution",
            "evidence": "ExecutionService launches processes directly without an OS-enforced "
                        "filesystem/network sandbox; shell can read outside workspace and open "
                        "network sockets.",
            "impact": "Functional workspace containment only; not a security boundary against "
                      "malicious prompts/code.",
            "affected_component": "ShellTool / ExecutionService",
            "improvement": "Add an OS-enforced sandbox profile with workspace-only write access "
                           "and network denial; distinguish application and OS controls.",
        })
    return {
        "domain": "architecture",
        "metrics": {
            "source_root": str(root),
            "java_files": len(java_files),
            "java_loc": loc,
            "modules": module_count,
            "module_dirs": plugin_dirs,
            "interfaces": interfaces,
            "records": records,
            "enums": enums,
            "test_files": test_files,
            "todo_markers": todos,
            "synchronized_occurrences": synchronized_count,
            "packages": len(packages),
            "duplicate_class_name_candidates": len(duplicate_class_names),
            "high_fanout_method_name_candidates": len(duplicate_method_names),
            "provider_adapters": provider_adapters,
            "shared_http_support": shared_http_metrics,
            "protocol_parser_strict_with_abort": protocol_parser_strict,
            "server_uses_session_transition": concurrency_non_atomic,
            "architecture_fixes": fixes,
            "agent_loop_max_iterations": max_iterations,
            "history_max_messages": history_cap,
            "context_token_budgeting": token_budget,
            "default_sanitized_env_keys": sanitized_keys,
            "deepseek_key_sanitized": has_deepseek,
        },
        "findings": findings,
        "strengths": [
            "Single authoritative ToolEngine with audit/event integration and path containment helper.",
            "Single ExecutionService owning process lifecycle, bounded output capture and tree cancellation.",
            "Clear bundle separation: core/config/repositories/harness/server/ui and manual OSGi service registry.",
            "Existing deterministic verification store and independent evaluation hooks.",
            "Rich Java/JDT/PDE tool catalog (26 registered tools in live server).",
        ],
        "score": round(max(0.0, 1.0 - sum(
            {"critical": 0.20, "high": 0.10, "medium": 0.05, "low": 0.02}.get(f["severity"], 0.05)
            for f in findings)), 3),
        "score_rationale": "Modular OSGi architecture with single-authority services and shared "
                           "provider transport; findings are computed from the inspected source "
                           "state (resolved remediations no longer incur a severity penalty; the "
                           "ENR runtime deployment risk remains).",
    }
