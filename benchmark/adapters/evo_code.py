"""EVO-Code adapter: isolated headless product over the existing HTTP API."""
from __future__ import annotations

import json
import os
import signal
import subprocess
import time
from pathlib import Path

from benchmark.core.config import (JAVA_HOME, OLLAMA_URL, SELECTED_MODEL, java_env)
from benchmark.core.http import request_json
from benchmark.core.process import read_process_stats, terminate_process


class EvoCodeServer:
    def __init__(self, product_path: Path, home: Path, port: int,
                 runtime_id: str = "ollama", runtime_type: str = "ollama",
                 endpoint: str = OLLAMA_URL, model_id: str | None = None,
                 extra_env: dict | None = None, log_path: Path | None = None,
                 runtime_configuration: dict | None = None):
        self.product_path = Path(product_path)
        self.home = Path(home)
        self.port = port
        self.runtime_id = runtime_id
        self.runtime_type = runtime_type
        self.endpoint = endpoint
        self.model_id = model_id or SELECTED_MODEL["benchmark_model_id"]
        self.extra_env = extra_env or {}
        self.runtime_configuration = runtime_configuration or {}
        self.log_path = Path(log_path) if log_path else self.home.parent / "evo-code.log"
        self.base_url = f"http://127.0.0.1:{port}"
        self.proc: subprocess.Popen | None = None
        self.started_at = None
        self.http_log: list[dict] = []

    def _write_config(self) -> None:
        data_dir = self.home / ".evo-code"
        data_dir.mkdir(parents=True, exist_ok=True)
        cfg = {
            "dataDir": str(data_dir),
            "workspacesDir": str(data_dir / "workspaces"),
            "artifactsDir": str(data_dir / "artifacts"),
            "logsDir": str(data_dir / "logs"),
            "httpPort": self.port,
            "managementPort": 0,
            "bindAddress": "127.0.0.1",
            "nodeId": "benchmark-node",
            "appVersion": "benchmark",
            "defaultProvider": self.runtime_id,
            "providerEndpoint": self.endpoint,
            "harnessType": "evo-code",
            "agentRole": "MAIN",
            "defaultModel": self.model_id,
            "webServerEnabled": True,
            "webServerAutoStart": True,
        }
        (data_dir / "evo-code-config.json").write_text(json.dumps(cfg, indent=2), encoding="utf-8")
        runtimes = {
            "defaultRuntimeId": self.runtime_id,
            "defaultModelId": self.model_id,
            "runtimes": [{
                "id": self.runtime_id,
                "name": f"Benchmark {self.runtime_type}",
                "type": self.runtime_type,
                "endpoint": self.endpoint,
                "enabled": True,
                "default": True,
                "configuration": self.runtime_configuration,
            }],
        }
        (data_dir / "runtimes.json").write_text(json.dumps(runtimes, indent=2), encoding="utf-8")

    def start(self, timeout: float = 90.0) -> "EvoCodeServer":
        if not self.product_path.exists():
            raise FileNotFoundError(f"EVO-Code product not found: {self.product_path}")
        self._write_config()
        self.log_path.parent.mkdir(parents=True, exist_ok=True)
        env = java_env(self.extra_env)
        log = self.log_path.open("w", encoding="utf-8")
        args = [
            str(self.product_path), "-nosplash", "-consoleLog",
            "-vm", f"{JAVA_HOME}/bin/java", "-vmargs",
            f"-Duser.home={self.home}",
        ]
        self.started_at = time.perf_counter()
        self.proc = subprocess.Popen(args, stdout=log, stderr=subprocess.STDOUT,
                                     env=env, cwd=str(self.product_path.parent),
                                     start_new_session=True)
        deadline = time.time() + timeout
        last_err = None
        while time.time() < deadline:
            if self.proc.poll() is not None:
                raise RuntimeError(f"EVO-Code exited early rc={self.proc.returncode}; log={self.log_path}")
            try:
                status, health, _ = request_json("GET", self.base_url + "/api/v1/health", timeout=2)
                if status == 200 and isinstance(health, dict) and health.get("ready"):
                    return self
            except Exception as e:
                last_err = e
            time.sleep(0.5)
        raise TimeoutError(f"EVO-Code not ready after {timeout}s ({last_err}); log={self.log_path}")

    def stop(self) -> None:
        proc = self.proc
        if proc is not None and proc.poll() is None:
            # The Equinox launcher forks a child JVM; terminating only the launcher
            # leaves the server alive. Terminate the whole process group.
            try:
                pgid = os.getpgid(proc.pid)
                os.killpg(pgid, signal.SIGTERM)
                try:
                    proc.wait(timeout=8.0)
                except subprocess.TimeoutExpired:
                    os.killpg(pgid, signal.SIGKILL)
                    proc.wait(timeout=5.0)
            except Exception:
                terminate_process(proc)
        self.proc = None

    def call(self, method: str, path: str, body=None, timeout: float = 60.0):
        status, data, elapsed = request_json(method, self.base_url + path, body=body,
                                             timeout=timeout)
        self.http_log.append({"method": method, "path": path,
                              "status": status, "elapsed": round(elapsed, 4)})
        if status >= 400:
            raise RuntimeError(f"{method} {path} -> HTTP {status}: {str(data)[:400]}")
        return data

    def health(self) -> dict:
        return self.call("GET", "/api/v1/health")

    def runtimes(self) -> list:
        return self.call("GET", "/api/v1/runtimes")

    def tools(self) -> list:
        return self.call("GET", "/api/v1/tools")

    def create_workspace(self, name: str, root: Path, repo_name: str = "repo") -> dict:
        ws = self.call("POST", "/api/v1/workspaces",
                       {"name": name, "rootPath": str(root)})
        # EVO-Code's SQLite connection setup is occasionally racy on the first
        # write after workspace creation (SQLITE_BUSY surfaces as HTTP 400
        # "Database transaction failed"). Retry the attach operation on that
        # transient validation error instead of misclassifying it as an agent
        # failure.
        last_error = None
        for attempt in range(1, 9):
            try:
                ws = self.call("POST", f"/api/v1/workspaces/{ws['id']}/repositories",
                               {"name": repo_name, "localPath": str(root)})
                return ws
            except RuntimeError as e:
                last_error = e
                if "Database transaction failed" not in str(e):
                    break
                time.sleep(0.25 * attempt)
        raise last_error if last_error else RuntimeError("repository attach failed")

    def create_session(self, workspace_id: str, title: str = "benchmark") -> dict:
        return self.call("POST", "/api/v1/sessions", {
            "title": title,
            "workspaceId": workspace_id,
            "providerId": self.runtime_id,
            "modelId": self.model_id,
        })

    def execute_tool(self, session_id: str, tool: str, arguments: dict,
                     timeout: float = 60.0) -> dict:
        body = dict(arguments)
        body["sessionId"] = session_id
        t0 = time.perf_counter()
        try:
            data = self.call("POST", f"/api/v1/tools/{tool}/execute", body,
                             timeout=timeout)
            result = data.get("result") or {}
            return {
                "ok": bool(result.get("success")),
                "elapsed_seconds": round(time.perf_counter() - t0, 4),
                "output": result.get("output"),
                "result": result,
                "toolCall": data.get("toolCall"),
                "error": result.get("error") or "",
            }
        except Exception as e:
            return {
                "ok": False,
                "elapsed_seconds": round(time.perf_counter() - t0, 4),
                "output": None, "result": None, "toolCall": None, "error": str(e),
            }

    def start_task(self, session_id: str, task: str) -> dict:
        return self.call("POST", f"/api/v1/sessions/{session_id}/start", {
            "task": task,
            "providerId": self.runtime_id,
            "modelId": self.model_id,
        })

    def session_events(self, session_id: str, limit: int = 500) -> list[dict]:
        try:
            data = self.call("GET", f"/api/v1/sessions/{session_id}/events?limit={limit}")
            return data.get("events") or []
        except Exception:
            return []

    def run_task(self, workspace_root: Path, task: str, prompt: str,
                 timeout: float = 180.0) -> dict:
        t0 = time.perf_counter()
        ws = self.create_workspace("bench-" + workspace_root.name, workspace_root)
        session = self.create_session(ws["id"], title="benchmark")
        sid = session["id"]
        stat_before = read_process_stats(self.proc.pid) if self.proc else {}
        try:
            self.start_task(sid, prompt)
        except Exception as e:
            return {
                "agent": "evo-code",
                "success_api": False,
                "error": str(e),
                "elapsed_seconds": round(time.perf_counter() - t0, 3),
                "workspace_id": ws["id"],
                "session_id": sid,
            }
        # WAITING_FOR_APPROVAL is a real terminal state for EVO-Code runs that
        # produced a change set: execution is finished but autonomous completion
        # requires human review/approval. Do not stall the task poll for it.
        terminal = {"COMPLETED", "FAILED", "CANCELLED", "WAITING_FOR_REVIEW",
                    "WAITING_FOR_APPROVAL"}
        state = "UNKNOWN"
        task_started = time.perf_counter()
        deadline = time.time() + timeout
        while time.time() < deadline:
            time.sleep(1.0)
            try:
                s = self.call("GET", f"/api/v1/sessions/{sid}")
                state = s.get("state", "UNKNOWN")
                if state in terminal:
                    break
            except Exception:
                pass
        task_elapsed = round(time.perf_counter() - task_started, 3)
        elapsed = task_elapsed
        stat_after = read_process_stats(self.proc.pid) if self.proc else {}
        messages = []
        tool_calls = []
        try:
            messages = self.call("GET", f"/api/v1/sessions/{sid}/messages")
        except Exception:
            pass
        try:
            tool_calls = self.call("GET", f"/api/v1/sessions/{sid}/toolcalls")
        except Exception:
            pass
        events = self.session_events(sid, limit=500)
        usage_events = []
        for ev in events:
            if ev.get("type") != "MODEL_USAGE_RECORDED":
                continue
            data = ev.get("data")
            try:
                parsed = json.loads(data) if isinstance(data, str) and data else (data or {})
            except ValueError:
                parsed = {}
            if isinstance(parsed, dict):
                usage_events.append(parsed)
        token_usage = None
        if usage_events:
            token_usage = {
                "iterations": len(usage_events),
                "prompt_tokens_reported": sum(int(u.get("promptTokens") or 0) for u in usage_events),
                "completion_tokens_reported": sum(int(u.get("completionTokens") or 0) for u in usage_events),
                "reasoning_tokens_reported": sum(int(u.get("reasoningTokens") or 0) for u in usage_events),
                "estimated_prompt_tokens_total": sum(int(u.get("estimatedPromptTokens") or 0)
                                                      for u in usage_events),
                "estimated_prompt_tokens_max": max((int(u.get("estimatedPromptTokens") or 0)
                                                    for u in usage_events), default=0),
                "context_window_tokens": max((int(u.get("contextWindowTokens") or 0)
                                              for u in usage_events), default=0),
                "max_prompt_tokens": max((int(u.get("maxPromptTokens") or 0)
                                          for u in usage_events), default=0),
                "max_output_tokens": max((int(u.get("maxOutputTokens") or 0)
                                          for u in usage_events), default=0),
                "dropped_messages": sum(int(u.get("droppedMessages") or 0) for u in usage_events),
                "truncated_messages": sum(int(u.get("truncatedMessages") or 0) for u in usage_events),
                "provider_prompt_tokens_max": max((int(u.get("promptTokens") or 0)
                                                   for u in usage_events), default=0),
            }
        # Keep the workspace row in the isolated benchmark database so the
        # complete session/change/verification evidence remains queryable.
        return {
            "agent": "evo-code",
            "fixture": task,
            "workspace_id": ws["id"],
            "session_id": sid,
            "state": state,
            "completed": state == "COMPLETED",
            "awaiting_approval": state == "WAITING_FOR_APPROVAL",
            "elapsed_seconds": elapsed,
            "total_elapsed_seconds": round(time.perf_counter() - t0, 3),
            "tool_calls": [{"toolName": t.get("toolName"), "state": t.get("state"),
                            "errorMessage": t.get("errorMessage", "")} for t in tool_calls],
            "tool_call_count": len(tool_calls),
            "messages": [{"role": m.get("role"), "content": m.get("content", "")}
                         for m in messages],
            "iterations_estimate": sum(1 for m in messages if m.get("role") == "ASSISTANT"),
            "token_usage": token_usage,
            "usage_events": usage_events,
            "events_count": len(events),
            "server_stats_before": stat_before,
            "server_stats_after": stat_after,
            "http_requests": len(self.http_log),
        }
