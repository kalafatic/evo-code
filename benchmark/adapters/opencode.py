"""OpenCode adapter: real CLI execution with the same MIMO model/backend."""
from __future__ import annotations

import json
import os
import re
import shutil
import time
from pathlib import Path

from benchmark.core.config import (OPENCODE_BIN, OPENCODE_CONFIG_HOME,
                                   OLLAMA_URL, SELECTED_MODEL)
from benchmark.core.process import run_cmd


def ensure_opencode_config() -> Path:
    cfg_dir = OPENCODE_CONFIG_HOME / "opencode"
    cfg_dir.mkdir(parents=True, exist_ok=True)
    cfg_path = cfg_dir / "opencode.jsonc"
    if cfg_path.exists():
        cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
    else:
        source = Path.home() / ".config/opencode/opencode.jsonc"
        raw = source.read_text(encoding="utf-8")
        raw = re.sub(r"^\s*//.*$", "", raw, flags=re.M)
        cfg = json.loads(raw)
    providers = cfg.setdefault("providers", {})
    ollama = providers.setdefault("ollama", {
        "name": "Ollama Local",
        "package": "@opencode/ai/providers/openai-compatible",
        "settings": {},
        "models": {},
    })
    ollama.setdefault("settings", {})
    ollama["settings"]["baseURL"] = OLLAMA_URL + "/v1"
    ollama["settings"]["timeout"] = 3600000
    ollama["settings"]["headerTimeout"] = 3600000
    ollama["settings"]["chunkTimeout"] = 3600000
    models = ollama.setdefault("models", {})
    common_caps = {
        "tools": True,
        "input": ["text"],
        "output": ["text"],
        "reasoning": {"supported": True},
    }
    # Source model declared with its real Ollama default context (4096) so the
    # controlled context experiment reproduces the real overflow failure.
    models[SELECTED_MODEL["ollama_source_model"]] = {
        "name": "MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0 (Ollama default 4K)",
        "capabilities": common_caps,
        "limit": {"context": 4096, "output": SELECTED_MODEL["max_output_tokens"]},
    }
    models[SELECTED_MODEL["benchmark_model_id"]] = {
        "name": "MIMO MiMo-V2.6-Distill-Qwen-9B-heretic-Q8_0 (benchmark 16K)",
        "capabilities": common_caps,
        "limit": {
            "context": SELECTED_MODEL["context_length"],
            "output": SELECTED_MODEL["max_output_tokens"],
        },
    }
    # Force every OpenCode model reference (top-level default and all agents,
    # including auxiliary agents) onto the benchmark model so reference runs
    # use the identical MIMO backend as EVO-Code and cannot silently load a
    # different Ollama model from the inherited user configuration.
    benchmark_ref = f"ollama/{SELECTED_MODEL['benchmark_model_id']}"
    cfg["model"] = benchmark_ref
    for key in ("agent", "agents"):
        for agent_cfg in (cfg.get(key) or {}).values():
            if isinstance(agent_cfg, dict) and agent_cfg.get("model"):
                agent_cfg["model"] = benchmark_ref
    cfg_path.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
    return OPENCODE_CONFIG_HOME


def run_opencode_task(workdir: Path, prompt: str, timeout: float = 240.0,
                      model_id: str | None = None, evidence_log: Path | None = None,
                      config_home_override: Path | None = None,
                      home_override: Path | None = None) -> dict:
    config_home = config_home_override or ensure_opencode_config()
    model = model_id or SELECTED_MODEL["benchmark_model_id"]
    env = dict(os.environ)
    env["XDG_CONFIG_HOME"] = str(config_home)
    if home_override is not None:
        env["HOME"] = str(home_override)
    env["PWD"] = str(workdir)
    env.pop("OLDPWD", None)
    t0 = time.perf_counter()
    cmd = [
        OPENCODE_BIN, "run", "--standalone", "--auto", "--format", "json",
        "-m", f"ollama/{model}", prompt,
    ]
    res = run_cmd(cmd, cwd=workdir, timeout=timeout, env=env)
    elapsed = round(time.perf_counter() - t0, 3)
    raw = res["stdout"]
    if evidence_log:
        evidence_log.parent.mkdir(parents=True, exist_ok=True)
        evidence_log.write_text(raw + "\n--- STDERR ---\n" + res["stderr"], encoding="utf-8")
    events = []
    for line in raw.splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            events.append(json.loads(line))
        except ValueError:
            pass
    tokens_in = tokens_out = tokens_reasoning = tokens_cache_read = 0
    tool_events = []
    texts = []
    errors = []
    for ev in events:
        etype = ev.get("type")
        part = ev.get("part") or {}
        ptype = part.get("type")
        if etype == "step_finish":
            tok = part.get("tokens") or {}
            tokens_in += int(tok.get("input") or 0)
            tokens_out += int(tok.get("output") or 0)
            tokens_reasoning += int(tok.get("reasoning") or 0)
            tokens_cache_read += int((tok.get("cache") or {}).get("read") or 0)
        if etype == "text" or ptype == "text":
            txt = part.get("text")
            if txt:
                texts.append(txt)
        if etype in ("tool_use", "tool") or ptype in ("tool", "tool_use", "tool-invocation"):
            tool_events.append(part)
        if etype == "error" or ev.get("error"):
            errors.append(ev.get("error"))
    final_text = "\n".join(texts).strip()
    stopped = not res["timed_out"] and res["returncode"] == 0 and not errors
    return {
        "agent": "opencode",
        "model": f"ollama/{model}",
        "xconfig_home": str(config_home),
        "returncode": res["returncode"],
        "timed_out": res["timed_out"],
        "elapsed_seconds": elapsed,
        "error": "; ".join(str(e) for e in errors) if errors else (res["stderr"][-500:] if res["returncode"] != 0 else ""),
        "tokens": {
            "input": tokens_in,
            "cache_read": tokens_cache_read,
            "output": tokens_out,
            "reasoning": tokens_reasoning,
            "total": tokens_in + tokens_cache_read + tokens_out + tokens_reasoning,
        },
        "tool_events": tool_events[:100],
        "tool_event_count": len(tool_events),
        "text": final_text,
        "events_count": len(events),
    }


# ---------------------------------------------------------------------------
# Qwen3.8 primary benchmark configuration (clean stock config, isolated XDG)
# ---------------------------------------------------------------------------
def ensure_qwen38_config() -> Path:
    """Writes a clean stock OpenCode config for the Qwen3.8 benchmark model.

    Unlike the legacy MIMO helper this does not inherit user-defined custom agents:
    the reference system runs its standard/default agent with the same model, same
    Ollama endpoint, 32K context and output limit as the primary comparison.
    """
    from benchmark.core.qwen38_config import (MODEL, OPENCODE_CONFIG_HOME,
                                              OPENCODE_MODEL, OPENCODE_HOME, OLLAMA_URL)
    cfg_dir = Path(OPENCODE_CONFIG_HOME) / "opencode"
    cfg_dir.mkdir(parents=True, exist_ok=True)
    cfg_path = cfg_dir / "opencode.jsonc"
    cfg = {
        "$schema": "https://opencode.ai/config.json",
        "model": f"ollama/{OPENCODE_MODEL}",
        "providers": {
            "ollama": {
                "name": "Ollama Local",
                "package": "@opencode/ai/providers/openai-compatible",
                "settings": {
                    "baseURL": OLLAMA_URL + "/v1",
                    "timeout": 3600000,
                    "headerTimeout": 3600000,
                    "chunkTimeout": 3600000,
                },
                "models": {
                    OPENCODE_MODEL: {
                        "name": "Qwen3.8 27B Dense Q4_K_M (32K)",
                        "capabilities": {
                            "tools": True,
                            "input": ["text"],
                            "output": ["text"],
                            "reasoning": {"supported": True},
                        },
                        "limit": {
                            "context": MODEL["context_length"],
                            "output": MODEL["max_output_tokens"],
                        },
                    }
                },
            }
        },
    }
    cfg_path.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
    return Path(OPENCODE_HOME)


def run_qwen38_task(workdir: Path, prompt: str, timeout: float = 900.0,
                    evidence_log: Path | None = None,
                    config_home: Path | None = None) -> dict:
    from benchmark.core.qwen38_config import OPENCODE_MODEL, OPENCODE_HOME
    opencode_home = Path(config_home) if config_home is not None else ensure_qwen38_config()
    return run_opencode_task(workdir, prompt, timeout=timeout,
                             model_id=OPENCODE_MODEL, evidence_log=evidence_log,
                             config_home_override=opencode_home / ".config",
                             home_override=opencode_home)
