# Tool Evaluation

Tool catalog: **26 tools** in isolated EVO-Code server.

Checks: **15/15 passed** (success rate 1).

Latency median/min/max (s): 0.0424 / 0 / 3.1581.

## Catalog

| Tool | Read-only | Scope | Description |
| --- | --- | --- | --- |
| delegate_task | False | WORKSPACE | Delegate one or more bounded engineering subtasks to specialist sub-agents with distinct roles (and optionally distinct models). Supply a single 'task' (plus optional 'role') or a 'tasks' array of {"task","role","providerId","modelId","dependencies","ownsFiles"} to run several subtasks concurrently. Returns a structured result (or an array of results). Roles: ANALYZER, ARCHITECT, PLANNER, REVIEWER, TESTER, DOCUMENTER, MAIN. |
| git_commit | False | REPOSITORY | Commit all working-tree changes of a workspace repository. Requires a writable repository and an explicit commit message. |
| edit_file | False | WORKSPACE | Replace an exact text block inside a workspace file. Fails when the old text occurs zero or more than once. |
| run_tests | False | REPOSITORY | Run the test suite of a workspace repository and report success or failure. |
| write_file | False | WORKSPACE | Create or overwrite a text file inside the workspace. |
| pde_validate_tycho | True | REPOSITORY | Validate a module's pom.xml for Tycho usage: packaging, tycho-maven-plugin and a target-platform reference. Reports concrete issues. |
| java_analyze_imports | True | REPOSITORY | Analyze the imports of a Java source file: resolution status and usage counts (unused and unresolved imports are reported). |
| pde_inspect_bundle | True | REPOSITORY | Inspect an OSGi/Eclipse plugin bundle: manifest headers, imported and exported packages, extension points and extensions. |
| java_ast_summary | True | REPOSITORY | Parse a Java source file with type resolution and report its types, methods, fields, imports and method calls. |
| git_status | True | REPOSITORY | Report git state of a workspace repository: branch, cleanliness, changed files. |
| read_file | True | WORKSPACE | Read a text file inside the workspace (bounded size). |
| list_files | True | WORKSPACE | List files and directories in the workspace (bounded). |
| java_resolve_type | True | REPOSITORY | Resolve a type by (fully qualified) name in a repository project and report its kind, superclass, interfaces, source location and methods. |
| java_rename | False | REPOSITORY | Rename a Java type, method or field with reference updating and verify the result with compiler diagnostics. |
| java_get_diagnostics | True | REPOSITORY | Compile all sources of a Java module with the Eclipse compiler and report errors and warnings (real dependency checking). |
| java_type_hierarchy | True | REPOSITORY | Report the supertype and subtype hierarchies of a type. |
| java_call_hierarchy | True | REPOSITORY | Report the callers of a method in a Java source file. |
| search_code | True | WORKSPACE | Search file contents in the workspace with a regular expression (bounded). |
| git_diff | True | REPOSITORY | Unified diff of a repository's uncommitted changes. |
| java_project_structure | True | REPOSITORY | Discover Java projects (Maven modules, Eclipse projects, OSGi bundles) in a repository and report their structure and classpath. |
| run_build | False | REPOSITORY | Build a workspace repository with its detected build technology (Maven/Gradle wrapper preferred) and report success or failure with log output. |
| java_find_implementations | True | REPOSITORY | Find all implementors of an interface type (or a method of it). |
| shell | False | WORKSPACE | Execute a shell command inside the workspace (bounded, cancellable). Potentially destructive; results are audited. |
| pde_analyze_dependencies | True | WORKSPACE | Resolve OSGi package imports against all exported packages of the workspace bundles and report unresolved imports per bundle. |
| java_analyze_dependencies | True | REPOSITORY | Analyze the dependencies of a Java module: Maven dependencies, reactor modules and (for OSGi bundles) manifest imports/exports. |
| java_find_references | True | REPOSITORY | Find all references to a type or method in a repository project. |

## Checks

| Tool | Category | Expected | Actual | Outcome | Latency (s) | Error |
| --- | --- | --- | --- | --- | --- | --- |
| read_file | file | ok | ok | pass | 0.0518 |  |
| read_file | file/error | error | error | pass | 0.0186 | No such file: does-not-exist.txt |
| write_file | file | ok | ok | pass | 0.0354 |  |
| edit_file | file | ok | ok | pass | 0.0284 |  |
| edit_file | file/error | error | error | pass | 0.0255 | oldText not found in src/notes.txt |
| search_code | search | ok | ok | pass | 0.0377 |  |
| list_files | exploration | ok | ok | pass | 0.0239 |  |
| shell | terminal | ok | ok | pass | 0.0457 |  |
| shell | terminal/error | error | error | pass | 0.0457 | Command exited with code 7: exit 7  |
| shell | terminal/timeout | error | error | pass | 1.1059 | Command timed out after 1s: sleep 5 |
| git_status | git | ok | ok | pass | 3.1581 |  |
| git_diff | git | ok | ok | pass | 0.0424 |  |
| run_build | build | ok | ok | pass | 1.8391 |  |
| run_tests | test | ok | ok | pass | 1.9643 |  |
| shell | validation | error | error | pass | 0 |  |

## Multi-tool workflow

`search_read_edit_build` passed=True in 1.894s.

## Comparison notes

OpenCode was exercised via full agent runs with the same MIMO model; observed tool events: `{"read": {"calls": 27, "completed": 27}, "shell": {"calls": 71, "completed": 71}, "glob": {"calls": 6, "completed": 6}, "execute": {"calls": 3, "completed": 3}, "grep": {"calls": 3, "completed": 3}, "generate_image": {"calls": 1, "completed": 1}, "subagent": {"calls": 1, "completed": 0}}`. A standalone OpenCode tool matrix was not measured, so OpenCode tool domain score is partial-coverage observed event completion rate only; Codex/Claude unavailable; Aider not tested.
