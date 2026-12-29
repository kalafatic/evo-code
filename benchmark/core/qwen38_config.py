"""Qwen3.8 27B Dense primary benchmark configuration (Qwen3.8 benchmark profile)."""
from __future__ import annotations

import os
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
BENCHMARK_ROOT = REPO_ROOT / "benchmark"
REPORTS_ROOT = REPO_ROOT / "reports"
EVIDENCE_ROOT = BENCHMARK_ROOT / "evidence" / "qwen38"
RESULTS_ROOT = BENCHMARK_ROOT / "results"
FIXTURES_ROOT = BENCHMARK_ROOT / "fixtures"
WORK_ROOT = Path(os.environ.get("EVO_QWEN38_BENCH_WORK",
                                "/tmp/opencode/qwen38-bench"))
# Existing shared evaluators read EVO_BENCH_WORK from benchmark.core.config.
os.environ.setdefault("EVO_BENCH_WORK", str(WORK_ROOT))
BASE_WORKSPACE = WORK_ROOT / "workspace-base"
OPTIMIZED_WORKSPACE = WORK_ROOT / "workspace-optimized"

OLLAMA_URL = os.environ.get("EVO_BENCH_OLLAMA_URL", "http://127.0.0.1:11434")
ENR_URL = os.environ.get("EVO_QWEN38_ENR_URL", "http://127.0.0.1:28791")
LLAMA_URL = os.environ.get("EVO_QWEN38_LLAMA_URL", "http://127.0.0.1:28910")
LLAMA_BIN = "/tmp/opencode/llama-cuda-build/bin/llama-server"
LLAMA_LD = "/tmp/opencode/cuda13/nvidia/cu13/lib"
ENR_CP_FILE = Path("/tmp/opencode/qwen38_cp_full.txt")

MODEL_BLOB = ("/usr/share/ollama/.ollama/models/blobs/"
              "sha256-f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d")
MODEL_SHA256 = "f5f1dd8920d417aac2718b0bda3403da274301efdd6760b4f0f4b864ff2ad57d"

MODEL = {
    "display_name": "Qwen3.8 27B Dense (Qwen3.8-27B Q4_K_M)",
    "base_model": "qwen3.8:latest",
    "ollama_source_model": "qwen3.8:latest",
    "benchmark_model_id": "qwen3.8-bench-32k:latest",
    "artifact_path": MODEL_BLOB,
    "sha256": MODEL_SHA256,
    "size_bytes": 16810714464,
    "architecture": "qwen35",
    "parameter_count": 27320697856,
    "parameter_size": "27.3B",
    "quantization": "Q4_K_M",
    "context_length": 32768,
    "native_context_length": 262144,
    "max_output_tokens": 4096,
    "temperature": 0.2,
    "top_p": 0.95,
    "top_k": 20,
    "reasoning": "default (medium, model default; not disabled)",
    "provider": "ollama",
    "backend": "Ollama 0.40.16 (llamacpp runner)",
    "endpoint": OLLAMA_URL,
    "benchmark_alias_definition": (
        "FROM qwen3.8:latest; PARAMETER num_ctx 32768; PARAMETER temperature 0.2; "
        "all other defaults inherited (same model layer sha256-f5f1dd89...)"),
}

SELECTED_MODEL = MODEL  # adapters that import SELECTED_MODEL use the Qwen3.8 profile
QWEN38 = MODEL

OPENCODE_BIN = os.environ.get("OPENCODE_BIN", "/home/petr/.opencode/bin/opencode")
OPENCODE_HOME = WORK_ROOT / "opencode-home"
OPENCODE_CONFIG_HOME = OPENCODE_HOME / ".config"
AIDER_BIN = "/home/petr/.local/bin/aider"
OPENCODE_CONFIG = OPENCODE_CONFIG_HOME / "opencode" / "opencode.jsonc"
OPENCODE_MODEL = "qwen3.8-bench-32k:latest"

JAVA_HOME = "/usr/lib/jvm/java-25-openjdk-amd64"
MVN = "/home/petr/.m2/wrapper/dists/apache-maven-3.9.12/6068d197/bin/mvn"
EVO_PRODUCT_REL = Path(
    "product/eu.kalafatic.evocode.product/target/products/"
    "eu.kalafatic.evocode.server.headless/linux/gtk/x86_64/evo-code-headless")

SCENARIO_FILE = BENCHMARK_ROOT / "scenarios" / "qwen38-scenarios.json"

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


def save_qwen_evidence(relative_path: str, content) -> str:
    """Writes benchmark evidence under benchmark/evidence/qwen38 (never legacy MIMO dir)."""
    from benchmark.core.evidence import write_json
    path = EVIDENCE_ROOT / relative_path
    path.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(content, (dict, list)):
        write_json(path, content)
    elif isinstance(content, bytes):
        path.write_bytes(content)
    else:
        path.write_text(str(content), encoding="utf-8")
    return str(path)
