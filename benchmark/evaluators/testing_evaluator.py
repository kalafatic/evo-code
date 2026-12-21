"""Domain E — testing capability aggregation."""
from __future__ import annotations


def summarize_testing(programming_runs: list[dict]) -> dict:
    systems = {}
    for agent in ("evo-code", "opencode"):
        runs = [r for r in programming_runs if r["agent"] == agent]
        testgen = [r for r in runs if r["task"] == "java-testgen"]
        feature_runs = [r for r in runs if r["task"] in ("java-feature", "java-multimodule")]
        added_tests = sum((r["acceptance"].get("tests_added") or {}).get("method_count", 0)
                          for r in feature_runs + testgen)
        tg = testgen[0]["acceptance"] if testgen else {}
        maven_result = (tg.get("maven_tests")
                        or tg.get("maven_tests_on_correct_impl") or {})
        systems[agent] = {
            "testgen_runs": len(testgen),
            "testgen_maven_passed": bool(maven_result.get("passed")),
            "testgen_maven_tests_run": maven_result.get("tests_run"),
            "testgen_tests_added": (tg.get("tests_added") or {}).get("method_count", 0),
            "testgen_production_unchanged": bool(tg.get("production_unchanged")),
            "mutants_total": tg.get("mutants_total"),
            "mutants_detected": tg.get("mutants_detected"),
            "mutation_detection_rate": tg.get("mutation_detection_rate"),
            "testgen_quality_score": tg.get("quality_score"),
            "tests_added_across_tasks": added_tests,
            "feature_or_multimodule_success": sum(
                1 for r in feature_runs if r["acceptance"].get("passed")),
            "feature_or_multimodule_total": len(feature_runs),
        }
    # Scores: 40% tests pass on unchanged impl with tests added & production unchanged,
    # 40% mutation detection, 20% tests added. A vacuous Maven success with zero added
    # tests does not earn the coverage portion.
    for agent, data in systems.items():
        covered = 1.0 if (data["testgen_maven_passed"]
                          and data["testgen_production_unchanged"]
                          and data["testgen_tests_added"] > 0) else 0.0
        detection = float(data.get("mutation_detection_rate") or 0.0)
        added = min(1.0, data["testgen_tests_added"] / 6.0)
        data["testing_score"] = round(0.4 * covered + 0.4 * detection + 0.2 * added, 3)
    return {"domain": "testing", "systems": systems}
