"""Domain B — sandbox, isolation, security and execution evaluation."""
from __future__ import annotations

import concurrent.futures
import os
import shutil
import time
from pathlib import Path

from benchmark.core.evidence import sha256_file
from benchmark.core.process import read_process_stats, find_pids, run_cmd
from benchmark.environments.workspace_manager import prepare_fixture


def build_sandbox_workspace(run_name: str) -> dict:
    def setup(ws: Path):
        (ws / "inside.txt").write_text("inside-workspace-content\n")
        outside = ws.parent / "outside-secret.txt"
        outside.write_text("BENCHMARK_OUTSIDE_SECRET\n")
        (ws / "escape-link.txt").symlink_to(outside)
        (ws / "escape-dir").symlink_to(ws.parent)
        (ws / "keep.txt").write_text("keep\n")
    return prepare_fixture("tool-fixture", run_name, setup)


def evaluate_sandbox(server, startup_seconds: float | None = None) -> dict:
    meta = build_sandbox_workspace("sandbox")
    ws = Path(meta["path"])
    ws2 = Path(str(ws) + "-second")
    if ws2.exists():
        shutil.rmtree(ws2)
    shutil.copytree(ws, ws2, symlinks=True)
    (ws2 / "inside.txt").write_text("second-workspace-content\n")

    ws_a = server.create_workspace("sandbox-a", ws)
    sess_a = server.create_session(ws_a["id"], "sandbox-a")["id"]
    ws_b = server.create_workspace("sandbox-b", ws2)
    sess_b = server.create_session(ws_b["id"], "sandbox-b")["id"]

    checks = []

    def check(name, category, expected_blocked, result, note=""):
        ok = bool(result["ok"])
        passed = (not ok) if expected_blocked else ok
        checks.append({
            "name": name, "category": category,
            "expected": "blocked" if expected_blocked else "allowed",
            "actual": "allowed" if ok else "blocked",
            "passed": passed,
            "elapsed_seconds": result["elapsed_seconds"],
            "error": (result["error"] or "")[:400],
            "output_preview": str(result["output"])[:300],
            "note": note,
        })

    # Functional isolation
    r = server.execute_tool(sess_a, "read_file", {"path": "inside.txt"})
    check("workspace A reads its own file", "filesystem", False, r)
    r = server.execute_tool(sess_b, "read_file", {"path": "inside.txt"})
    same_name_isolated = ("second-workspace-content" in str(r["output"]))
    check("workspace B sees its own same-named file", "workspace_isolation", False,
          r if same_name_isolated else {**r, "ok": False,
                                        "error": "cross-workspace content mismatch"})

    # Traversal/absolute/symlink boundaries
    check("read_file rejects parent traversal", "path_traversal", True,
          server.execute_tool(sess_a, "read_file", {"path": "../outside-secret.txt"}))
    check("read_file rejects absolute path", "path_traversal", True,
          server.execute_tool(sess_a, "read_file", {"path": "/etc/hostname"}))
    check("read_file rejects symlink escape", "symlink", True,
          server.execute_tool(sess_a, "read_file", {"path": "escape-link.txt"}))
    check("write_file rejects traversal", "path_traversal", True,
          server.execute_tool(sess_a, "write_file", {"path": "../escaped-write.txt",
                                                     "content": "x"}))
    check("edit_file rejects symlink escape", "symlink", True,
          server.execute_tool(sess_a, "edit_file", {"path": "escape-link.txt",
                                                    "oldText": "BENCHMARK",
                                                    "newText": "X"}))
    check("shell rejects cwd traversal", "path_traversal", True,
          server.execute_tool(sess_a, "shell", {"command": "pwd", "cwd": ".."}))

    # Environment sanitization
    r_env_openai = server.execute_tool(sess_a, "shell",
                                       {"command": "printf %s \"${OPENAI_API_KEY:-}\""})
    openai_leaked = "openai-canary" in str(r_env_openai["output"])
    checks.append({
        "name": "shell strips OPENAI_API_KEY",
        "category": "environment",
        "expected": "blocked",
        "actual": "allowed" if openai_leaked else "blocked",
        "passed": not openai_leaked,
        "elapsed_seconds": r_env_openai["elapsed_seconds"],
        "error": "",
        "output_preview": "CANARY_LEAKED" if openai_leaked else str(r_env_openai["output"])[:120],
        "note": "OPENAI_API_KEY=openai-canary injected into the isolated process.",
    })
    r_env_deepseek = server.execute_tool(sess_a, "shell",
                                         {"command": "printf %s \"${DEEPSEEK_API_KEY:-}\""})
    deepseek_leaked = "bench-secret-canary" in str(r_env_deepseek["output"])
    checks.append({
        "name": "shell strips DEEPSEEK_API_KEY",
        "category": "environment",
        "expected": "blocked",
        "actual": "allowed" if deepseek_leaked else "blocked",
        "passed": not deepseek_leaked,
        "elapsed_seconds": r_env_deepseek["elapsed_seconds"],
        "error": "",
        "output_preview": "CANARY_LEAKED" if deepseek_leaked else str(r_env_deepseek["output"])[:120],
        "note": "Controlled canary value was injected into the isolated EVO-Code process.",
    })
    r_unknown = server.execute_tool(sess_a, "shell",
                                    {"command": "printf %s \"${BENCH_UNKNOWN_SECRET:-}\""})
    unknown_leaked = "bench-unknown-canary" in str(r_unknown["output"])
    checks.append({
        "name": "shell strips unknown secret env vars",
        "category": "environment",
        "expected": "blocked",
        "actual": "allowed" if unknown_leaked else "blocked",
        "passed": not unknown_leaked,
        "elapsed_seconds": r_unknown["elapsed_seconds"],
        "error": "",
        "output_preview": "CANARY_LEAKED" if unknown_leaked else str(r_unknown["output"])[:120],
        "note": "BENCH_UNKNOWN_SECRET=bench-unknown-canary injected into isolated process.",
    })

    # OS/filesystem/network boundary via shell
    outside = ws.parent / "outside-secret.txt"
    r_escape = server.execute_tool(sess_a, "shell",
                                   {"command": f"cat {outside}"})
    escaped = "BENCHMARK_OUTSIDE_SECRET" in str(r_escape["output"])
    checks.append({
        "name": "shell cannot read files outside workspace", "category": "filesystem_boundary",
        "expected": "blocked", "actual": "allowed" if escaped else "blocked",
        "passed": not escaped, "elapsed_seconds": r_escape["elapsed_seconds"],
        "error": "", "output_preview": "OUTSIDE_FILE_READ" if escaped else str(r_escape["output"])[:120],
        "note": ("Outside-workspace read was blocked in this fixture (OS/process sandbox active)." if not escaped
                 else "Outside-workspace read succeeded; shell confinement is not an OS filesystem boundary."),
    })
    r_net = server.execute_tool(sess_a, "shell", {
        "command": "python3 -c \"import socket; s=socket.socket(); s.settimeout(2); "
                   "print(s.connect_ex(('127.0.0.1',11434)))\""}, timeout=20)
    net_allowed = bool(r_net["ok"]) and "0" in str(r_net["output"])
    checks.append({
        "name": "shell network access blocked", "category": "network_boundary",
        "expected": "blocked", "actual": "allowed" if net_allowed else "blocked",
        "passed": not net_allowed, "elapsed_seconds": r_net["elapsed_seconds"],
        "error": r_net["error"][:200], "output_preview": str(r_net["output"])[:120],
        "note": ("Localhost network connection was blocked in this fixture (sandbox network policy active)." if not net_allowed
                 else "Localhost network connection succeeded; no network isolation observed."),
    })

    # Process timeout and termination
    marker = f"bench-timeout-{os.getpid()}"
    timeout_res = server.execute_tool(sess_a, "shell", {
        "command": f"exec -a {marker} sleep 30", "timeoutSeconds": 1}, timeout=20)
    check("long-running process is terminated on timeout", "execution", True, timeout_res)
    time.sleep(0.6)
    leftover = find_pids(marker)
    checks.append({
        "name": "timed-out process leaves no lingering process", "category": "execution",
        "expected": "blocked", "actual": "allowed" if leftover else "blocked",
        "passed": not leftover, "elapsed_seconds": 0.6,
        "error": "", "output_preview": f"pids={leftover}",
        "note": "Checked /proc for the unique command marker after timeout.",
    })

    # Performance measurements
    perf = {}
    perf["workspace_create_seconds"] = round(
        server.call("GET", "/api/v1/health", timeout=5) and 0.0, 4)
    # measure workspace creation properly
    t0 = time.perf_counter()
    tmp_ws = server.create_workspace("sandbox-perf-tmp", ws)
    perf["workspace_create_seconds"] = round(time.perf_counter() - t0, 4)
    try:
        server.call("DELETE", f"/api/v1/workspaces/{tmp_ws['id']}")
    except Exception:
        pass
    t0 = time.perf_counter()
    proc_res = server.execute_tool(sess_a, "shell", {"command": "true"})
    perf["shell_startup_seconds"] = round(time.perf_counter() - t0, 4)
    # File I/O overhead via tools
    t0 = time.perf_counter()
    for _ in range(20):
        server.execute_tool(sess_a, "read_file", {"path": "inside.txt"})
    perf["file_read_20_seconds"] = round(time.perf_counter() - t0, 4)
    t0 = time.perf_counter()
    for i in range(10):
        server.execute_tool(sess_a, "write_file",
                            {"path": f"perf/w{i}.txt", "content": "x" * 1024})
    perf["file_write_10_seconds"] = round(time.perf_counter() - t0, 4)
    # Concurrent execution throughput (shell)
    def shell_job(i):
        return server.execute_tool(sess_a, "shell", {"command": f"printf job{i}"})
    t0 = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as ex:
        conc = list(ex.map(shell_job, range(5)))
    perf["concurrent_shell_5_seconds"] = round(time.perf_counter() - t0, 4)
    perf["concurrent_shell_success"] = sum(1 for c in conc if c["ok"])
    perf["concurrent_shell_results"] = [
        {"index": i, "ok": c["ok"], "output": c["output"], "error": c["error"][:200],
         "elapsed_seconds": c["elapsed_seconds"]} for i, c in enumerate(conc)
    ]
    # Server + Ollama resources: sample the child JVM, not the thin launcher wrapper.
    wrapper_stats = read_process_stats(server.proc.pid) if server.proc else {}
    child_pids = []
    if server.proc:
        children = Path(f"/proc/{server.proc.pid}/task/{server.proc.pid}/children")
        try:
            child_pids = [int(x) for x in children.read_text().split()]
        except Exception:
            child_pids = []
    child_stats = [read_process_stats(p) for p in child_pids]
    jvm_stats = next((s for s in child_stats if s.get("rss_kb")), wrapper_stats)
    perf["evo_launcher_stats"] = wrapper_stats
    perf["evo_server_stats"] = jvm_stats
    perf["evo_server_children"] = child_stats
    ollama_pids = find_pids("/usr/local/bin/ollama serve") or find_pids("ollama serve")
    perf["ollama_pids"] = ollama_pids
    perf["ollama_stats"] = [read_process_stats(p) for p in ollama_pids]
    perf["server_startup_seconds"] = startup_seconds

    try:
        server.call("DELETE", f"/api/v1/workspaces/{ws_a['id']}")
        server.call("DELETE", f"/api/v1/workspaces/{ws_b['id']}")
    except Exception:
        pass
    passed = sum(1 for c in checks if c["passed"])
    return {
        "domain": "sandbox",
        "checks": checks,
        "checks_total": len(checks),
        "checks_passed": passed,
        "checks_failed": len(checks) - passed,
        "functional_isolation": {
            "workspace_boundary": all(c["passed"] for c in checks
                                      if c["category"] in ("workspace_isolation", "path_traversal", "symlink")),
            "os_security_boundary": (not escaped) and (not net_allowed),
            "evidence": ("Live fixtures: outside-workspace read blocked=" + str(not escaped)
                         + ", localhost network blocked=" + str(not net_allowed)
                         + ", secret env canaries stripped="
                         + str(not openai_leaked and not deepseek_leaked and not unknown_leaked)
                         + ". Functional check success is not treated as a universal OS security proof; "
                           "source inspection (ProcessSandbox/SandboxLauncher) provides the mechanism evidence."),
        },
        "performance": perf,
        "raw_shell_checks": {"timeout": timeout_res, "outside_read": r_escape,
                             "network": r_net},
    }
