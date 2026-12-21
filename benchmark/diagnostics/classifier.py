"""Failure taxonomy and diagnostic records."""
from __future__ import annotations

CATEGORIES = [
    "MODEL_FAILURE", "PROVIDER_FAILURE", "CONTEXT_FAILURE", "PLANNING_FAILURE",
    "TOOL_DISCOVERY_FAILURE", "TOOL_SELECTION_FAILURE", "TOOL_EXECUTION_FAILURE",
    "SANDBOX_FAILURE", "ARCHITECTURE_FAILURE", "IMPLEMENTATION_FAILURE",
    "TEST_FAILURE", "RECOVERY_FAILURE", "RESOURCE_FAILURE", "INFRASTRUCTURE_FAILURE",
]


def classify_failure(signals: list[str], text: str = "") -> str:
    t = (text or "").lower()
    if any(k in t for k in ("protocol error", "malformed responses", "not valid json",
                            "neither a string 'tool'", "neither a string \"tool\"",
                            "<tool_call>", "</tool_call>", "<function=")):
        return "MODEL_FAILURE"
    if any(k in t for k in ("no classdef", "gateddeltanet", "provider", "unavailable: ollama",
                            "context size", "exceeds the available context")):
        if "context" in t:
            return "CONTEXT_FAILURE"
        return "PROVIDER_FAILURE"
    if any(k in t for k in ("timed out", "timeout", "cancelled")):
        return "RESOURCE_FAILURE"
    if any(k in t for k in ("permission", "sandbox", "escape", "outside the workspace", "symlink")):
        return "SANDBOX_FAILURE"
    if any(k in t for k in ("tool", "unknown tool", "arguments")):
        return "TOOL_EXECUTION_FAILURE"
    if any(k in t for k in ("test", "assert", "verification")):
        return "TEST_FAILURE"
    if any(k in t for k in ("compile", "build", "mvn")):
        return "IMPLEMENTATION_FAILURE"
    return "INFRASTRUCTURE_FAILURE"
