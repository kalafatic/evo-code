"""Fixture copying, git snapshots, diffs and Maven helpers."""
from __future__ import annotations

import difflib
import re
import shutil
import subprocess
from pathlib import Path

from benchmark.core.config import FIXTURES_ROOT, WORK_ROOT, java_env
from benchmark.core.evidence import sha256_file, tree_sha256
from benchmark.core.process import run_cmd

IGNORE_DIRS = {"target", ".git", "__pycache__"}


def _iter_files(root: Path):
    for p in sorted(root.rglob("*")):
        if p.is_file() and not any(part in IGNORE_DIRS for part in p.relative_to(root).parts):
            yield p


def init_git(workspace: Path) -> None:
    for cmd in (
        ["git", "init", "-q"],
        ["git", "config", "user.email", "benchmark@example.invalid"],
        ["git", "config", "user.name", "Engineering Benchmark"],
        ["git", "add", "-A"],
        ["git", "commit", "-qm", "benchmark fixture baseline"],
    ):
        subprocess.run(cmd, cwd=workspace, check=False,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def prepare_fixture(fixture_name: str, run_name: str, extra_setup=None) -> dict:
    src = FIXTURES_ROOT / fixture_name
    dst = WORK_ROOT / "runs" / run_name / workspace_name(fixture_name)
    if dst.exists():
        shutil.rmtree(dst)
    dst.parent.mkdir(parents=True, exist_ok=True)
    shutil.copytree(src, dst)
    if extra_setup:
        extra_setup(dst)
    init_git(dst)
    return {
        "fixture": fixture_name,
        "run_name": run_name,
        "path": str(dst),
        "baseline_tree_sha256": tree_sha256(src),
        "workspace_tree_sha256": tree_sha256(dst),
    }


def workspace_name(fixture_name: str) -> str:
    return fixture_name


def copy_workspace(src: Path, dst: Path) -> Path:
    if dst.exists():
        shutil.rmtree(dst)
    shutil.copytree(src, dst, ignore=shutil.ignore_patterns(*IGNORE_DIRS))
    return dst


def compare_workspaces(baseline: Path, after: Path) -> dict:
    base_files = {str(p.relative_to(baseline)): p for p in _iter_files(baseline)}
    after_files = {str(p.relative_to(after)): p for p in _iter_files(after)}
    added = sorted(set(after_files) - set(base_files))
    removed = sorted(set(base_files) - set(after_files))
    modified = []
    diff_lines = []
    added_lines = removed_lines = 0
    for rel in sorted(set(base_files) & set(after_files)):
        a = base_files[rel].read_text(encoding="utf-8", errors="replace")
        b = after_files[rel].read_text(encoding="utf-8", errors="replace")
        if a != b:
            modified.append(rel)
            diff = list(difflib.unified_diff(a.splitlines(), b.splitlines(),
                                             fromfile="baseline/" + rel,
                                             tofile="after/" + rel, lineterm=""))
            diff_lines.extend(diff)
            added_lines += sum(1 for l in diff if l.startswith("+") and not l.startswith("+++"))
            removed_lines += sum(1 for l in diff if l.startswith("-") and not l.startswith("---"))
    for rel in added:
        text = after_files[rel].read_text(encoding="utf-8", errors="replace")
        lines = text.splitlines()
        added_lines += len(lines)
        diff_lines.extend(["--- /dev/null", f"+++ after/{rel}"] + ["+" + l for l in lines])
    for rel in removed:
        text = base_files[rel].read_text(encoding="utf-8", errors="replace")
        lines = text.splitlines()
        removed_lines += len(lines)
        diff_lines.extend([f"--- baseline/{rel}", "+++ /dev/null"] + ["-" + l for l in lines])
    return {
        "added_files": added,
        "modified_files": modified,
        "removed_files": removed,
        "added_lines": added_lines,
        "removed_lines": removed_lines,
        "file_changes": len(added) + len(modified) + len(removed),
        "diff": "\n".join(diff_lines)[:20000],
        "after_manifest": {rel: sha256_file(p) for rel, p in after_files.items()},
    }


def run_maven_tests(workspace: Path, timeout: float = 120.0) -> dict:
    res = run_cmd(["mvn", "-B", "-o", "test"], cwd=workspace, timeout=timeout,
                  env=java_env())
    combined = res["stdout"] + "\n" + res["stderr"]
    m = re.search(r"Tests run:\s*(\d+),\s*Failures:\s*(\d+),\s*Errors:\s*(\d+),\s*Skipped:\s*(\d+)",
                  combined)
    total = failures = errors = skipped = None
    if m:
        total, failures, errors, skipped = (int(x) for x in m.groups())
    return {
        "passed": res["returncode"] == 0 and not res["timed_out"],
        "returncode": res["returncode"],
        "timed_out": res["timed_out"],
        "elapsed_seconds": res["elapsed_seconds"],
        "tests_run": total,
        "failures": failures,
        "errors": errors,
        "skipped": skipped,
        "output_tail": combined[-4000:],
    }


def count_test_methods(workspace: Path) -> dict:
    tests = []
    methods = 0
    for p in workspace.rglob("*.java"):
        if "src/test/java" not in str(p).replace("\\", "/"):
            continue
        text = p.read_text(encoding="utf-8", errors="replace")
        n = len(re.findall(r"@Test\b", text))
        if n:
            tests.append({"file": str(p.relative_to(workspace)), "tests": n})
            methods += n
    return {"files": tests, "file_count": len(tests), "method_count": methods}
