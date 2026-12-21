"""Process helpers and /proc resource sampling."""
from __future__ import annotations

import os
import signal
import subprocess
import time
from pathlib import Path


def read_process_stats(pid: int) -> dict:
    """Reads RSS (kB), CPU ticks and thread count from /proc/<pid>."""
    stats = {"pid": pid, "rss_kb": None, "cpu_ticks": None, "threads": None}
    try:
        stat = Path(f"/proc/{pid}/stat").read_text().split()
        stats["cpu_ticks"] = int(stat[13]) + int(stat[14])
        stats["threads"] = int(stat[19])
        status = Path(f"/proc/{pid}/status").read_text().splitlines()
        for line in status:
            if line.startswith("VmRSS:"):
                stats["rss_kb"] = int(line.split()[1])
                break
    except Exception:
        pass
    return stats


def find_pids(command_fragment: str) -> list[int]:
    pids: list[int] = []
    proc = Path("/proc")
    for entry in proc.iterdir():
        if not entry.name.isdigit():
            continue
        try:
            cmd = (entry / "cmdline").read_bytes().replace(b"\0", b" ").decode("utf-8", "replace")
        except Exception:
            continue
        if command_fragment in cmd:
            pids.append(int(entry.name))
    return pids


def run_cmd(cmd: list[str], cwd: Path | str | None = None, timeout: float = 120,
            env: dict | None = None, input_text: str | None = None) -> dict:
    started = time.perf_counter()
    timed_out = False
    try:
        cp = subprocess.run(cmd, cwd=cwd, env=env, input=input_text, text=True,
                            capture_output=True, timeout=timeout)
        rc, out, err = cp.returncode, cp.stdout, cp.stderr
    except subprocess.TimeoutExpired as e:
        timed_out = True
        rc = 124
        out = e.stdout.decode() if isinstance(e.stdout, bytes) else (e.stdout or "")
        err = e.stderr.decode() if isinstance(e.stderr, bytes) else (e.stderr or "")
    return {
        "command": cmd,
        "returncode": rc,
        "timed_out": timed_out,
        "elapsed_seconds": round(time.perf_counter() - started, 4),
        "stdout": out,
        "stderr": err,
    }


def terminate_process(proc: subprocess.Popen | None, grace: float = 8.0) -> None:
    if proc is None:
        return
    if proc.poll() is not None:
        return
    try:
        proc.terminate()
        proc.wait(timeout=grace)
    except Exception:
        try:
            proc.kill()
            proc.wait(timeout=3)
        except Exception:
            pass


def kill_pid(pid: int) -> None:
    try:
        os.kill(pid, signal.SIGTERM)
        time.sleep(0.5)
        try:
            os.kill(pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
    except ProcessLookupError:
        pass
