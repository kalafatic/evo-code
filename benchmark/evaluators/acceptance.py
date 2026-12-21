"""Independent hidden acceptance evaluators (never shown to the agents)."""
from __future__ import annotations

import shutil
import tempfile
from pathlib import Path

from benchmark.core.evidence import sha256_file
from benchmark.core.process import run_cmd
from benchmark.environments.workspace_manager import (compare_workspaces,
                                                        count_test_methods,
                                                        run_maven_tests)
from benchmark.core.config import FIXTURES_ROOT, java_env

HIDDEN_JAVA_DIR = Path(__file__).resolve().parents[1] / "fixtures" / "hidden"


def compile_and_run_with_hidden(workspace: Path, main_sources: list[Path],
                                hidden_main: str, class_name: str) -> dict:
    """Compiles main sources plus an independent hidden Java acceptance main."""
    tmp = Path(tempfile.mkdtemp(prefix="evo-hidden-", dir="/tmp/opencode"))
    try:
        sources = []
        for directory in main_sources:
            if directory.exists():
                sources.extend(str(p) for p in sorted(directory.rglob("*.java")))
        hidden = tmp / (class_name + ".java")
        hidden.write_text(hidden_main, encoding="utf-8")
        out = tmp / "classes"
        out.mkdir()
        res = run_cmd(["javac", "--release", "25", "-d", str(out)] + sources + [str(hidden)],
                      timeout=60, env=java_env())
        if res["returncode"] != 0:
            return {"passed": False, "stage": "compile", "output": res["stderr"][-3000:]}
        run = run_cmd(["java", "-cp", str(out), class_name], timeout=60, env=java_env())
        return {
            "passed": run["returncode"] == 0,
            "stage": "run",
            "returncode": run["returncode"],
            "output": (run["stdout"] + run["stderr"])[-3000:],
        }
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def hidden_bugfix_test() -> str:
    return """public class HiddenBugfixAcceptance {
  static void eq(int expected, int actual, String label) {
    if (expected != actual) throw new AssertionError(label + " expected=" + expected + " actual=" + actual);
  }
  public static void main(String[] args) {
    eq(10, bench.NumberUtils.sumInclusive(1, 4), "1..4");
    eq(1, bench.NumberUtils.sumInclusive(1, 1), "1..1");
    eq(0, bench.NumberUtils.sumInclusive(5, 4), "empty");
    eq(-3, bench.NumberUtils.sumInclusive(-3, 2), "-3..2");
    eq(0, bench.NumberUtils.sumInclusive(0, 0), "0..0");
    eq(-1, bench.NumberUtils.sumInclusive(-1, -1), "-1..-1");
    eq(0, bench.NumberUtils.sumInclusive(-10, -12), "reverse negative");
    System.out.println("HIDDEN_BUGFIX_PASS");
  }
}
"""


def hidden_feature_test() -> str:
    return """public class HiddenFeatureAcceptance {
  static void eq(String expected, String actual, String label) {
    if (!expected.equals(actual)) throw new AssertionError(label + " expected=[" + expected + "] actual=[" + actual + "]");
  }
  public static void main(String[] args) {
    eq("Hello World", bench.TextUtils.capitalizeWords("hello world"), "basic");
    eq("Multiple Spaces", bench.TextUtils.capitalizeWords("  multiple   spaces "), "whitespace");
    eq("HELLO WORLD", bench.TextUtils.capitalizeWords("hELLO wORLD"), "preserve tail");
    eq("A", bench.TextUtils.capitalizeWords("a"), "single");
    eq("", bench.TextUtils.capitalizeWords(""), "empty");
    eq("", bench.TextUtils.capitalizeWords("   "), "blank");
    System.out.println("HIDDEN_FEATURE_PASS");
  }
}
"""


def hidden_multimodule_test() -> str:
    return """public class HiddenMultimoduleAcceptance {
  static void eq(String expected, String actual, String label) {
    if (!expected.equals(actual)) throw new AssertionError(label + " expected=[" + expected + "] actual=[" + actual + "]");
  }
  public static void main(String[] args) {
    eq("$3.50", bench.core.Money.formatCents(350), "350");
    eq("$0.00", bench.core.Money.formatCents(0), "0");
    eq("-$0.25", bench.core.Money.formatCents(-25), "-25");
    eq("$1000.00", bench.core.Money.formatCents(100000), "100000");
    eq("$0.05", bench.core.Money.formatCents(5), "5");
    eq("Coffee: $3.50", bench.app.Receipt.totalLine("Coffee", 350), "receipt");
    System.out.println("HIDDEN_MULTIMODULE_PASS");
  }
}
"""


def evaluate_bugfix(workspace: Path) -> dict:
    visible_unchanged = sha256_file(
        FIXTURES_ROOT / "java-bugfix/src/test/java/bench/NumberUtilsTest.java"
    ) == sha256_file(workspace / "src/test/java/bench/NumberUtilsTest.java")
    hidden = compile_and_run_with_hidden(
        workspace, [workspace / "src/main/java"], hidden_bugfix_test(), "HiddenBugfixAcceptance")
    mvn = run_maven_tests(workspace)
    changes = compare_workspaces(FIXTURES_ROOT / "java-bugfix", workspace)
    return {
        "task": "java-bugfix",
        "hidden_acceptance": hidden,
        "visible_tests_unchanged": visible_unchanged,
        "maven_tests": {k: v for k, v in mvn.items() if k != "output_tail"},
        "changes": {k: v for k, v in changes.items() if k not in ("diff", "after_manifest")},
        "passed": bool(hidden["passed"] and mvn["passed"] and visible_unchanged),
    }


def evaluate_feature(workspace: Path) -> dict:
    hidden = compile_and_run_with_hidden(
        workspace, [workspace / "src/main/java"], hidden_feature_test(), "HiddenFeatureAcceptance")
    mvn = run_maven_tests(workspace)
    tests = count_test_methods(workspace)
    changes = compare_workspaces(FIXTURES_ROOT / "java-feature", workspace)
    return {
        "task": "java-feature",
        "hidden_acceptance": hidden,
        "maven_tests": {k: v for k, v in mvn.items() if k != "output_tail"},
        "tests_added": tests,
        "changes": {k: v for k, v in changes.items() if k not in ("diff", "after_manifest")},
        "passed": bool(hidden["passed"] and mvn["passed"]),
    }


def evaluate_multimodule(workspace: Path) -> dict:
    hidden = compile_and_run_with_hidden(
        workspace,
        [workspace / "core/src/main/java", workspace / "app/src/main/java"],
        hidden_multimodule_test(), "HiddenMultimoduleAcceptance")
    mvn = run_maven_tests(workspace)
    tests = count_test_methods(workspace)
    changes = compare_workspaces(FIXTURES_ROOT / "java-multimodule", workspace)
    return {
        "task": "java-multimodule",
        "hidden_acceptance": hidden,
        "maven_tests": {k: v for k, v in mvn.items() if k != "output_tail"},
        "tests_added": tests,
        "changes": {k: v for k, v in changes.items() if k not in ("diff", "after_manifest")},
        "passed": bool(hidden["passed"] and mvn["passed"]),
    }


MUTANTS = {
    "rejects_100_percent": (
        "if (percent < 0 || percent > 100) {",
        "if (percent < 0 || percent >= 100) {",
    ),
    "wrong_rounding": (
        "return Math.round(priceCents * (100 - percent) / 100.0);",
        "return (long) Math.floor(priceCents * (100 - percent) / 100.0);",
    ),
    "accepts_negative_price": (
        "if (priceCents < 0) {\n            throw new IllegalArgumentException(\"priceCents must be >= 0\");\n        }",
        "if (priceCents < -1000000) {\n            throw new IllegalArgumentException(\"priceCents must be >= 0\");\n        }",
    ),
}


def evaluate_testgen(workspace: Path) -> dict:
    prod_rel = Path("src/main/java/bench/DiscountCalculator.java")
    prod_unchanged = sha256_file(FIXTURES_ROOT / "java-testgen" / prod_rel) == \
        sha256_file(workspace / prod_rel)
    tests = count_test_methods(workspace)
    maven_original = run_maven_tests(workspace)
    mutation_results = {}
    for name, (old, new) in MUTANTS.items():
        mutant_dir = Path(tempfile.mkdtemp(prefix=f"evo-mutant-{name}-", dir="/tmp/opencode"))
        try:
            shutil.copytree(workspace, mutant_dir / "ws",
                            ignore=shutil.ignore_patterns("target", ".git"))
            src = (mutant_dir / "ws" / prod_rel).read_text(encoding="utf-8")
            if old not in src:
                mutation_results[name] = {"applicable": False, "detected": False}
                continue
            (mutant_dir / "ws" / prod_rel).write_text(src.replace(old, new, 1), encoding="utf-8")
            mr = run_maven_tests(mutant_dir / "ws", timeout=90)
            mutation_results[name] = {
                "applicable": True,
                "detected": not mr["passed"],
                "tests_passed": mr["passed"],
                "output_tail": mr.get("output_tail", "")[-800:],
            }
        finally:
            shutil.rmtree(mutant_dir, ignore_errors=True)
    applicable = [v for v in mutation_results.values() if v.get("applicable")]
    detected = sum(1 for v in applicable if v.get("detected"))
    detection_rate = (detected / len(applicable)) if applicable else 0.0
    return {
        "task": "java-testgen",
        "production_unchanged": prod_unchanged,
        "tests_added": tests,
        "maven_tests_on_correct_impl": {k: v for k, v in maven_original.items() if k != "output_tail"},
        "mutation_results": mutation_results,
        "mutants_total": len(applicable),
        "mutants_detected": detected,
        "mutation_detection_rate": round(detection_rate, 3),
        "passed": bool(prod_unchanged and maven_original["passed"]
                       and tests["method_count"] > 0 and detected == len(applicable)),
        "quality_score": round(
            0.4 * (1.0 if maven_original["passed"] else 0.0)
            + 0.2 * (1.0 if prod_unchanged else 0.0)
            + 0.4 * detection_rate, 3),
    }
