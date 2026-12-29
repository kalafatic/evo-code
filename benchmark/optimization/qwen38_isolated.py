#!/usr/bin/env python3
"""Isolated EVO-Code source optimization for Qwen3.8 context configuration.

Never modifies the production repository. Copies the isolated baseline workspace to
workspace-optimized, applies a targeted OllamaProvider change, builds/tests it, and
measures before/after context handling using model qwen3.8:latest with runtime
configuration num_ctx=8192.
"""
from __future__ import annotations

import argparse
import difflib
import json
import os
import shutil
import subprocess
import time
import urllib.request
from pathlib import Path

from benchmark.core.qwen38_config import (BASE_WORKSPACE, EVIDENCE_ROOT, JAVA_HOME,
                                          MVN, OLLAMA_URL, OPTIMIZED_WORKSPACE,
                                          RESULTS_ROOT, WORK_ROOT, java_env)
from benchmark.core.evidence import read_json, utc_now, write_json
from benchmark.adapters.evo_code import EvoCodeServer
from benchmark.run_qwen38_benchmark import free_port, product_path

PROVIDER_REL = Path("plugins/eu.kalafatic.evocode.config/src/eu/kalafatic/evocode/config/provider/OllamaProvider.java")
TEST_REL = Path("tests/eu.kalafatic.evocode.tests/src/eu/kalafatic/evocode/tests/config/OllamaProviderContextConfigTest.java")
EVAL_REL = Path("plugins/eu.kalafatic.evocode.harness/src/eu/kalafatic/evocode/harness/evaluation/EvaluationEngine.java")
PATCH_PATH = EVIDENCE_ROOT / "optimization" / "isolated-fixes.patch"
BEFORE_AFTER_PATH = EVIDENCE_ROOT / "optimization" / "measured-before-after.json"
RAW = RESULTS_ROOT / "qwen38-results.partial.json"


def prepare_workspace(reset: bool = False) -> dict:
    if reset and OPTIMIZED_WORKSPACE.exists():
        shutil.rmtree(OPTIMIZED_WORKSPACE)
    if not OPTIMIZED_WORKSPACE.exists():
        print("[opt] copying isolated baseline workspace ->", OPTIMIZED_WORKSPACE)
        OPTIMIZED_WORKSPACE.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run(["rsync", "-a", str(BASE_WORKSPACE) + "/", str(OPTIMIZED_WORKSPACE) + "/"],
                       check=True)
    return {"workspace": str(OPTIMIZED_WORKSPACE),
            "copied_from": str(BASE_WORKSPACE)}


def apply_patch() -> dict:
    baseline_file = BASE_WORKSPACE / PROVIDER_REL
    target_file = OPTIMIZED_WORKSPACE / PROVIDER_REL
    original = baseline_file.read_text(encoding="utf-8")
    s = original
    # 1) configuredContextLength helper + applyRequestOptions after writeValue method? add before writeValue.
    marker = "    private ObjectNode writeValue(ChatRequest request) {"
    helper = '''    /**
     * Explicit context window override from runtime configuration. Supports
     * num_ctx/numCtx/contextLength/context keys (case/underscore-insensitive).
     * Returns empty when not configured so default behavior remains unchanged.
     */
    private java.util.OptionalInt configuredContextLength() {
        for (java.util.Map.Entry<String, String> entry : configuration.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null
                    || entry.getValue().isBlank()) {
                continue;
            }
            String key = entry.getKey().strip().toLowerCase(java.util.Locale.ROOT)
                    .replace("_", "");
            if (!key.equals("numctx") && !key.equals("contextlength")
                    && !key.equals("context")) {
                continue;
            }
            try {
                int parsed = Integer.parseInt(entry.getValue().strip());
                if (parsed > 0) {
                    return java.util.OptionalInt.of(parsed);
                }
            } catch (NumberFormatException ignored) {
                // invalid configured value: ignore and fall back to model metadata
            }
        }
        return java.util.OptionalInt.empty();
    }

    /** Applies common chat options, including an explicitly configured num_ctx. */
    private void applyRequestOptions(ObjectNode options, ChatRequest request) {
        if (request.temperature() > 0) {
            options.put("temperature", request.temperature());
        }
        if (request.maxTokens() > 0) {
            options.put("num_predict", request.maxTokens());
        }
        java.util.OptionalInt configuredContext = configuredContextLength();
        if (configuredContext.isPresent()) {
            options.put("num_ctx", configuredContext.getAsInt());
        }
    }

'''
    assert marker in s
    s = s.replace(marker, helper + marker, 1)
    # 2) effectiveContextLength precedence for configured context
    old_eff = '''    private long effectiveContextLength(String modelName, long fallback) {
        try {'''
    new_eff = '''    private long effectiveContextLength(String modelName, long fallback) {
        java.util.OptionalInt configuredContext = configuredContextLength();
        if (configuredContext.isPresent()) {
            return configuredContext.getAsInt();
        }
        try {'''
    assert old_eff in s
    s = s.replace(old_eff, new_eff, 1)
    # 3) complete() options block
    old_complete = '''        ObjectNode options = body.putObject("options");
        if (request.temperature() > 0) {
            options.put("temperature", request.temperature());
        }
        if (request.maxTokens() > 0) {
            options.put("num_predict", request.maxTokens());
        }
        JsonNode response = http.postJson(baseUrl + "/api/chat", http.write(body), timeout);'''
    new_complete = '''        ObjectNode options = body.putObject("options");
        applyRequestOptions(options, request);
        JsonNode response = http.postJson(baseUrl + "/api/chat", http.write(body), timeout);'''
    assert old_complete in s
    s = s.replace(old_complete, new_complete, 1)
    # 4) stream() options block
    old_stream = '''        ObjectNode options = body.putObject("options");
        if (request.temperature() > 0) {
            options.put("temperature", request.temperature());
        }
        if (request.maxTokens() > 0) {
            options.put("num_predict", request.maxTokens());
        }
        StringBuilder content = new StringBuilder();'''
    new_stream = '''        ObjectNode options = body.putObject("options");
        applyRequestOptions(options, request);
        StringBuilder content = new StringBuilder();'''
    assert old_stream in s
    s = s.replace(old_stream, new_stream, 1)
    target_file.write_text(s, encoding="utf-8")

    test_file = OPTIMIZED_WORKSPACE / TEST_REL
    test_file.write_text('''package eu.kalafatic.evocode.tests.config;

import eu.kalafatic.evocode.config.provider.ChatMessage;
import eu.kalafatic.evocode.config.provider.ChatRequest;
import eu.kalafatic.evocode.config.provider.OllamaProvider;
import eu.kalafatic.evocode.config.runtime.StreamListener;
import eu.kalafatic.evocode.config.runtime.StreamResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Regression coverage for explicit num_ctx configuration (Qwen3.8 benchmark fix). */
class OllamaProviderContextConfigTest {
    private MockHttpServer mock;
    private OllamaProvider provider;

    @BeforeEach
    void setUp() throws IOException {
        mock = MockHttpServer.start();
        provider = new OllamaProvider("ollama", "Ollama Test", mock.baseUrl(),
                Duration.ofSeconds(5));
    }

    @AfterEach
    void tearDown() {
        mock.close();
    }

    @Test
    void configuredNumCtxDrivesEffectiveContextAndChatOptions() throws Exception {
        mock.on("GET", "/api/tags", exchange -> mock.respond(exchange, 200,
                "{\\"models\\":[{\\"name\\":\\"qwen3.8:latest\\",\\"size\\":1,"
                        + "\\"details\\":{\\"family\\":\\"qwen35\\",\\"context_length\\":262144}}]}"));
        mock.on("POST", "/api/show", exchange -> mock.respond(exchange, 200,
                "{\\"parameters\\":\\"\\",\\"model_info\\":{\\"qwen35.context_length\\":262144}}"));
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\\"message\\":{\\"role\\":\\"assistant\\",\\"content\\":\\"ok\\"},"
                        + "\\"done\\":true,\\"done_reason\\":\\"stop\\","
                        + "\\"prompt_eval_count\\":2,\\"eval_count\\":1}"));
        provider.updateConfiguration(Map.of("num_ctx", "8192"));
        var models = provider.listModels();
        assertEquals(1, models.size());
        assertEquals(8192, models.get(0).contextWindowTokens(),
                "configured num_ctx must be the effective context window");

        provider.complete(new ChatRequest("qwen3.8:latest",
                List.of(ChatMessage.user("hi")), 0.2, 32));
        boolean blockingHasCtx = mock.requests().stream().anyMatch(r ->
                r.path().equals("/api/chat") && r.body().contains("\\"stream\\":false")
                        && r.body().contains("\\"num_ctx\\":8192"));
        assertTrue(blockingHasCtx, "blocking chat request must include configured num_ctx");

        CountDownLatch latch = new CountDownLatch(1);
        provider.stream(new ChatRequest("qwen3.8:latest",
                List.of(ChatMessage.user("hi")), 0.2, 32), new StreamListener() {
            @Override public void onToken(String token) { }
            @Override public void onComplete(StreamResult streamResult) { latch.countDown(); }
            @Override public void onError(eu.kalafatic.evocode.config.provider.ProviderException e) { latch.countDown(); }
        });
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        boolean streamingHasCtx = mock.requests().stream().anyMatch(r ->
                r.path().equals("/api/chat") && r.body().contains("\\"stream\\":true")
                        && r.body().contains("\\"num_ctx\\":8192"));
        assertTrue(streamingHasCtx, "streaming request must include configured num_ctx");
    }

    @Test
    void unconfiguredBehaviorRemainsUnchanged() throws Exception {
        mock.on("GET", "/api/tags", exchange -> mock.respond(exchange, 200,
                "{\\"models\\":[{\\"name\\":\\"qwen3.8:latest\\",\\"size\\":1,"
                        + "\\"details\\":{\\"family\\":\\"qwen35\\",\\"context_length\\":262144}}]}"));
        mock.on("POST", "/api/show", exchange -> mock.respond(exchange, 200,
                "{\\"parameters\\":\\"\\",\\"model_info\\":{\\"qwen35.context_length\\":262144}}"));
        mock.on("POST", "/api/chat", exchange -> mock.respond(exchange, 200,
                "{\\"message\\":{\\"role\\":\\"assistant\\",\\"content\\":\\"ok\\"},"
                        + "\\"done\\":true,\\"done_reason\\":\\"stop\\","
                        + "\\"prompt_eval_count\\":2,\\"eval_count\\":1}"));
        var models = provider.listModels();
        assertEquals(262144, models.get(0).contextWindowTokens());
        provider.complete(new ChatRequest("qwen3.8:latest",
                List.of(ChatMessage.user("hi")), 0.2, 32));
        assertFalse(mock.requests().stream().anyMatch(r -> r.body().contains("\\"num_ctx\\"")));
    }
}
''', encoding="utf-8")
    # 5) EvaluationEngine: Qwen3.8 chat template requires a user turn; the
    # evaluator previously sent only a system message, causing Ollama to return
    # HTTP 500 "no user query found in messages" and making evaluation inconclusive.
    eval_baseline = BASE_WORKSPACE / EVAL_REL
    eval_target = OPTIMIZED_WORKSPACE / EVAL_REL
    eval_original = eval_baseline.read_text(encoding="utf-8")
    eval_fixed = eval_original.replace(
        """                            List.of(ChatMessage.system(prompt)), 0.2, 2048))""",
        """                            List.of(ChatMessage.system(prompt),
                                    ChatMessage.user("Produce the evaluation verdict now.")),
                            0.2, 2048))""")
    if eval_fixed == eval_original:
        raise RuntimeError("EvaluationEngine patch location not found")
    eval_target.write_text(eval_fixed, encoding="utf-8")

    # Unified diff evidence
    diff = list(difflib.unified_diff(
        original.splitlines(True), s.splitlines(True),
        fromfile="a/" + str(PROVIDER_REL), tofile="b/" + str(PROVIDER_REL)))
    test_diff = list(difflib.unified_diff(
        [], test_file.read_text(encoding="utf-8").splitlines(True),
        fromfile="/dev/null", tofile="b/" + str(TEST_REL)))
    eval_diff = list(difflib.unified_diff(
        eval_original.splitlines(True), eval_fixed.splitlines(True),
        fromfile="a/" + str(EVAL_REL), tofile="b/" + str(EVAL_REL)))
    PATCH_PATH.parent.mkdir(parents=True, exist_ok=True)
    PATCH_PATH.write_text("".join(diff + test_diff + eval_diff), encoding="utf-8")
    return {
        "workspace": str(OPTIMIZED_WORKSPACE),
        "changed_files": [str(PROVIDER_REL), str(TEST_REL), str(EVAL_REL)],
        "patch": str(PATCH_PATH),
        "patch_lines": len(diff) + len(test_diff) + len(eval_diff),
    }


def _run(cmd, cwd, timeout=900, env=None):
    t0 = time.perf_counter()
    res = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                         text=True, timeout=timeout, env=env or java_env())
    return {"returncode": res.returncode, "elapsed_seconds": round(time.perf_counter() - t0, 2),
            "output": res.stdout}


def build_optimized() -> dict:
    print("[opt] building optimized product")
    res = _run([MVN, "-B", "-DskipTests", "package"], OPTIMIZED_WORKSPACE, timeout=900)
    log = EVIDENCE_ROOT / "optimization" / "build-optimized.log"
    log.parent.mkdir(parents=True, exist_ok=True)
    log.write_text(res["output"], encoding="utf-8")
    product = product_path(OPTIMIZED_WORKSPACE)
    return {"success": res["returncode"] == 0 and product.exists(),
            "returncode": res["returncode"], "elapsed_seconds": res["elapsed_seconds"],
            "product": str(product), "log": str(log)}


def run_regression_tests() -> dict:
    print("[opt] running focused regression tests in isolated optimized workspace")
    tests = "OllamaProviderTest,OllamaProviderContextConfigTest,ProviderStreamingTest,ContextBudgetTest,ContextEnginePromptTest"
    res = _run([MVN, "-B", "verify", "-DfailIfNoTests=false", f"-Dtest={tests}"],
               OPTIMIZED_WORKSPACE, timeout=900)
    log = EVIDENCE_ROOT / "optimization" / "focused-tests.log"
    log.write_text(res["output"], encoding="utf-8")
    import re
    summaries = re.findall(r"Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)",
                           res["output"])
    last = summaries[-1] if summaries else None
    summary = None
    if last:
        summary = {"tests_run": int(last[0]), "failures": int(last[1]),
                   "errors": int(last[2]), "skipped": int(last[3])}
    return {"success": res["returncode"] == 0,
            "returncode": res["returncode"], "elapsed_seconds": res["elapsed_seconds"],
            "summary": summary, "log": str(log)}


def _unload_ollama():
    for model in ("qwen3.8:latest", "qwen3.8-bench-32k:latest"):
        try:
            req = urllib.request.Request(OLLAMA_URL + "/api/generate",
                                         data=json.dumps({"model": model, "keep_alive": 0}).encode(),
                                         headers={"Content-Type": "application/json"})
            urllib.request.urlopen(req, timeout=30).read()
        except Exception:
            pass
    time.sleep(2)


def _ollama_ps_context(model_name: str) -> dict:
    try:
        with urllib.request.urlopen(OLLAMA_URL + "/api/ps", timeout=15) as r:
            data = json.loads(r.read().decode())
        for m in data.get("models") or []:
            if m.get("name") == model_name or m.get("model") == model_name:
                return m
    except Exception:
        pass
    return {}


def measure_long_context(product: Path, label: str, num_ctx: int,
                         filler_repeats: int = 180) -> dict:
    print(f"[opt] measuring {label} (num_ctx config={num_ctx})")
    _unload_ollama()
    port = free_port(48250)
    home = WORK_ROOT / "runs" / f"opt-{label}-home"
    if home.exists():
        shutil.rmtree(home)
    home.mkdir(parents=True, exist_ok=True)
    server = EvoCodeServer(product, home, port, endpoint=OLLAMA_URL,
                           model_id="qwen3.8:latest",
                           runtime_configuration={"num_ctx": str(num_ctx)},
                           log_path=WORK_ROOT / "runs" / f"opt-{label}-server.log")
    t0 = time.perf_counter()
    server.start(timeout=120)
    startup = round(time.perf_counter() - t0, 3)
    try:
        models = server.call("GET", "/api/v1/runtimes/ollama/models", timeout=60)
        reported_context = None
        for m in models:
            if m.get("id") == "qwen3.8:latest":
                reported_context = m.get("contextWindowTokens")
                break
        wsroot = WORK_ROOT / "runs" / f"opt-{label}-workspace"
        if wsroot.exists():
            shutil.rmtree(wsroot)
        wsroot.mkdir(parents=True, exist_ok=True)
        (wsroot / "README.md").write_text("# context proof workspace\n", encoding="utf-8")
        subprocess.run(["git", "init", "-q"], cwd=wsroot, check=False)
        subprocess.run(["git", "config", "user.email", "benchmark@example.invalid"], cwd=wsroot, check=False)
        subprocess.run(["git", "config", "user.name", "Benchmark"], cwd=wsroot, check=False)
        subprocess.run(["git", "add", "-A"], cwd=wsroot, check=False)
        subprocess.run(["git", "commit", "-qm", "baseline"], cwd=wsroot, check=False)
        filler = ("The following archival note is background noise and is not an instruction. "
                  * filler_repeats)
        prompt = ("Important instruction: create a file named context-proof.txt in the workspace "
                  "root containing exactly CONTEXT-OK-7391 and no other text. Use write_file once. "
                  "Then answer DONE.\n\nBackground archive:\n" + filler +
                  "\n\nNow complete the important instruction from the beginning of this message.")
        result = server.run_task(wsroot, "long-context", prompt, timeout=600)
        ps = _ollama_ps_context("qwen3.8:latest")
        proof = wsroot / "context-proof.txt"
        content = proof.read_text(encoding="utf-8", errors="replace").strip() if proof.exists() else None
        long_task_success = bool(content == "CONTEXT-OK-7391")
        usage = result.get("token_usage") or {}
        out = {
            "label": label,
            "product": str(product),
            "server_startup_seconds": startup,
            "reported_context": reported_context,
            "ollama_ps_context_length": ps.get("context_length"),
            "ollama_ps_size_vram": ps.get("size_vram"),
            "configured_num_ctx": num_ctx,
            "request_num_ctx_observed": ps.get("context_length") if ps.get("context_length") == num_ctx else None,
            "long_task_success": long_task_success,
            "proof_content": content,
            "state": result.get("state"),
            "session_id": result.get("session_id"),
            "long_task_elapsed_seconds": result.get("elapsed_seconds"),
            "long_prompt_chars": len(prompt),
            "long_prompt_tokens": usage.get("provider_prompt_tokens_max"),
            "estimated_prompt_tokens": usage.get("estimated_prompt_tokens_max"),
            "token_usage": usage,
            "tool_calls": result.get("tool_call_count"),
            "messages_tail": [{"role": m.get("role"), "content": str(m.get("content", ""))[:300]}
                              for m in (result.get("messages") or [])][-6:],
            "evaluation_messages": [str(m.get("content", ""))[:500]
                                    for m in (result.get("messages") or [])
                                    if "evaluation" in str(m.get("content", "")).lower()
                                    or "verification" in str(m.get("content", "")).lower()],
            "evaluation_provider_error_present": any(
                "no user query found in messages" in str(m.get("content", ""))
                or "LLM evaluation unavailable" in str(m.get("content", ""))
                for m in (result.get("messages") or [])),
            "error": result.get("error", ""),
        }
        return out
    finally:
        server.stop()
        _unload_ollama()


def measure_after(product_baseline: Path, product_optimized: Path) -> dict:
    before = measure_long_context(product_baseline, "before", 16384)
    after = measure_long_context(product_optimized, "after", 16384)
    return {"captured_at": utc_now(), "before": before, "after": after,
            "notes": "Model qwen3.8:latest (no num_ctx tag); runtime configuration num_ctx=16384. "
                     "Baseline reports native 262144 context and does not send num_ctx (Ollama loads default context 4096); "
                     "optimized reports 16384 and sends options.num_ctx=16384."}


def measure_evaluation(product: Path, timeout: float = 900.0) -> dict:
    """Runs java-bugfix on the optimized product to verify the EvaluationEngine fix."""
    print("[opt] measuring optimized EvaluationEngine fix via java-bugfix")
    _unload_ollama()
    port = free_port(48280)
    home = WORK_ROOT / "runs" / "opt-eval-home"
    if home.exists():
        shutil.rmtree(home)
    home.mkdir(parents=True, exist_ok=True)
    server = EvoCodeServer(product, home, port, endpoint=OLLAMA_URL,
                           model_id="qwen3.8-bench-32k:latest",
                           log_path=WORK_ROOT / "runs" / "opt-eval-server.log")
    server.start(timeout=120)
    run_name = "qwen38-optimized-evo-java-bugfix-eval"
    from benchmark.evaluators.programming_evaluator import TASKS, run_agent_task
    try:
        result = run_agent_task("evo-code", "java-bugfix", TASKS["java-bugfix"], run_name,
                                evo_server=server, evo_timeout=timeout)
        write_json(EVIDENCE_ROOT / "runs" / (run_name + ".json"), result)
        ao = result.get("agent_output") or {}
        acc = result.get("acceptance") or {}
        msgs = [str(m.get("content", "")) for m in (ao.get("messages") or [])]
        return {
            "run_name": run_name, "acceptance_passed": acc.get("passed", False),
            "hidden_passed": (acc.get("hidden_acceptance") or {}).get("passed"),
            "maven_passed": (acc.get("maven_tests") or {}).get("passed"),
            "state": ao.get("state"), "elapsed_seconds": ao.get("elapsed_seconds"),
            "tool_calls": ao.get("tool_call_count"),
            "evaluation_provider_error_present": any(
                "no user query found in messages" in m or "LLM evaluation unavailable" in m
                for m in msgs),
            "evaluation_messages": [m[:500] for m in msgs
                                    if "evaluation" in m.lower() or "verification" in m.lower()],
            "messages_tail": msgs[-6:],
            "error": result.get("error", ""),
            "evidence": str(EVIDENCE_ROOT / "runs" / (run_name + ".json")),
        }
    finally:
        server.stop()
        _unload_ollama()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--reset", action="store_true")
    ap.add_argument("--only", default="prepare,patch,build,tests,measure,eval")
    args = ap.parse_args()
    stages = [s.strip() for s in args.only.split(",") if s.strip()]
    opt = {}
    if "prepare" in stages:
        opt["preparation"] = prepare_workspace(reset=args.reset)
    if "patch" in stages:
        opt["patch"] = apply_patch()
    if "build" in stages:
        opt["build"] = build_optimized()
    if "tests" in stages:
        opt["regression_tests"] = run_regression_tests()
    if "measure" in stages:
        opt["measurement"] = measure_after(product_path(BASE_WORKSPACE),
                                           product_path(OPTIMIZED_WORKSPACE))
    if "eval" in stages:
        opt["evaluation"] = measure_evaluation(product_path(OPTIMIZED_WORKSPACE))
    # persistent evidence (merge fields across partial stage runs)
    existing = read_json(BEFORE_AFTER_PATH) or {}
    if "measure" in stages:
        existing.update({"captured_at": utc_now(), **(opt.get("measurement") or {})})
    for key, src in (("build", (opt.get("build") or existing.get("build"))),
                     ("regression_tests", (opt.get("regression_tests") or existing.get("regression_tests"))),
                     ("evaluation", (opt.get("evaluation") or existing.get("evaluation")))):
        if src is not None:
            existing[key] = src
    if "patch" in stages:
        existing["patch"] = str(PATCH_PATH)
        existing["changed_files"] = (opt.get("patch") or {}).get("changed_files") or existing.get("changed_files")
        existing["patch_lines"] = (opt.get("patch") or {}).get("patch_lines")
    if "prepare" in stages:
        existing["workspace"] = str(OPTIMIZED_WORKSPACE)
    write_json(BEFORE_AFTER_PATH, existing)
    raw = read_json(RAW) or {}
    raw["isolated_optimization"] = {
        "workspace": str(OPTIMIZED_WORKSPACE),
        "base_workspace": str(BASE_WORKSPACE),
        "changed_files": existing.get("changed_files"),
        "patch": str(PATCH_PATH),
        "build": existing.get("build"),
        "regression_tests": existing.get("regression_tests"),
        "focused_tests": existing.get("regression_tests"),
        "before": existing.get("before"),
        "after": existing.get("after"),
        "evaluation": existing.get("evaluation"),
        "notes": existing.get("notes"),
        "evidence": str(BEFORE_AFTER_PATH),
    }
    if existing.get("before") or existing.get("evaluation"):
        write_json(RAW, raw)
    print(json.dumps({k: v for k, v in raw["isolated_optimization"].items()
                      if k in ("workspace", "changed_files", "build", "regression_tests",
                               "before", "after", "notes")}, indent=2, default=str)[:5000])


if __name__ == "__main__":
    main()
