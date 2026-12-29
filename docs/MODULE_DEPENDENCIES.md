# EVO-Code — Module Dependencies

```
targetplatform/eu.kalafatic.evocode.target
plugins/eu.kalafatic.evocode.core
plugins/eu.kalafatic.evocode.repositories  → core; org.eclipse.jgit
plugins/eu.kalafatic.evocode.config        → core; embedded jackson 2.20 (Bundle-ClassPath)
plugins/eu.kalafatic.evocode.client        → core; embeds + EXPORTS com.fasterxml.jackson.*
plugins/eu.kalafatic.evocode.harness       → core, config, repositories; embedded jackson
plugins/eu.kalafatic.evocode.java.tooling  → core, harness, repositories; org.eclipse.jdt.core(+manipulation), ltk.refactoring, core.resources/filebuffers/text
plugins/eu.kalafatic.evocode.persistence   → core; embedded sqlite-jdbc, slf4j-api, jackson
plugins/eu.kalafatic.evocode.server        → core, config, repositories, harness, persistence; embedded nanohttpd 2.3.1, jackson
plugins/eu.kalafatic.evocode.ui            → core, client; platform UI + jface.text
features/eu.kalafatic.evocode.feature      → all plugins
product/eu.kalafatic.evocode.product       → feature (2 products: evo-code.product, evo-code-headless.product)
tests/eu.kalafatic.evocode.tests           → all plugins; junit-jupiter [5.10.2,6.0.0), org.opentest4j, jgit, jdt.core
```

Notes: each jackson-using bundle embeds its own copy of jackson-annotations/core/databind 2.20; `client` additionally exports the jackson packages for `ui`/`tests`.
