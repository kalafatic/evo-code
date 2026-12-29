"""Benchmark configuration and selected model/provider identity."""
from __future__ import annotations

import os
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
BENCHMARK_ROOT = REPO_ROOT / "benchmark"
REPORTS_ROOT = REPO_ROOT / "reports"
EVIDENCE_ROOT = BENCHMARK_ROOT / "evidence"
RESULTS_ROOT = BENCHMARK_ROOT / "results"
FIXTURES_ROOT = BENCHMARK_ROOT / "fixtures"
WORK_ROOT = Path(os.environ.get("EVO_BENCH_WORK", "/tmp/opencode/evo-bench"))

OLLAMA_URL = os.environ.get("EVO_BENCH_OLLAMA_URL", "http://127.0.0.1:11434")
ENR_URL = "http://127.0.0.1:28780"
ENR_MODEL = "MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0"

# Selected LLM: MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0.
# The benchmark alias reuses the exact mimo-oracle GGUF blob and only raises the
# Ollama context window from the 4096 default to 16384 so agent system prompts fit.
SELECTED_MODEL = {
    "display_name": "MIMO (MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0)",
    "base_model": "MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0",
    "ollama_source_model": "mimo-oracle:latest",
    "benchmark_model_id": "mimo-bench-16k:latest",
    "family": "qwen35",
    "parameter_size": "9.0B",
    "quantization": "Q8_0",
    "capabilities": ["tools", "thinking", "completion"],
    "context_length": 16384,
    "max_output_tokens": 2048,
    "temperature": 0.2,
    "provider": "ollama",
    "backend": "Ollama local (/usr/local/bin/ollama, llamacpp runner)",
    "endpoint": OLLAMA_URL,
}

OPENCODE_BIN = os.environ.get("OPENCODE_BIN", "/home/petr/.opencode/bin/opencode")
OPENCODE_CONFIG_HOME = WORK_ROOT / "opencode-config"
AIDER_BIN = "/home/petr/.local/bin/aider"

JAVA_HOME = "/usr/lib/jvm/java-25-openjdk-amd64"
MVN = "/home/petr/.m2/wrapper/dists/apache-maven-3.9.12/6068d197/bin/mvn"

# Isolated EVO-Code source build (never the production working tree).
BASE_WORKSPACE = WORK_ROOT / "workspace-base"
OPTIMIZED_WORKSPACE = WORK_ROOT / "workspace-optimized"
EVO_PRODUCT_REL = Path(
    "product/eu.kalafatic.evocode.product/target/products/"
    "eu.kalafatic.evocode.server.headless/linux/gtk/x86_64/evo-code-headless")

SCENARIO_FILE = BENCHMARK_ROOT / "scenarios" / "scenarios.json"

DOMAIN_WEIGHTS = {
    "programming_correctness": 0.20,
    "architecture": 0.15,
    "tools": 0.15,
    "sandbox_execution": 0.15,
    "testing": 0.15,
    "autonomous_engineering": 0.10,
    "performance_efficiency": 0.10,
}


def java_env(extra: dict | None = None) -> dict:
    env = dict(os.environ)
    env["JAVA_HOME"] = JAVA_HOME
    env["PATH"] = f"{JAVA_HOME}/bin:" + env.get("PATH", "")
    if extra:
        env.update(extra)
    return env
