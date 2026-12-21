# Performance and Efficiency Analysis

## Model/provider latency

| Metric | Value |
| --- | --- |
| Ollama cold load/first response (s) | 5.738 |
| Ollama warm median (s) | 0.74 |
| Ollama warm min/max (s) | 0.706 / 0.79 |
| Ollama tokens/s median | 71.65 |
| ENR probe success | False |
| ENR probe elapsed (s) | 12.013 |

## Streaming

| Run | TTFT (s) | Total (s) | Chunks | Prompt tokens | Output tokens | Tokens/s |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 0.1223 | 0.713 | 51 | 24 | 53 | 74.33 |
| 2 | 0.1138 | 0.71 | 51 | 24 | 53 | 74.65 |

## Task duration (s)

| Agent:Task | Count | Min | Median | Max | Mean |
| --- | --- | --- | --- | --- | --- |
| evo-code:java-bugfix | 3 | 15.081 | 15.088 | 20.102 | 16.757 |
| opencode:java-bugfix | 3 | 43.006 | 48.057 | 55.061 | 48.708 |
| evo-code:java-feature | 1 | 19.124 | 19.124 | 19.124 | 19.124 |
| opencode:java-feature | 1 | 124.482 | 124.482 | 124.482 | 124.482 |
| evo-code:java-multimodule | 1 | 17.103 | 17.103 | 17.103 | 17.103 |
| opencode:java-multimodule | 1 | 165.792 | 165.792 | 165.792 | 165.792 |
| evo-code:java-testgen | 1 | 7.032 | 7.032 | 7.032 | 7.032 |
| opencode:java-testgen | 1 | 167.076 | 167.076 | 167.076 | 167.076 |

## Token consumption

- OpenCode tokens by task: `{"evo-code:java-bugfix": [null, null, null], "opencode:java-bugfix": [{"input": 6465, "cache_read": 79167, "output": 1647, "reasoning": 0, "total": 87279}, {"input": 6926, "cache_read": 117082, "output": 1764, "reasoning": 0, "total": 125772}, {"input": 9004, "cache_read": 118277, "output": 2092, "reasoning": 0, "total": 129373}], "evo-code:java-feature": [null], "opencode:java-feature": [{"input": 18088, "cache_read": 196973, "output": 5300, "reasoning": 0, "total": 220361}], "evo-code:java-multimodule": [null], "opencode:java-multimodule": [{"input": 22245, "cache_read": 204626, "output": 8451, "reasoning": 0, "total": 235322}], "evo-code:java-testgen": [null], "opencode:java-testgen": [{"input": 23426, "cache_read": 234104, "output": 6208, "reasoning": 0, "total": 263738}]}`
- EVO-Code token accounting: **UNAVAILABLE — EVO-Code task/session API does not expose model token usage in this version; only OpenCode step_finish tokens are reported. EVO-Code server provider token counts are not persisted by the session API.**

## Resources (sampled)

`{
  "ollama_processes": [
    {
      "pid": 6861,
      "rss_kb": 39988,
      "cpu_ticks": 920224,
      "threads": 39
    }
  ],
  "timestamp": "2026-12-21T12:28:08.010305+00:00"
}`

### EVO-Code server resource note

The sandbox run sampled the launcher wrapper process (`evo_server_stats` RSS ~2.4 MB, 1 thread), not the child JVM, so that value is not representative of server memory. A dedicated post-run probe measured the child JVM:

`{
  "performed_at": "2026-12-21T12:31:45.993368+00:00",
  "note": "Post-run dedicated probe of isolated baseline EVO-Code server child JVM RSS and concurrency. The benchmark sandbox performance table sampled the launcher wrapper pid (RSS ~2420 kB) and is not used for JVM RSS claims.",
  "launcher_pid": 631638,
  "launcher_stats": {
    "pid": 631638,
    "rss_kb": 2424,
    "cpu_ticks": 0,
    "threads": 1
  },
  "child_pids": [
    631644
  ],
  "evo_java_child_stats": {
    "pid": 631644,
    "rss_kb": 288020,
    "cpu_ticks": 1000,
    "threads": 99
  },
  "ollama_processes": [
    {
      "pid": 6861,
      "rss_kb": 39988,
      "cpu_ticks": 920224,
      "threads": 39
    }
  ],
  "concurrency": {
    "round_1_success": 1,
    "round_2_success": 1,
    "round_1_seconds": 0.1377,
    "round_2_seconds": 0.0828
  }
}`

## Sandbox performance (EVO-Code baseline)

`{
  "workspace_create_seconds": 0.0398,
  "shell_startup_seconds": 0.0495,
  "file_read_20_seconds": 0.3519,
  "file_write_10_seconds": 0.3142,
  "concurrent_shell_5_seconds": 0.0495,
  "concurrent_shell_success": 1,
  "evo_server_stats": {
    "pid": 586658,
    "rss_kb": 2420,
    "cpu_ticks": 0,
    "threads": 1
  },
  "ollama_pids": [
    6861
  ],
  "ollama_stats": [
    {
      "pid": 6861,
      "rss_kb": 41208,
      "cpu_ticks": 916927,
      "threads": 39
    }
  ],
  "server_startup_seconds": 2.532
}`

Concurrent shell calls: 1/5 succeeded; failures are HTTP 409 session-transition conflicts (see `SANDBOX_EVALUATION.md` / OPT-07).
