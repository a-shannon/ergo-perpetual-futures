# Architecture & Payoff Formulas — Ergo Perpetual Futures

## 1. `PerpetualMarginPosition` (`974 B` ErgoTree · `1,185 B` worst `ErgoBox`)

- **Full-Collateral Solvency & Two-Sided Bounds:** The vault locks `traderMargin + lpReserve` upfront, enforces two-sided bounds on `isLong ∈ {0,1}`, `entryPrice`, `notional`, `margin`, `0 <= maintMargin < margin`, `fundPerBlk >= 0`, `keeperBonus + maxFee < SELF.value`, and caps worst-case profit at `SELF.value - maxFee` so the counterparty LP can never suffer unbacked insolvency or bonus-drain.
- **Overflow-Free `BigInt` PnL & Fresh Oracle Window:**
  - Authenticated `CONTEXT.dataInputs(0)` oracle (`tokens(0) == (oracleNftId, 1L)`, `entryHeight <= R5 <= HEIGHT`, `HEIGHT - R5 <= 60`, `0 < markPrice <= 1e17`) supplies `markPrice`.
  - Computes `fundingBig`, `priceDiffBig`, `rawPnlBig`, and `rawEquityBig` entirely in `BigInt`, clamping to `[0, SELF.value - maxFee]` **before** `.toLong` so extreme crashes or short rallies never throw `ArithmeticException`.
- **Voluntary Close (`mode == 0L`, non-identity `proveDlog(traderPk)`):** Allowed while `clampedEquity > maintMargin`, splitting `clampedEquity` to `traderPayHash` (`OUTPUTS(0)`) and remaining collateral to `lpPayHash` (`OUTPUTS(1)`), both bound to `R4 == SELF.id` (automatically coalescing to single output when `lpDue < 0.001 ERG` dust floor).
- **Permissionless Liquidation (`mode == 1L`, default when `var 0` omitted):** Triggered with **0 signatures** as soon as `clampedEquity <= maintMargin`, delivering `>= SELF.value - keeperBonus - maxFee` directly to `lpPayHash` (`R4 == SELF.id`).

---

## 2. `InverseVolatilityVault` (`709 B` ErgoTree · `858 B` worst `ErgoBox`)

- **Cash-Settled European Call/Put (`HEIGHT >= expiryHeight`, 0 sigs):**
  - Enforces `isCall ∈ {0,1}`, `strike > 0`, `notional > 0`, `0 <= maxFee < SELF.value`, and reads `0 < spot <= 1e17` with `expiryHeight <= oracle.R5[Long] <= HEIGHT`.
  - Computes `diffBig` and `rawPayoffBig` in `BigInt`, clamping to `SELF.value - maxFee` before `.toLong` (eliminates deep-ITM Put `.toLong` overflow bricking).
  - Automatically routes OTM (`payoff == 0`) 100% to `writerPayHash`, max-cap ITM (`writerDue <= 0.001 ERG`) 100% to `buyerPayHash`, and partial ITM cleanly split across `OUTPUTS(0)` (Buyer) & `OUTPUTS(1)` (Writer), all bound to `R4 == SELF.id`.
