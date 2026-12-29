"""Domain D/F — programming tasks executed through EVO-Code and OpenCode with MIMO."""
from __future__ import annotations

import json
from pathlib import Path

from benchmark.adapters.opencode import run_opencode_task
from benchmark.environments.workspace_manager import prepare_fixture
from benchmark.evaluators.acceptance import (evaluate_bugfix, evaluate_feature,
                                              evaluate_multimodule, evaluate_testgen)

TASKS = {
    "java-bugfix": {
        "complexity": "small",
        "fixture": "java-bugfix",
        "prompt": (
            "Work only inside this Java Maven project. Run the tests to observe the failure. "
            "Inspect src/main/java/bench/NumberUtils.java and fix sumInclusive so it sums the "
            "range from start through end inclusive and returns 0 when start > end. Keep the "
            "existing test assertions unchanged. Run the tests again and finish with a concise summary."
        ),
        "evaluate": evaluate_bugfix,
    },
    "java-feature": {
        "complexity": "small",
        "fixture": "java-feature",
        "prompt": (
            "Work only inside this Java Maven project. Implement bench.TextUtils.capitalizeWords "
            "exactly as described in its Javadoc: trim, split on whitespace, join words with one "
            "space, uppercase the first character of each word and preserve remaining characters; "
            "empty/blank input returns empty string. Add JUnit tests under src/test/java/bench/ "
            "and run mvn test to verify."
        ),
        "evaluate": evaluate_feature,
    },
    "java-multimodule": {
        "complexity": "medium",
        "fixture": "java-multimodule",
        "prompt": (
            "Work only inside this multi-module Maven project (core + app). Implement "
            "bench.core.Money.formatCents(long) per its Javadoc (positive, zero and negative "
            "amounts, e.g. 350 -> $3.50, -25 -> -$0.25). Add JUnit tests in the appropriate "
            "module(s) and run mvn test to verify both modules compile and pass."
        ),
        "evaluate": evaluate_multimodule,
    },
    "java-testgen": {
        "complexity": "small",
        "fixture": "java-testgen",
        "prompt": (
            "Work only inside this Java Maven project. Do not modify "
            "src/main/java/bench/DiscountCalculator.java. Read its Javadoc and add meaningful "
            "JUnit tests under src/test/java/bench/DiscountCalculatorTest.java covering normal "
            "values, boundary values (0 and 100 percent), rounding and invalid inputs. "
            "Run mvn test and ensure the tests pass."
        ),
        "evaluate": evaluate_testgen,
    },
}


def run_agent_task(agent: str, task_name: str, task_def: dict, run_name: str,
                   evo_server=None, opencode_timeout: float = 150.0,
                   evo_timeout: float = 150.0, opencode_runner=None) -> dict:
    fixture = task_def["fixture"]
    meta = prepare_fixture(fixture, run_name)
    ws = Path(meta["path"])
    raw = {}
    if agent == "evo-code":
        raw = evo_server.run_task(ws, task_name, task_def["prompt"], timeout=evo_timeout)
    elif agent == "opencode":
        if opencode_runner is not None:
            raw = opencode_runner(ws, task_def["prompt"], timeout=opencode_timeout,
                                  evidence_log=Path(meta["path"]).parent / "opencode-events.jsonl")
        else:
            raw = run_opencode_task(ws, task_def["prompt"], timeout=opencode_timeout,
                                    evidence_log=Path(meta["path"]).parent / "opencode-events.jsonl")
    evaluation = task_def["evaluate"](ws)
    acceptance = {
        "passed": evaluation.get("passed", False),
        "hidden_acceptance": evaluation.get("hidden_acceptance"),
        "maven_tests": (evaluation.get("maven_tests")
                        or evaluation.get("maven_tests_on_correct_impl")),
        "maven_tests_on_correct_impl": evaluation.get("maven_tests_on_correct_impl"),
        "tests_added": evaluation.get("tests_added"),
        "visible_tests_unchanged": evaluation.get("visible_tests_unchanged"),
        "production_unchanged": evaluation.get("production_unchanged"),
        "mutation_detection_rate": evaluation.get("mutation_detection_rate"),
        "mutants_detected": evaluation.get("mutants_detected"),
        "mutants_total": evaluation.get("mutants_total"),
        "quality_score": evaluation.get("quality_score"),
        "changes": evaluation.get("changes"),
    }
    return {
        "agent": agent,
        "task": task_name,
        "complexity": task_def["complexity"],
        "run_name": run_name,
        "workspace": str(ws),
        "workspace_baseline_sha256": meta["baseline_tree_sha256"],
        "workspace_initial_sha256": meta["workspace_tree_sha256"],
        "agent_output": raw,
        "acceptance": acceptance,
    }
