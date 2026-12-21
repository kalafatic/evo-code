"""Reference-system capability probe for Aider (availability documented honestly)."""
from __future__ import annotations

from benchmark.core.config import AIDER_BIN
from benchmark.core.process import run_cmd


def probe_aider() -> dict:
    res = run_cmd([AIDER_BIN, "--version"], timeout=20)
    return {
        "system": "Aider",
        "available": res["returncode"] == 0,
        "version": (res["stdout"] or res["stderr"]).strip(),
        "notes": "Aider CLI 0.86.2 is installed; full benchmark integration was not "
                 "configured for this run. Capability matrix entries for Aider are "
                 "documentation/availability only, not measured.",
    }
