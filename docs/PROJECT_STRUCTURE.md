# EVO-Code — Project Structure

Authoritative parent/aggregator: **`pom.xml` (repository root)** — `eu.kalafatic.evocode.parent` 2.6.11-SNAPSHOT

| Layer | Location | Notes |
|---|---|---|
| Repository root | `/home/petr/git/EVO-Code-121126` | Git root; parent POM at root |
| Build system | Maven + Tycho 4.0.8, `./mvnw` | Java 21 |
| Target platform | Eclipse 2024-03 SimRel | `targetplatform/eu.kalafatic.evocode.target/eu.kalafatic.evocode.target.target` |
| Feature | `features/eu.kalafatic.evocode.feature/feature.xml` | |
| Products | `product/eu.kalafatic.evocode.product/{evo-code.product, evo-code-headless.product}` | GUI RCP + headless server |
| Launch configs | `.launches/` (4 files) | EvoCode_RCP_Application, EvoCode_Headless_Server, EvoCode_Tests, EvoCode_Maven_Build |

## Reactor modules (13)

| Module | Role |
|---|---|
| targetplatform/eu.kalafatic.evocode.target | Target definition |
| plugins/eu.kalafatic.evocode.core | Core API |
| plugins/eu.kalafatic.evocode.repositories | JGit repository service |
| plugins/eu.kalafatic.evocode.config | Configuration (embedded jackson 2.20) |
| plugins/eu.kalafatic.evocode.client | Client (embeds + exports jackson packages) |
| plugins/eu.kalafatic.evocode.harness | Coding harness/execution |
| plugins/eu.kalafatic.evocode.java.tooling | JDT-based Java tooling (rename/search/refactoring) |
| plugins/eu.kalafatic.evocode.persistence | SQLite persistence (embedded sqlite-jdbc, slf4j) |
| plugins/eu.kalafatic.evocode.server | Headless HTTP server (embedded nanohttpd, jackson) |
| plugins/eu.kalafatic.evocode.ui | RCP UI |
| features/eu.kalafatic.evocode.feature | Feature |
| product/eu.kalafatic.evocode.product | Products (ui.rcp + server.headless) |
| tests/eu.kalafatic.evocode.tests | Test bundle (JUnit 5) |

Scripts: `scripts/build.sh`, `scripts/run-headless.sh`.
