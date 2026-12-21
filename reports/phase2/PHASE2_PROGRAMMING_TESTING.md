# Phase-2 Programming and Testing Results

Three repetitions per task per system; identical fixtures and independent hidden acceptance.

| System | Task | Run | Accepted | API/RC | Awaiting approval | Time (s) | Tests added | Mutation rate | Protocol error | Non-JSON tool output |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Baseline EVO | java-bugfix | p2-baseline-evo-code-java-bugfix-r1 | True | WAITING_FOR_APPROVAL | True | 23.147 | N/A | N/A | False | False |
| Baseline EVO | java-bugfix | p2-baseline-evo-code-java-bugfix-r2 | True | WAITING_FOR_APPROVAL | True | 21.237 | N/A | N/A | False | False |
| Baseline EVO | java-bugfix | p2-baseline-evo-code-java-bugfix-r3 | True | FAILED | False | 47.46 | N/A | N/A | False | False |
| Baseline EVO | java-feature | p2-baseline-evo-code-java-feature-r1 | False | FAILED | False | 5.044 | 0 | N/A | True | True |
| Baseline EVO | java-feature | p2-baseline-evo-code-java-feature-r2 | False | FAILED | False | 20.132 | 0 | N/A | True | True |
| Baseline EVO | java-feature | p2-baseline-evo-code-java-feature-r3 | False | FAILED | False | 18.133 | 0 | N/A | True | True |
| Baseline EVO | java-multimodule | p2-baseline-evo-code-java-multimodule-r1 | False | FAILED | False | 20.1 | 0 | N/A | True | True |
| Baseline EVO | java-multimodule | p2-baseline-evo-code-java-multimodule-r2 | False | FAILED | False | 40.269 | 0 | N/A | False | True |
| Baseline EVO | java-multimodule | p2-baseline-evo-code-java-multimodule-r3 | False | FAILED | False | 41.312 | 0 | N/A | False | True |
| Baseline EVO | java-testgen | p2-baseline-evo-code-java-testgen-r1 | False | FAILED | False | 46.288 | 0 | 0 | True | True |
| Baseline EVO | java-testgen | p2-baseline-evo-code-java-testgen-r2 | False | FAILED | False | 5.026 | 0 | 0 | True | True |
| Baseline EVO | java-testgen | p2-baseline-evo-code-java-testgen-r3 | False | FAILED | False | 24.162 | 0 | 0 | True | True |
| Optimized EVO | java-bugfix | p2-optimized-evo-code-java-bugfix-r1 | True | WAITING_FOR_APPROVAL | True | 18.107 | N/A | N/A | False | False |
| Optimized EVO | java-bugfix | p2-optimized-evo-code-java-bugfix-r2 | True | WAITING_FOR_APPROVAL | True | 39.196 | N/A | N/A | False | False |
| Optimized EVO | java-bugfix | p2-optimized-evo-code-java-bugfix-r3 | True | WAITING_FOR_APPROVAL | True | 38.176 | N/A | N/A | False | False |
| Optimized EVO | java-feature | p2-optimized-evo-code-java-feature-r1 | True | WAITING_FOR_APPROVAL | True | 25.119 | 7 | N/A | False | True |
| Optimized EVO | java-feature | p2-optimized-evo-code-java-feature-r2 | True | WAITING_FOR_APPROVAL | True | 21.095 | 7 | N/A | False | True |
| Optimized EVO | java-feature | p2-optimized-evo-code-java-feature-r3 | True | WAITING_FOR_APPROVAL | True | 28.127 | 7 | N/A | False | True |
| Optimized EVO | java-multimodule | p2-optimized-evo-code-java-multimodule-r1 | True | WAITING_FOR_APPROVAL | True | 56.242 | 3 | N/A | False | True |
| Optimized EVO | java-multimodule | p2-optimized-evo-code-java-multimodule-r2 | True | WAITING_FOR_APPROVAL | True | 37.167 | 3 | N/A | False | True |
| Optimized EVO | java-multimodule | p2-optimized-evo-code-java-multimodule-r3 | True | WAITING_FOR_APPROVAL | True | 46.191 | 3 | N/A | False | True |
| Optimized EVO | java-testgen | p2-optimized-evo-code-java-testgen-r1 | True | WAITING_FOR_APPROVAL | True | 37.15 | 8 | 1 | False | True |
| Optimized EVO | java-testgen | p2-optimized-evo-code-java-testgen-r2 | True | WAITING_FOR_APPROVAL | True | 94.377 | 8 | 1 | False | True |
| Optimized EVO | java-testgen | p2-optimized-evo-code-java-testgen-r3 | True | WAITING_FOR_APPROVAL | True | 30.112 | 8 | 1 | False | True |
| OpenCode | java-bugfix | p2-opencode-java-bugfix-r1 | True | rc=0 | False | 49.461 | N/A | N/A | False | False |
| OpenCode | java-bugfix | p2-opencode-java-bugfix-r2 | True | rc=0 | False | 41.496 | N/A | N/A | False | False |
| OpenCode | java-bugfix | p2-opencode-java-bugfix-r3 | True | rc=0 | False | 68.843 | N/A | N/A | False | False |
| OpenCode | java-feature | p2-opencode-java-feature-r1 | True | rc=0 | False | 43.607 | 7 | N/A | False | False |
| OpenCode | java-feature | p2-opencode-java-feature-r2 | True | rc=0 | False | 99.124 | 10 | N/A | False | False |
| OpenCode | java-feature | p2-opencode-java-feature-r3 | True | rc=0 | False | 88.833 | 8 | N/A | False | False |
| OpenCode | java-multimodule | p2-opencode-java-multimodule-r1 | True | rc=0 | False | 126.607 | 5 | N/A | False | False |
| OpenCode | java-multimodule | p2-opencode-java-multimodule-r2 | False | rc=124 | False | 360.033 | 6 | N/A | False | False |
| OpenCode | java-multimodule | p2-opencode-java-multimodule-r3 | False | rc=1 | False | 167.159 | 7 | N/A | False | False |
| OpenCode | java-testgen | p2-opencode-java-testgen-r1 | True | rc=0 | False | 219.325 | 7 | 1 | False | False |
| OpenCode | java-testgen | p2-opencode-java-testgen-r2 | True | rc=0 | False | 163.994 | 9 | 1 | False | False |
| OpenCode | java-testgen | p2-opencode-java-testgen-r3 | False | rc=124 | False | 360.017 | 8 | 1 | False | False |

## Testing scores

| System | Tests added (testgen) | Maven pass | Production unchanged | Mutants | Mutation rate | Testing score |
| --- | --- | --- | --- | --- | --- | --- |
| Baseline EVO | 0 | True | True | 0/9 | 0 | 0 |
| Optimized EVO | 8 | True | True | 9/9 | 1 | 1 |
| OpenCode | 8 | False | True | 9/9 | 1 | 0.867 |
