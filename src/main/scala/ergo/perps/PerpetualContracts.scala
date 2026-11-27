package ergo.perps

import org.ergoplatform.ErgoAddressEncoder
import sigma.Extensions.ArrayOps
import sigma.VersionContext
import sigma.ast.ErgoTree
import sigma.ast.syntax._
import sigma.compiler.SigmaCompiler
import sigma.compiler.ir.CompiletimeIRContext
import sigma.data.CAnyValue
import sigma.serialization.ErgoTreeSerializer
import sigmastate.interpreter.Interpreter.ScriptEnv

/**
  * Collateralized Perpetual Margin Positions & Cash-Settled European Options on Ergo Sigma v6 (`treeVersion = 3`).
  *
  * Two plain-purpose derivatives contracts:
  *   1. `PerpetualMarginPositionScript`:
  *        Fully collateralized Long/Short perpetual margin vault reading authenticated `CONTEXT.dataInputs(0)` oracle
  *        (`oracleNftId`, freshness `R5 >= entryHeight`). Computes exact `BigInt` mark-to-market PnL minus continuous
  *        per-block funding cost (`(HEIGHT - entryHeight) * fundingPerBlock`).
  *        - Trader closes voluntarily (`mode == 0L`, `proveDlog(traderPk)`): receives exact equity, returning the rest to LP.
  *        - Permissionless keeper liquidation (`mode == 1L`, 0 sigs!) once equity drops `<= maintenanceMargin`, paying
  *          bounded keeper reward while returning remaining collateral strictly to LP (zero bad debt!).
  *   2. `InverseVolatilityVaultScript`:
  *        Zero-counterparty-risk European Cash-Settled Call/Put Option vault settling permissionlessly at/after
  *        `expiryHeight` with 0 signatures directly from authenticated `CONTEXT.dataInputs(0)` oracle (`R5 >= expiryHeight`).
  */
object PerpetualContracts {

  def compileV6(source: String, env: ScriptEnv = Map.empty): (ErgoTree, Array[Byte]) = {
    VersionContext.withVersions(VersionContext.V6SoftForkVersion, VersionContext.V6SoftForkVersion) {
      implicit val IR: CompiletimeIRContext = new CompiletimeIRContext
      val compiler = SigmaCompiler(ErgoAddressEncoder.MainnetNetworkPrefix)
      val compiled = compiler.compile(env, source)
      val prop     = compiled.buildTree.asSigmaProp
      val header   = ErgoTree.headerWithVersion(ErgoTree.ConstantSegregationHeader, VersionContext.V6SoftForkVersion)
      val tree     = ErgoTree.fromProposition(header, prop)
      val bytes    = ErgoTreeSerializer.DefaultSerializer.serializeErgoTree(tree)
      (tree, bytes)
    }
  }

  def p2sAddress(tree: ErgoTree, mainnet: Boolean): String = {
    val prefix = if (mainnet) ErgoAddressEncoder.MainnetNetworkPrefix else ErgoAddressEncoder.TestnetNetworkPrefix
    ErgoAddressEncoder(prefix).fromProposition(tree).get.toString
  }

  // =================================================================================================
  // 1. PERPETUAL MARGIN POSITION (Long/Short Leveraged PnL + Continuous Block Funding + 0-Sig Liq)
  // =================================================================================================
  val PerpetualMarginPositionScript: String =
    """{
      |  // SELF.value = traderMargin + lpReserve (fully funded worst-case payout!)
      |  // R4: GroupElement — `traderPk`
      |  // R5: Coll(traderPayHash, lpPayHash)
      |  // R6: Coll(isLong, entryPrice, notionalErg, traderMargin, maintMargin, entryHeight, fundingPerBlockNano, keeperBonus, maxTxFee)
      |  val traderPk   = SELF.R4[GroupElement].get
      |  val hashes     = SELF.R5[Coll[Coll[Byte]]].get
      |  val cfg        = SELF.R6[Coll[Long]].get
      |
      |  val cfgOk      = hashes.size == 2 && cfg.size == 9 && CONTEXT.dataInputs.size >= 1 && OUTPUTS.size >= 1
      |  val traderHash = hashes(0)
      |  val lpHash     = hashes(1)
      |  val isLong     = cfg(0)
      |  val entryPrice = cfg(1)
      |  val notional   = cfg(2)
      |  val margin     = cfg(3)
      |  val maintMarg  = cfg(4)
      |  val entryH     = cfg(5)
      |  val fundPerBlk = cfg(6)
      |  val keeperBon  = cfg(7)
      |  val maxFee     = cfg(8)
      |
      |  val oracle     = if (CONTEXT.dataInputs.size >= 1) CONTEXT.dataInputs(0) else SELF
      |  val oracleAuth =
      |    CONTEXT.dataInputs.size >= 1 &&
      |    oracle.tokens.size >= 1 &&
      |    oracle.tokens(0)._1 == oracleNftId &&
      |    oracle.tokens(0)._2 == 1L
      |  val markPrice  = oracle.R4[Long].getOrElse(0L)
      |  val oracleH    = oracle.R5[Long].getOrElse(0L)
      |  val oracleOk   = cfgOk && oracleAuth && markPrice > 0L && entryPrice > 0L && oracleH >= entryH
      |
      |  val elapsed    = if (HEIGHT.toLong > entryH) HEIGHT.toLong - entryH else 0L
      |  val funding    = elapsed * fundPerBlk
      |  // Linearized inverse-style PnL in ERG: notional * (mark - entry) / mark (flipped for Short)
      |  val priceDiff  = if (isLong == 1L) markPrice - entryPrice else entryPrice - markPrice
      |  val rawPnl     = if (markPrice > 0L) (notional.toBigInt * priceDiff.toBigInt / markPrice.toBigInt).toLong else 0L
      |  val rawEquity  = margin + rawPnl - funding
      |  val clampedEq  =
      |    if (rawEquity <= 0L) 0L
      |    else if (rawEquity >= SELF.value - maxFee) SELF.value - maxFee
      |    else rawEquity
      |
      |  val mode = getVar[Long](0).getOrElse(1L)
      |
      |  // Branch 0: Trader Voluntary Close (receives clampedEq, returns rest strictly to LP with R4 == SELF.id!)
      |  val closeStateOk = if (oracleOk && mode == 0L && clampedEq > maintMarg && OUTPUTS.size >= 2) {
      |    val tOut   = OUTPUTS(0)
      |    val lpOut  = OUTPUTS(1)
      |    val lpDue  = SELF.value - clampedEq - maxFee
      |    blake2b256(tOut.propositionBytes) == traderHash &&
      |    tOut.value >= clampedEq &&
      |    tOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id &&
      |    blake2b256(lpOut.propositionBytes) == lpHash &&
      |    lpOut.value >= lpDue &&
      |    lpOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id
      |  } else false
      |
      |  // Branch 1: Permissionless 0-Sig Liquidation when equity <= maintenanceMargin (0 bad debt to LP!)
      |  val isLiquidate = if (oracleOk && mode == 1L && clampedEq <= maintMarg) {
      |    val lpOut = OUTPUTS(0)
      |    val lpMin = SELF.value - keeperBon - maxFee
      |    blake2b256(lpOut.propositionBytes) == lpHash &&
      |    lpOut.value >= lpMin &&
      |    lpOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id
      |  } else false
      |
      |  (sigmaProp(closeStateOk) && proveDlog(traderPk)) || sigmaProp(isLiquidate)
      |}""".stripMargin

  // =================================================================================================
  // 2. INVERSE VOLATILITY VAULT (0-Sig Cash-Settled European Call / Put Structured Option)
  // =================================================================================================
  val InverseVolatilityVaultScript: String =
    """{
      |  // R4: Coll(buyerPayHash, writerPayHash)
      |  // R5: Coll(isCall, strikePrice, notionalErg, expiryHeight, maxSettleFee)
      |  val hashes   = SELF.R4[Coll[Coll[Byte]]].get
      |  val cfg      = SELF.R5[Coll[Long]].get
      |  val cfgOk    = hashes.size == 2 && cfg.size == 5 && CONTEXT.dataInputs.size >= 1 && OUTPUTS.size >= 1
      |
      |  val buyerH   = hashes(0)
      |  val writerH  = hashes(1)
      |  val isCall   = cfg(0)
      |  val strike   = cfg(1)
      |  val notional = cfg(2)
      |  val expiryH  = cfg(3)
      |  val maxFee   = cfg(4)
      |
      |  val isSettle = if (cfgOk && HEIGHT.toLong >= expiryH) {
      |    val oracle = CONTEXT.dataInputs(0)
      |    val oAuth  = oracle.tokens.size >= 1 && oracle.tokens(0)._1 == oracleNftId && oracle.tokens(0)._2 == 1L
      |    val spot   = oracle.R4[Long].getOrElse(0L)
      |    val oH     = oracle.R5[Long].getOrElse(0L)
      |    if (oAuth && spot > 0L && oH >= expiryH) {
      |      val diff      = if (isCall == 1L) spot - strike else strike - spot
      |      val rawPayoff = if (diff > 0L) (notional.toBigInt * diff.toBigInt / spot.toBigInt).toLong else 0L
      |      val capPayoff = if (rawPayoff > SELF.value - maxFee) SELF.value - maxFee else rawPayoff
      |      val writerDue = SELF.value - capPayoff - maxFee
      |      if (capPayoff == 0L) {
      |        // Out-of-the-money: 100% of collateral returns cleanly to Option Writer!
      |        val wOut = OUTPUTS(0)
      |        blake2b256(wOut.propositionBytes) == writerH &&
      |        wOut.value >= SELF.value - maxFee &&
      |        wOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id
      |      } else if (writerDue <= 1000000L) {
      |        // Deep in-the-money hitting max payout cap: 100% goes to Option Buyer!
      |        val bOut = OUTPUTS(0)
      |        blake2b256(bOut.propositionBytes) == buyerH &&
      |        bOut.value >= SELF.value - maxFee &&
      |        bOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id
      |      } else if (OUTPUTS.size >= 2) {
      |        // Partial in-the-money: exact intrinsic payoff to Buyer + remaining principal to Writer!
      |        val bOut = OUTPUTS(0)
      |        val wOut = OUTPUTS(1)
      |        blake2b256(bOut.propositionBytes) == buyerH &&
      |        bOut.value >= capPayoff &&
      |        bOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id &&
      |        blake2b256(wOut.propositionBytes) == writerH &&
      |        wOut.value >= writerDue &&
      |        wOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id
      |      } else false
      |    } else false
      |  } else false
      |
      |  sigmaProp(isSettle)
      |}""".stripMargin

  def oracleEnv(oracleNftId: Array[Byte]): ScriptEnv =
    Map("oracleNftId" -> CAnyValue(oracleNftId.toColl))
}
