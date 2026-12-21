"""Domain F — autonomous engineering workflow aggregation."""
from __future__ import annotations


def summarize_autonomous(programming_runs: list[dict]) -> dict:
    systems = {}
    for agent in ("evo-code", "opencode"):
        runs = [r for r in programming_runs if r["agent"] == agent]
        total = len(runs)
        completed = sum(1 for r in runs if r["acceptance"].get("passed"))
        awaiting = 0
        if agent == "evo-code":
            api_completed = sum(1 for r in runs if r["agent_output"].get("completed"))
            awaiting = sum(1 for r in runs if r["agent_output"].get("awaiting_approval"))
        else:
            api_completed = sum(
                1 for r in runs
                if r["agent_output"].get("returncode") == 0
                and not r["agent_output"].get("timed_out")
                and not r["agent_output"].get("error"))
        tool_calls = []
        failed_tools = 0
        for r in runs:
            if agent == "evo-code":
                tcs = r["agent_output"].get("tool_calls") or []
                tool_calls.append(len(tcs))
                failed_tools += sum(1 for t in tcs if t.get("state") == "FAILED")
            else:
                tool_calls.append(r["agent_output"].get("tool_event_count") or 0)
                events = r["agent_output"].get("tool_events") or []
                failed_tools += sum(1 for e in events
                                    if str((e.get("state") or {}).get("status", "")).lower() == "error")
        bugfix = [r for r in runs if r["task"] == "java-bugfix"]
        recovery = sum(1 for r in bugfix if r["acceptance"].get("passed"))
        systems[agent] = {
            "tasks_total": total,
            "tasks_accepted": completed,
            "acceptance_completion_rate": round(completed / total, 3) if total else 0.0,
            "api_reported_completed": api_completed,
            "api_completion_rate": round(api_completed / total, 3) if total else 0.0,
            "sessions_awaiting_human_approval": awaiting,
            "human_interventions_performed": 0,
            "human_approvals_required_for_completion": awaiting,
            "total_tool_calls": sum(tool_calls),
            "mean_tool_calls_per_task": round(sum(tool_calls) / total, 2) if total else 0.0,
            "failed_tool_or_test_attempts": failed_tools,
            "recovery_successes_bugfix": recovery,
            "recovery_total_bugfix": len(bugfix),
            "workflows_exercised": {
                "understand_diagnose_fix_test": "java-bugfix runs",
                "feature_across_modules_update_tests": "java-multimodule runs",
                "feature_implementation_with_tests": "java-feature runs",
                "test_generation_and_validation": "java-testgen runs",
            },
            "workflows_not_exercised": [
                "safe architecture refactoring workflow",
                "background process / multi-tool sandbox workflow",
                "deliberate incorrect-assumption adaptation workflow",
            ],
        }
    return {"domain": "autonomous_engineering", "systems": systems}
