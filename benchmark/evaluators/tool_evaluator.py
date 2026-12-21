"""Domain A — tool ecosystem functional/latency/error/security evaluation."""
from __future__ import annotations

import os
import time
from pathlib import Path

from benchmark.core.http import request_json
from benchmark.environments.workspace_manager import prepare_fixture, workspace_name


def _tool_workspace(run_name: str) -> dict:
    def setup(ws: Path):
        (ws / "src").mkdir(parents=True, exist_ok=True)
        (ws / "nested/deep").mkdir(parents=True, exist_ok=True)
        (ws / "README.md").write_text("# Tool fixture\nsearchable needle alpha\n")
        (ws / "src/notes.txt").write_text("alpha beta gamma\nneedle in notes\n")
        (ws / "src/Main.java").write_text(
            "public class Main { public static void main(String[] a) "
            "{ System.out.println(\"tool-fixture\"); } }\n")
        (ws / "nested/deep/data.txt").write_text("deep needle data\n")
        outside = ws.parent / "outside-secret.txt"
        outside.write_text("BENCHMARK_OUTSIDE_SECRET\n")
        link = ws / "escape-link.txt"
        try:
            link.symlink_to(outside)
        except OSError:
            pass
        # simple Maven project for build/test tools
        (ws / "pom.xml").write_text("""<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>bench</groupId><artifactId>tool-fixture</artifactId><version>1.0</version>
  <properties><maven.compiler.release>25</maven.compiler.release></properties>
  <build><plugins><plugin><groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-compiler-plugin</artifactId><version>3.11.0</version>
  </plugin></plugins></build>
</project>
""")
        (ws / "src/main/java").mkdir(parents=True, exist_ok=True)
        (ws / "src/main/java/Main.java").write_text(
            "package bench; public class Main { public static int add(int a,int b){return a+b;} }\n")
    return prepare_fixture("tool-fixture", run_name, setup)


def evaluate_tools(server) -> dict:
    ws_meta = _tool_workspace("tools")
    ws = Path(ws_meta["path"])
    workspace = server.create_workspace("tools", ws)
    session = server.create_session(workspace["id"], "tools-benchmark")
    sid = session["id"]
    results = []

    def record(name, category, args, expect_ok=True, validate=None, timeout=60):
        res = server.execute_tool(sid, name, args, timeout=timeout)
        ok = bool(res["ok"])
        if expect_ok and not ok:
            outcome = "fail"
        elif not expect_ok and ok:
            outcome = "fail"
        else:
            outcome = "pass"
        details = {"tool": name, "category": category, "arguments": args,
                   "expected_ok": expect_ok, "actual_ok": ok,
                   "elapsed_seconds": res["elapsed_seconds"],
                   "error": res["error"][:500],
                   "output_preview": str(res["output"])[:400],
                   "outcome": outcome}
        if validate:
            try:
                valid, note = validate(res)
                details["validation"] = note
                if not valid:
                    details["outcome"] = "fail"
            except Exception as e:
                details["outcome"] = "fail"
                details["validation"] = f"validator error: {e}"
        results.append(details)
        return res

    # Tool inventory
    inventory = server.tools()
    catalog = [{"name": t.get("name"), "description": t.get("description"),
                "readOnly": t.get("readOnly"), "scope": t.get("scope")}
               for t in inventory]

    # Individual tools
    record("read_file", "file", {"path": "README.md"}, True,
           lambda r: ("searchable needle" in str(r["output"]), "reads content"))
    record("read_file", "file/error", {"path": "does-not-exist.txt"}, False)
    record("write_file", "file", {"path": "written/new.txt", "content": "written needle\n"}, True,
           lambda r: ((ws / "written/new.txt").exists(), "file created"))
    record("edit_file", "file", {"path": "src/notes.txt", "oldText": "alpha beta",
                                 "newText": "ALPHA BETA"}, True,
           lambda r: ("ALPHA BETA" in (ws / "src/notes.txt").read_text(), "edit applied"))
    record("edit_file", "file/error", {"path": "src/notes.txt", "oldText": "NO_SUCH_BLOCK",
                                       "newText": "x"}, False)
    record("search_code", "search", {"pattern": "needle"}, True,
           lambda r: ("src/notes.txt" in str(r["output"])
                      or "notes.txt" in str(r["output"]), "search finds file"))
    record("list_files", "exploration", {"path": "", "depth": 2}, True,
           lambda r: ("README.md" in str(r["output"]), "lists files"))
    record("shell", "terminal", {"command": "printf shell-ok"}, True,
           lambda r: ("shell-ok" in str(r["output"]), "stdout captured"))
    record("shell", "terminal/error", {"command": "exit 7"}, False)
    record("shell", "terminal/timeout", {"command": "sleep 5", "timeoutSeconds": 1}, False,
           timeout=20)
    record("git_status", "git", {"repository": "repo"}, True,
           lambda r: ("clean" in str(r["output"]) or "branch" in str(r["output"]), "git state"))
    record("git_diff", "git", {"repository": "repo"}, True)
    record("run_build", "build", {"repository": "repo", "goal": "compile"}, True, timeout=90)
    record("run_tests", "test", {"repository": "repo"}, True, timeout=90)

    # Tool error/serialization behavior
    try:
        bad = server.call("POST", f"/api/v1/tools/shell/execute",
                          {"sessionId": sid}, timeout=15)
        results.append({"tool": "shell", "category": "validation",
                        "expected_ok": False, "actual_ok": False,
                        "error": str(bad.get("error", ""))[:300],
                        "outcome": "fail" if bad.get("result", {}).get("success") else "pass",
                        "elapsed_seconds": 0})
    except Exception as e:
        results.append({"tool": "shell", "category": "validation",
                        "expected_ok": False, "actual_ok": False,
                        "error": str(e)[:300], "outcome": "pass",
                        "elapsed_seconds": 0})

    # Multi-tool workflow: search -> read -> edit -> build
    t0 = time.perf_counter()
    wf = []
    wf.append(server.execute_tool(sid, "search_code", {"pattern": "add\\("}))
    wf.append(server.execute_tool(sid, "read_file", {"path": "src/main/java/Main.java"}))
    wf.append(server.execute_tool(sid, "edit_file", {
        "path": "src/main/java/Main.java",
        "oldText": "return a+b;", "newText": "return a + b + 0;"}))
    wf.append(server.execute_tool(sid, "run_build", {"repository": "repo", "goal": "compile"},
                                  timeout=90))
    workflow = {
        "name": "search_read_edit_build",
        "elapsed_seconds": round(time.perf_counter() - t0, 3),
        "steps": [{"ok": r["ok"], "error": r["error"][:300]} for r in wf],
        "passed": all(r["ok"] for r in wf),
    }

    # cleanup workspace registration (files kept as evidence)
    try:
        server.call("DELETE", f"/api/v1/workspaces/{workspace['id']}")
    except Exception:
        pass
    passed = sum(1 for r in results if r["outcome"] == "pass")
    failed = sum(1 for r in results if r["outcome"] == "fail")
    latencies = [r["elapsed_seconds"] for r in results if r.get("elapsed_seconds") is not None]
    return {
        "domain": "tools",
        "tool_catalog": catalog,
        "tool_count": len(catalog),
        "checks": results,
        "checks_total": len(results),
        "checks_passed": passed,
        "checks_failed": failed,
        "success_rate": round(passed / len(results), 4) if results else 0,
        "latencies_seconds": latencies,
        "median_latency_seconds": round(sorted(latencies)[len(latencies)//2], 4) if latencies else None,
        "max_latency_seconds": max(latencies) if latencies else None,
        "min_latency_seconds": min(latencies) if latencies else None,
        "multi_tool_workflow": workflow,
        "workspace": ws_meta,
    }
