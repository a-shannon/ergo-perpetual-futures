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

  def compileV6(source: String, env: ScriptEnv = Map.empty): (ErgoTree, Array[Byte]) =
    this.synchronized {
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
      |  val traderPkOpt = SELF.R4[GroupElement]
      |  val hashes      = SELF.R5[Coll[Coll[Byte]]].getOrElse(Coll[Coll[Byte]]())
      |  val cfg         = SELF.R6[Coll[Long]].getOrElse(Coll[Long]())
      |
      |  val shapeOk     =
      |    traderPkOpt.isDefined &&
      |    hashes.size == 2 &&
      |    hashes(0).size == 32 &&
      |    hashes(1).size == 32 &&
      |    cfg.size == 9 &&
      |    CONTEXT.dataInputs.size >= 1 &&
      |    OUTPUTS.size >= 1
      |
      |  val traderHash  = if (shapeOk) hashes(0) else Coll[Byte]()
      |  val lpHash      = if (shapeOk) hashes(1) else Coll[Byte]()
      |  val isLong      = if (shapeOk) cfg(0) else -1L
      |  val entryPrice  = if (shapeOk) cfg(1) else 0L
      |  val notional    = if (shapeOk) cfg(2) else 0L
      |  val margin      = if (shapeOk) cfg(3) else 0L
      |  val maintMarg   = if (shapeOk) cfg(4) else 0L
      |  val entryH      = if (shapeOk) cfg(5) else 0L
      |  val fundPerBlk  = if (shapeOk) cfg(6) else -1L
      |  val keeperBon   = if (shapeOk) cfg(7) else -1L
      |  val maxFee      = if (shapeOk) cfg(8) else -1L
      |
      |  val cfgOk =
      |    shapeOk &&
      |    (isLong == 0L || isLong == 1L) &&
      |    entryPrice > 0L &&
      |    notional > 0L &&
      |    margin > 0L &&
      |    maintMarg >= 0L &&
      |    maintMarg < margin &&
      |    entryH >= 0L &&
      |    fundPerBlk >= 0L &&
      |    keeperBon >= 0L &&
      |    maxFee >= 0L &&
      |    (maxFee.toBigInt + keeperBon.toBigInt) < SELF.value.toBigInt
      |
      |  val mode = getVar[Long](0).getOrElse(1L)
      |
      |  // outcomeCode: 1L = valid voluntary close (requires proveDlog(traderPk)), 2L = valid 0-sig liquidation, 0L = reject
      |  val outcomeCode = if (cfgOk && (mode == 0L || mode == 1L)) {
      |    val oracle     = CONTEXT.dataInputs(0)
      |    val oracleAuth =
      |      oracle.tokens.size >= 1 &&
      |      oracle.tokens(0)._1 == oracleNftId &&
      |      oracle.tokens(0)._2 == 1L
      |    val markPrice  = oracle.R4[Long].getOrElse(0L)
      |    val oracleH    = oracle.R5[Long].getOrElse(-1L)
      |    val oracleOk   =
      |      oracleAuth &&
      |      markPrice > 0L &&
      |      markPrice <= 100000000000000000L &&
      |      oracleH >= entryH &&
      |      oracleH <= HEIGHT.toLong &&
      |      (HEIGHT.toLong - oracleH) <= 60L
      |
      |    if (oracleOk) {
      |      val elapsed      = if (HEIGHT.toLong > entryH) HEIGHT.toLong - entryH else 0L
      |      val fundingBig   = elapsed.toBigInt * fundPerBlk.toBigInt
      |      val priceDiffBig = if (isLong == 1L) markPrice.toBigInt - entryPrice.toBigInt else entryPrice.toBigInt - markPrice.toBigInt
      |      val rawPnlBig    = (notional.toBigInt * priceDiffBig) / markPrice.toBigInt
      |      val rawEquityBig = margin.toBigInt + rawPnlBig - fundingBig
      |      val maxPayout    = SELF.value - maxFee
      |      val clampedEq    =
      |        if (rawEquityBig <= 0.toBigInt) 0L
      |        else if (rawEquityBig >= maxPayout.toBigInt) maxPayout
      |        else rawEquityBig.toLong
      |
      |      if (mode == 0L && clampedEq > maintMarg) {
      |        val tOut  = OUTPUTS(0)
      |        val lpDue = maxPayout - clampedEq
      |        val traderOutOk =
      |          blake2b256(tOut.propositionBytes) == traderHash &&
      |          tOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id
      |        val splitOk =
      |          if (lpDue < 1000000L) {
      |            traderOutOk && tOut.value >= maxPayout
      |          } else if (OUTPUTS.size >= 2) {
      |            val lpOut = OUTPUTS(1)
      |            traderOutOk &&
      |            tOut.value >= clampedEq &&
      |            blake2b256(lpOut.propositionBytes) == lpHash &&
      |            lpOut.value >= lpDue &&
      |            lpOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id
      |          } else false
      |        if (splitOk) 1L else 0L
      |      } else if (mode == 1L && clampedEq <= maintMarg) {
      |        val lpOut = OUTPUTS(0)
      |        val lpMin = SELF.value - keeperBon - maxFee
      |        val liqOk =
      |          blake2b256(lpOut.propositionBytes) == lpHash &&
      |          lpOut.value >= lpMin &&
      |          lpOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id
      |        if (liqOk) 2L else 0L
      |      } else 0L
      |    } else 0L
      |  } else 0L
      |
      |  val closeProp = if (outcomeCode == 1L && traderPkOpt.isDefined) {
      |    val traderPk = traderPkOpt.get
      |    sigmaProp(traderPk != groupGenerator.exp(0.toBigInt)) && proveDlog(traderPk)
      |  } else sigmaProp(false)
      |
      |  closeProp || sigmaProp(outcomeCode == 2L)
      |}""".stripMargin

  // =================================================================================================
  // 2. INVERSE VOLATILITY VAULT (0-Sig Cash-Settled European Call / Put Structured Option)
  // =================================================================================================
  val InverseVolatilityVaultScript: String =
    """{
      |  // R4: Coll(buyerPayHash, writerPayHash)
      |  // R5: Coll(isCall, strikePrice, notionalErg, expiryHeight, maxSettleFee)
      |  val hashes  = SELF.R4[Coll[Coll[Byte]]].getOrElse(Coll[Coll[Byte]]())
      |  val cfg     = SELF.R5[Coll[Long]].getOrElse(Coll[Long]())
      |  val shapeOk =
      |    hashes.size == 2 &&
      |    hashes(0).size == 32 &&
      |    hashes(1).size == 32 &&
      |    cfg.size == 5 &&
      |    CONTEXT.dataInputs.size >= 1 &&
      |    OUTPUTS.size >= 1
      |
      |  val buyerH   = if (shapeOk) hashes(0) else Coll[Byte]()
      |  val writerH  = if (shapeOk) hashes(1) else Coll[Byte]()
      |  val isCall   = if (shapeOk) cfg(0) else -1L
      |  val strike   = if (shapeOk) cfg(1) else 0L
      |  val notional = if (shapeOk) cfg(2) else 0L
      |  val expiryH  = if (shapeOk) cfg(3) else 0L
      |  val maxFee   = if (shapeOk) cfg(4) else -1L
      |  val cfgOk    =
      |    shapeOk &&
      |    (isCall == 0L || isCall == 1L) &&
      |    strike > 0L &&
      |    notional > 0L &&
      |    expiryH > 0L &&
      |    maxFee >= 0L &&
      |    maxFee < SELF.value
      |
      |  val isSettle = if (cfgOk && HEIGHT.toLong >= expiryH) {
      |    val oracle = CONTEXT.dataInputs(0)
      |    val oAuth  = oracle.tokens.size >= 1 && oracle.tokens(0)._1 == oracleNftId && oracle.tokens(0)._2 == 1L
      |    val spot   = oracle.R4[Long].getOrElse(0L)
      |    val oH     = oracle.R5[Long].getOrElse(-1L)
      |    if (oAuth && spot > 0L && spot <= 100000000000000000L && oH >= expiryH && oH <= HEIGHT.toLong) {
      |      val diffBig      = if (isCall == 1L) spot.toBigInt - strike.toBigInt else strike.toBigInt - spot.toBigInt
      |      val rawPayoffBig = if (diffBig > 0.toBigInt) (notional.toBigInt * diffBig) / spot.toBigInt else 0.toBigInt
      |      val maxPayout    = SELF.value - maxFee
      |      val capPayoff    = if (rawPayoffBig >= maxPayout.toBigInt) maxPayout else rawPayoffBig.toLong
      |      val writerDue    = maxPayout - capPayoff
      |      if (capPayoff == 0L) {
      |        // Out-of-the-money: 100% of collateral returns cleanly to Option Writer!
      |        val wOut = OUTPUTS(0)
      |        blake2b256(wOut.propositionBytes) == writerH &&
      |        wOut.value >= maxPayout &&
      |        wOut.R4[Coll[Byte]].getOrElse(Coll[Byte]()) == SELF.id
      |      } else if (writerDue <= 1000000L) {
      |        // Deep in-the-money hitting max payout cap: 100% goes to Option Buyer!
      |        val bOut = OUTPUTS(0)
      |        blake2b256(bOut.propositionBytes) == buyerH &&
      |        bOut.value >= maxPayout &&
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
