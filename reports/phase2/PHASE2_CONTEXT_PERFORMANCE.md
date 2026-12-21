# Phase-2 Context Efficiency and Performance

## Optimized EVO context telemetry

- Runs with MODEL_USAGE_RECORDED: 12
- Prompt tokens reported: 622085
- Completion tokens reported: 16872
- Estimated prompt tokens total/max: 613487 / 11256
- Context window / max prompt / max output: 16384 / 11264 / 4096
- Estimated/reported ratio: 0.986; max context utilization: 0.687
- Dropped/truncated messages across runs: 2 / 1

| Run | Task | Accepted | Prompt tok | Completion tok | Estimated max | Dropped | Truncated | Context window |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| p2-optimized-evo-code-java-bugfix-r1 | java-bugfix | True | 22544 | 259 | 5714 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-bugfix-r2 | java-bugfix | True | 24888 | 225 | 6108 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-bugfix-r3 | java-bugfix | True | 18254 | 228 | 4679 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-feature-r1 | java-feature | True | 26398 | 1217 | 4663 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-feature-r2 | java-feature | True | 36274 | 830 | 4945 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-feature-r3 | java-feature | True | 38455 | 1178 | 5654 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-multimodule-r1 | java-multimodule | True | 77335 | 1349 | 7252 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-multimodule-r2 | java-multimodule | True | 77063 | 1517 | 7233 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-multimodule-r3 | java-multimodule | True | 73591 | 1480 | 8538 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-testgen-r1 | java-testgen | True | 75922 | 1577 | 8811 | 0 | 0 | 16384 |
| p2-optimized-evo-code-java-testgen-r2 | java-testgen | True | 111792 | 5895 | 11256 | 2 | 1 | 16384 |
| p2-optimized-evo-code-java-testgen-r3 | java-testgen | True | 39569 | 1117 | 7988 | 0 | 0 | 16384 |

Baseline EVO token telemetry is **NOT_AVAILABLE** because baseline did not emit usage events; before context management used fixed char caps without token accounting.

## OpenCode token usage by task

`{
  "java-bugfix": {
    "input": 28996,
    "output": 5502,
    "cache_read": 392161,
    "total": 426659
  },
  "java-feature": {
    "input": 26485,
    "output": 11450,
    "cache_read": 460399,
    "total": 498334
  },
  "java-multimodule": {
    "input": 73928,
    "output": 28210,
    "cache_read": 658139,
    "total": 760277
  },
  "java-testgen": {
    "input": 84408,
    "output": 31298,
    "cache_read": 933455,
    "total": 1049161
  }
}`

## Task timing comparison (mean seconds)

| Task | Baseline EVO | Optimized EVO | OpenCode |
| --- | --- | --- | --- |
| java-bugfix | 30.615 | 31.826 | 53.267 |
| java-feature | 14.436 | 24.78 | 77.188 |
| java-multimodule | 33.894 | 46.533 | 217.933 |
| java-testgen | 25.159 | 53.88 | 247.779 |
