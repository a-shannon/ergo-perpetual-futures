# Architecture & Payoff Formulas — Ergo Perpetual Futures

## 1. `PerpetualMarginPosition` (`604 B`)

- **Full-Collateral Solvency:** The vault locks `traderMargin + lpReserve` upfront, capping worst-case profit at `SELF.value - maxFee` so the counterparty LP can never suffer unbacked insolvency.
- **Exact On-Chain PnL & Continuous Block Funding:**
  - Authenticated `CONTEXT.dataInputs(0)` oracle (`tokens(0) == (oracleNftId, 1L)`, `R5 >= entryHeight`) supplies `markPrice`.
  - `rawPnl = floor(notional * (isLong ? mark - entry : entry - mark) / mark)` in `BigInt`.
  - `funding = (HEIGHT - entryHeight) * fundingPerBlockNano`.
  - `clampedEquity = clamp(margin + rawPnl - funding, 0, SELF.value - maxFee)`.
- **Voluntary Close (`mode == 0L`, `proveDlog(traderPk)`):** Allowed while `clampedEquity > maintMargin`, splitting `clampedEquity` to `traderPayHash` (`OUTPUTS(0)`) and remaining collateral to `lpPayHash` (`OUTPUTS(1)`), both bound to `R4 == SELF.id`.
- **Permissionless Liquidation (`mode == 1L`, default when `var 0` omitted):** Triggered with **0 signatures** as soon as `clampedEquity <= maintMargin`, delivering `>= SELF.value - keeperBonus - maxFee` directly to `lpPayHash` (`R4 == SELF.id`).

---

## 2. `InverseVolatilityVault` (`529 B`)

- **Cash-Settled European Call/Put (`HEIGHT >= expiryHeight`, 0 sigs):**
  - Reads `spot = oracle.R4[Long]` with `oracle.R5[Long] >= expiryHeight`.
  - `diff = isCall ? (spot - strike) : (strike - spot)`.
  - `payoff = diff > 0 ? min(floor(notional * diff / spot), SELF.value - maxFee) : 0`.
  - Automatically routes OTM (`payoff == 0`) 100% to `writerPayHash`, max-cap ITM 100% to `buyerPayHash`, and partial ITM cleanly split across `OUTPUTS(0)` (Buyer) & `OUTPUTS(1)` (Writer), all bound to `R4 == SELF.id`.
