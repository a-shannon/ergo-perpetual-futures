# Ergo Perpetual Futures — Leveraged Margin Positions & Cash-Settled European Options (Sigma v6)

[![CI](https://github.com/a-shannon/ergo-perpetual-futures/actions/workflows/ci.yml/badge.svg)](https://github.com/a-shannon/ergo-perpetual-futures/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

**Live Interactive Lab:** [https://a-shannon.github.io/ergo-perpetual-futures/](https://a-shannon.github.io/ergo-perpetual-futures/)

Two zero-bad-debt eUTXO derivatives primitives built natively on **Ergo Sigma v6 (`treeVersion = 3`)**:
1. **`PerpetualMarginPosition` (`604 B`)** — Fully collateralized Long/Short leveraged perpetual margin vault reading an authenticated `CONTEXT.dataInputs(0)` oracle (`oracleNftId`, freshness `R5 >= entryHeight`). Computes exact `BigInt` mark-to-market PnL minus continuous per-block funding cost (`(HEIGHT - entryHeight) * fundingPerBlock`), allowing voluntary trader close (`0.07%`) or **0-signature permissionless liquidation (`0.03%`)** when equity drops `<= maintenanceMargin`!
2. **`InverseVolatilityVault` (`529 B`)** — Cash-settled European Call/Put structured option vault that settles permissionlessly with **0 signatures (`0.02%` block cost)** at/after `expiryHeight` directly from the authenticated oracle box, paying exact intrinsic payoff to the buyer and returning remaining principal to the writer with zero default risk!

Both reference contracts are verified **100% byte-for-byte** against the official Ergo v6 reference node (`ergo-6.0.3.jar`).

---

## Measured Benchmarks (`sigma-state 6.0.3` / `ergo-6.0.3.jar`)

| Contract | Action | ErgoTree Size | Measured Execution Cost (1M Block Limit) |
| :--- | :--- | :---: | :--- |
| **`PerpetualMarginPosition`** | Voluntary Close (`+25%` 5× Long, minus block funding) | **604 B** | **705** (`0.07%`) |
| **`PerpetualMarginPosition`** | Permissionless Crash Liquidation (LP protected, 0 bad debt) | **604 B** | **261** (`0.03%`, **0 B proof / 0 sigs!**) |
| **`InverseVolatilityVault`** | 0-Sig ITM Call Settlement (`8 ERG` Buyer / `32 ERG` Writer) | **529 B** | **242** (`0.02%`, **0 B proof!**) |
| **`InverseVolatilityVault`** | 0-Sig OTM Call Expiry (`40 ERG` returned to Writer) | **529 B** | **181** (`0.02%`, **0 B proof!**) |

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
