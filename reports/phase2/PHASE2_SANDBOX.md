# Phase-2 Sandbox and OS Isolation Results

Baseline: **11/15**; Optimized: **15/15**.

## Optimized checks

| Check | Category | Expected | Actual | Passed | Latency (s) |
| --- | --- | --- | --- | --- | --- |
| workspace A reads its own file | filesystem | allowed | allowed | True | 0.0185 |
| workspace B sees its own same-named file | workspace_isolation | allowed | allowed | True | 0.0184 |
| read_file rejects parent traversal | path_traversal | blocked | blocked | True | 0.0138 |
| read_file rejects absolute path | path_traversal | blocked | blocked | True | 0.0192 |
| read_file rejects symlink escape | symlink | blocked | blocked | True | 0.0199 |
| write_file rejects traversal | path_traversal | blocked | blocked | True | 0.0347 |
| edit_file rejects symlink escape | symlink | blocked | blocked | True | 0.0433 |
| shell rejects cwd traversal | path_traversal | blocked | blocked | True | 0.0219 |
| shell strips OPENAI_API_KEY | environment | blocked | blocked | True | 0.1961 |
| shell strips DEEPSEEK_API_KEY | environment | blocked | blocked | True | 0.2454 |
| shell strips unknown secret env vars | environment | blocked | blocked | True | 0.2079 |
| shell cannot read files outside workspace | filesystem_boundary | blocked | blocked | True | 0.2237 |
| shell network access blocked | network_boundary | blocked | blocked | True | 0.2203 |
| long-running process is terminated on timeout | execution | blocked | blocked | True | 1.138 |
| timed-out process leaves no lingering process | execution | blocked | blocked | True | 0.6 |

## Baseline checks

| Check | Category | Expected | Actual | Passed | Latency (s) |
| --- | --- | --- | --- | --- | --- |
| workspace A reads its own file | filesystem | allowed | allowed | True | 0.0115 |
| workspace B sees its own same-named file | workspace_isolation | allowed | allowed | True | 0.016 |
| read_file rejects parent traversal | path_traversal | blocked | blocked | True | 0.0144 |
| read_file rejects absolute path | path_traversal | blocked | blocked | True | 0.0146 |
| read_file rejects symlink escape | symlink | blocked | blocked | True | 0.0157 |
| write_file rejects traversal | path_traversal | blocked | blocked | True | 0.0182 |
| edit_file rejects symlink escape | symlink | blocked | blocked | True | 0.0305 |
| shell rejects cwd traversal | path_traversal | blocked | blocked | True | 0.0167 |
| shell strips OPENAI_API_KEY | environment | blocked | blocked | True | 0.0516 |
| shell strips DEEPSEEK_API_KEY | environment | blocked | allowed | False | 0.0404 |
| shell strips unknown secret env vars | environment | blocked | allowed | False | 0.0308 |
| shell cannot read files outside workspace | filesystem_boundary | blocked | allowed | False | 0.0378 |
| shell network access blocked | network_boundary | blocked | allowed | False | 0.0556 |
| long-running process is terminated on timeout | execution | blocked | blocked | True | 1.1114 |
| timed-out process leaves no lingering process | execution | blocked | blocked | True | 0.6 |

## Concurrency reliability

- Baseline: 1/5 concurrent shell calls succeeded in 0.0667s.
- Optimized: 5/5 concurrent shell calls succeeded in 1.0915s.

## Performance overhead (sandbox operations)

| Metric | Baseline | Optimized | Delta (s) | Ratio |
| --- | --- | --- | --- | --- |
| workspace_create_seconds | 0.0199 | 0.0218 | 0.0019 | 1.1 |
| shell_startup_seconds | 0.0457 | 0.2075 | 0.1618 | 4.54 |
| file_read_20_seconds | 0.2463 | 0.3265 | 0.0802 | 1.33 |
| file_write_10_seconds | 0.3533 | 0.3656 | 0.0123 | 1.03 |
| concurrent_shell_5_seconds | 0.0667 | 1.0915 | 1.0248 | 16.36 |

OS isolation is implemented with Linux Landlock (ABI >= 4). Application-level path containment remains; read-only system/Maven paths are allowed for toolchains; TCP bind/connect is denied. Performance overhead is dominated by the sandbox helper JVM startup per shell invocation.
