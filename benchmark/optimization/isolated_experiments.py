"""Isolated optimization experiment — fixes discovered defects in a copy only."""
from __future__ import annotations

import difflib
import shutil
from pathlib import Path

from benchmark.core.config import (BASE_WORKSPACE, EVIDENCE_ROOT, MVN,
                                   OPTIMIZED_WORKSPACE, java_env)
from benchmark.core.evidence import sha256_file, utc_now
from benchmark.core.process import run_cmd
from benchmark.environments.workspace_manager import copy_workspace

PATCHES = []


def _replace(path: Path, old: str, new: str) -> None:
    text = path.read_text(encoding="utf-8")
    if old not in text:
        raise RuntimeError(f"patch target not found in {path}")
    updated = text.replace(old, new, 1)
    PATCHES.append((path, text, updated))
    path.write_text(updated, encoding="utf-8")


def prepare_optimized_workspace() -> dict:
    if OPTIMIZED_WORKSPACE.exists():
        shutil.rmtree(OPTIMIZED_WORKSPACE)
    copy_workspace(BASE_WORKSPACE, OPTIMIZED_WORKSPACE)
    exec_path = OPTIMIZED_WORKSPACE / (
        "plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/process/ExecutionService.java")
    verifier_path = OPTIMIZED_WORKSPACE / (
        "plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/evaluation/DeterministicVerifier.java")
    test_path = OPTIMIZED_WORKSPACE / (
        "tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/harness/DeterministicVerifierTest.java")

    # Fix 1: sanitize all secret-like environment variables, including DEEPSEEK_API_KEY.
    _replace(exec_path,
             '            "NPM_TOKEN", "NUGET_API_KEY", "GOOGLE_API_KEY", "GOOGLE_APPLICATION_CREDENTIALS");',
             '            "NPM_TOKEN", "NUGET_API_KEY", "GOOGLE_API_KEY", '
             '"GOOGLE_APPLICATION_CREDENTIALS", "DEEPSEEK_API_KEY");\n\n'
             '    private static boolean isSecretEnvironmentKey(String key) {\n'
             '        if (key == null || key.isBlank()) {\n'
             '            return false;\n'
             '        }\n'
             '        if (SANITIZED_ENV_KEYS.contains(key)) {\n'
             '            return true;\n'
             '        }\n'
             '        String upper = key.toUpperCase(java.util.Locale.ROOT);\n'
             '        return upper.endsWith("_API_KEY") || upper.endsWith("_SECRET")\n'
             '                || upper.endsWith("_PASSWORD") || upper.endsWith("_TOKEN")\n'
             '                || upper.endsWith("_CREDENTIALS") || upper.contains("SECRET");\n'
             '    }')
    _replace(exec_path,
             '        for (String key : SANITIZED_ENV_KEYS) {\n'
             '            builder.environment().remove(key);\n'
             '        }',
             '        java.util.List<String> secretKeys = new java.util.ArrayList<>();\n'
             '        for (String key : builder.environment().keySet()) {\n'
             '            if (isSecretEnvironmentKey(key)) {\n'
             '                secretKeys.add(key);\n'
             '            }\n'
             '        }\n'
             '        for (String key : secretKeys) {\n'
             '            builder.environment().remove(key);\n'
             '        }')

    # Fix 2: deterministic verification uses the latest result per (kind, command),
    # so a later successful retry supersedes an earlier failure.
    _replace(verifier_path,
             '        List<BuildResult> results;\n'
             '        try {\n'
             '            results = service.listBySession(sessionId);\n'
             '        } catch (RuntimeException e) {\n'
             '            return Result.inconclusive("build/test evidence unavailable: " + e.getMessage());\n'
             '        }\n'
             '        List<String> evidence = new ArrayList<>();\n'
             '        List<BuildResult> failures = new ArrayList<>();\n'
             '        int successes = 0;\n'
             '        for (BuildResult result : results) {\n'
             '            String line = result.kind() + " " + result.outcome()\n'
             '                    + (result.command() == null ? "" : " (" + result.command() + ")")\n'
             '                    + (result.exitCode() == null ? "" : " exit=" + result.exitCode());\n'
             '            evidence.add(line);\n'
             '            if (result.succeeded()) {\n'
             '                successes++;\n'
             '            } else {\n'
             '                failures.add(result);\n'
             '            }\n'
             '        }',
             '        List<BuildResult> results;\n'
             '        try {\n'
             '            results = service.listBySession(sessionId);\n'
             '        } catch (RuntimeException e) {\n'
             '            return Result.inconclusive("build/test evidence unavailable: " + e.getMessage());\n'
             '        }\n'
             '        // Only the latest execution per (kind, command) is authoritative; an earlier\n'
             '        // failed attempt followed by a successful retry must not fail the task.\n'
             '        java.util.LinkedHashMap<String, BuildResult> latest = new java.util.LinkedHashMap<>();\n'
             '        for (BuildResult result : results) {\n'
             '            String key = result.kind() + "::" + (result.command() == null ? "" : result.command());\n'
             '            latest.remove(key);\n'
             '            latest.put(key, result);\n'
             '        }\n'
             '        List<String> evidence = new ArrayList<>();\n'
             '        List<BuildResult> failures = new ArrayList<>();\n'
             '        int successes = 0;\n'
             '        for (BuildResult result : latest.values()) {\n'
             '            String line = result.kind() + " " + result.outcome()\n'
             '                    + (result.command() == null ? "" : " (" + result.command() + ")")\n'
             '                    + (result.exitCode() == null ? "" : " exit=" + result.exitCode());\n'
             '            evidence.add(line);\n'
             '            if (result.succeeded()) {\n'
             '                successes++;\n'
             '            } else {\n'
             '                failures.add(result);\n'
             '            }\n'
             '        }')

    # Regression test for retry semantics.
    _replace(test_path,
             '    @Test\n    void changesWithoutVerificationAreInconclusiveNotSuccess() {',
             '    @Test\n'
             '    void successfulRetrySupersedesEarlierFailure() {\n'
             '        Store store = new Store();\n'
             '        store.add("s1", BuildResult.KIND_TEST, BuildResult.OUTCOME_FAILED, 1);\n'
             '        store.add("s1", BuildResult.KIND_TEST, BuildResult.OUTCOME_SUCCESS, 0);\n'
             '        var result = new DeterministicVerifier().verify(store, "s1", List.of("change"));\n'
             '        assertEquals(DeterministicVerifier.Outcome.PASS, result.outcome());\n'
             '    }\n\n'
             '    @Test\n    void laterFailureSupersedesEarlierSuccess() {\n'
             '        Store store = new Store();\n'
             '        store.add("s1", BuildResult.KIND_TEST, BuildResult.OUTCOME_SUCCESS, 0);\n'
             '        store.add("s1", BuildResult.KIND_TEST, BuildResult.OUTCOME_FAILED, 1);\n'
             '        var result = new DeterministicVerifier().verify(store, "s1", List.of("change"));\n'
             '        assertEquals(DeterministicVerifier.Outcome.FAIL, result.outcome());\n'
             '    }\n\n'
             '    @Test\n    void changesWithoutVerificationAreInconclusiveNotSuccess() {')

    diff_text = ""
    for path, before, after in PATCHES:
        rel = path.relative_to(OPTIMIZED_WORKSPACE)
        diff_text += "".join(difflib.unified_diff(
            before.splitlines(True), after.splitlines(True),
            fromfile=f"baseline/{rel}", tofile=f"optimized/{rel}"))
    patch_path = EVIDENCE_ROOT / "optimization" / "isolated-fixes.patch"
    patch_path.parent.mkdir(parents=True, exist_ok=True)
    patch_path.write_text(diff_text, encoding="utf-8")
    return {
        "workspace": str(OPTIMIZED_WORKSPACE),
        "patch": str(patch_path.relative_to(EVIDENCE_ROOT.parent)),
        "patched_files": [str(p.relative_to(OPTIMIZED_WORKSPACE)) for p, _, _ in PATCHES],
        "patch_sha256": sha256_file(patch_path),
        "prepared_at": utc_now(),
    }


def _parse_focused_test_output(text: str) -> dict:
    import re
    summary = None
    failures = []
    for line in text.splitlines():
        m = re.search(r"Tests run: (\d+), Failures: (\d+), Errors: (\d+), Skipped: (\d+)", line)
        if m:
            summary = {"tests_run": int(m.group(1)), "failures": int(m.group(2)),
                       "errors": int(m.group(3)), "skipped": int(m.group(4))}
        if "DeterministicVerifierTest." in line and "FAILURE!" in line:
            failures.append(line.strip()[:200])
    return {"summary": summary, "failures": failures}


def build_optimized() -> dict:
    log_path = OPTIMIZED_WORKSPACE.parent / "build-optimized.log"
    result = run_cmd([MVN, "-B", "clean", "verify",
                      "-Dtest=DeterministicVerifierTest", "-DfailIfNoTests=false"],
                     cwd=OPTIMIZED_WORKSPACE, timeout=600, env=java_env())
    output = result["stdout"] + "\n" + result["stderr"]
    log_path.write_text(output, encoding="utf-8")
    product = OPTIMIZED_WORKSPACE / (
        "product/eu.kalafatic.evocode.product/target/products/"
        "eu.kalafatic.evocode.server.headless/linux/gtk/x86_64/evo-code-headless")
    parsed = _parse_focused_test_output(output)
    test_log = EVIDENCE_ROOT / "optimization" / "optimized-deterministic-verifier-test.log"
    test_log.parent.mkdir(parents=True, exist_ok=True)
    test_log.write_text(output, encoding="utf-8")
    return {
        "success": result["returncode"] == 0 and product.exists(),
        "returncode": result["returncode"],
        "elapsed_seconds": result["elapsed_seconds"],
        "log": str(log_path),
        "test_log": str(test_log.relative_to(EVIDENCE_ROOT.parent)),
        "focused_tests": parsed,
        "product": str(product),
    }


def prove_baseline_retry_defect() -> dict:
    """Runs the new retry regression tests against the unmodified baseline code.

    Only the test source is temporarily copied; it is restored byte-for-byte
    afterwards so the baseline workspace remains unmodified.
    """
    test_rel = Path(
        "tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/harness/DeterministicVerifierTest.java")
    baseline_test = BASE_WORKSPACE / test_rel
    optimized_test = OPTIMIZED_WORKSPACE / test_rel
    original = baseline_test.read_bytes()
    result_payload = None
    try:
        baseline_test.write_bytes(optimized_test.read_bytes())
        result = run_cmd([MVN, "-B", "verify",
                          "-Dtest=DeterministicVerifierTest", "-DfailIfNoTests=false"],
                         cwd=BASE_WORKSPACE, timeout=600, env=java_env())
        output = result["stdout"] + "\n" + result["stderr"]
        log = EVIDENCE_ROOT / "optimization" / "baseline-retry-defect-test.log"
        log.parent.mkdir(parents=True, exist_ok=True)
        log.write_text(output, encoding="utf-8")
        parsed = _parse_focused_test_output(output)
        result_payload = {
            "exit_code": result["returncode"],
            "elapsed_seconds": result["elapsed_seconds"],
            "log": str(log.relative_to(EVIDENCE_ROOT.parent)),
            "focused_tests": parsed,
            "expected_failure_observed": (
                result["returncode"] != 0
                and any("successfulRetrySupersedesEarlierFailure" in f
                        for f in parsed["failures"])),
        }
    finally:
        baseline_test.write_bytes(original)
    restored = baseline_test.read_bytes() == original
    result_payload["baseline_test_source_restored"] = restored
    if not restored:
        raise RuntimeError("baseline test source was not restored byte-for-byte")
    return result_payload
