# EVO-Code — Launch Guide

| Launch target | How | Notes |
|---|---|---|
| **Development** | Eclipse → `.launches/EvoCode_RCP_Application.launch` | PDE Runtime Workbench |
| **Debug** | Eclipse Debug Configurations (duplicate of RCP Application) | |
| **Headless server** | Eclipse `.launches/EvoCode_Headless_Server.launch` or `scripts/run-headless.sh` | |
| **Tests** | Eclipse `.launches/EvoCode_Tests.launch` | PDE JUnit |
| **Product (GUI, built)** | `product/eu.kalafatic.evocode.product/target/products/eu.kalafatic.evocode.ui.rcp/linux/gtk/x86_64/evo-code` | needs display |
| **Product (headless, built)** | `product/eu.kalafatic.evocode.product/target/products/eu.kalafatic.evocode.server.headless/linux/gtk/x86_64/evo-code-headless` | headless-capable |

UPM detects both built products (`Product: evo-code`, `Product: evo-code-headless`). GUI launches were not verified headlessly; both product launchers verified to exist and be executable after build.
