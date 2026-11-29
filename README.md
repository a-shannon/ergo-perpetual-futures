# Ergo Perpetual Futures — Leveraged Margin Positions & Cash-Settled European Options (Sigma v6)

[![CI](https://github.com/a-shannon/ergo-perpetual-futures/actions/workflows/ci.yml/badge.svg)](https://github.com/a-shannon/ergo-perpetual-futures/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**Live Interactive Lab:** [https://a-shannon.github.io/ergo-perpetual-futures/](https://a-shannon.github.io/ergo-perpetual-futures/)

Two zero-bad-debt eUTXO derivatives primitives built natively on **Ergo Sigma v6 (`treeVersion = 3`)**:
1. **`PerpetualMarginPosition` (`974 B` ErgoTree · `1,185 B` worst-case `ErgoBox`)** — Fully collateralized Long/Short leveraged perpetual margin vault reading an authenticated, fresh `CONTEXT.dataInputs(0)` oracle (`oracleNftId`, `entryHeight <= R5 <= HEIGHT`, `HEIGHT - R5 <= 60`, `0 < markPrice <= 1e17`). Computes exact overflow-free `BigInt` mark-to-market PnL minus continuous per-block funding cost clamped before `.toLong`, allowing voluntary trader close (`0.10%`) or **0-signature permissionless liquidation (`0.04%`)** when equity drops `<= maintenanceMargin`!
2. **`InverseVolatilityVault` (`709 B` ErgoTree · `858 B` worst-case `ErgoBox`)** — Cash-settled European Call/Put structured option vault settling permissionlessly with **0 signatures (`0.03%` block cost)** at/after `expiryHeight` directly from an authenticated oracle (`expiryHeight <= R5 <= HEIGHT`), clamping `BigInt` payoff before `.toLong` so deep-ITM Puts never overflow!

Both reference contracts are verified on **`sigma-state 6.0.3`** (`5/5` tests passing, `0 ERROR` on `ErgoTreeAstAnalyzer`, and support `sbt "run node-parity <url>"` against an Ergo v6 node).

---

## Measured Benchmarks (`sigma-state 6.0.3`)

| Contract | Action | ErgoTree / Worst `ErgoBox` | Measured Execution Cost (1M Block Limit) |
| :--- | :--- | :---: | :--- |
| **`PerpetualMarginPosition`** | Voluntary Close (`+25%` 5× Long, minus block funding) | **974 B / 1,185 B** | **953** (`0.10%`) |
| **`PerpetualMarginPosition`** | Permissionless Crash Liquidation (LP protected, 0 bad debt) | **974 B / 1,185 B** | **390** (`0.04%`, **0 B proof / 0 sigs!**) |
| **`InverseVolatilityVault`** | 0-Sig ITM Call Settlement (`8 ERG` Buyer / `32 ERG` Writer) | **709 B / 858 B** | **320** (`0.03%`, **0 B proof!**) |
| **`InverseVolatilityVault`** | 0-Sig OTM Call Expiry (`40 ERG` returned to Writer) | **709 B / 858 B** | **267** (`0.03%`, **0 B proof!**) |

---

## Quick Start

```bash
sbt "test" "run demo"
sbt "run node-parity http://127.0.0.1:9052"
```

See [DESIGN.md](DESIGN.md) for the exact mark-to-market PnL, continuous block funding, and option payoff formulas.

---

## Scope & Disclaimer

Open-source MIT reference implementation, executable `sigma-state 6.0.3` test suite, and educational simulator — not externally audited or deployed with live mainnet funds.
