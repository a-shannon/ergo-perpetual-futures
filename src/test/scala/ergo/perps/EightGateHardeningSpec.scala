package ergo.perps

import org.ergoplatform.ErgoBox.{R4, R5, R6, TokenId}
import org.ergoplatform._
import org.ergoplatform.validation.ValidationRules
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import scorex.crypto.hash.Blake2b256
import scorex.util.{ModifierId, bytesToId}
import sigma.Extensions.ArrayOps
import sigma.{Colls, Header, VersionContext}
import sigma.ast._
import sigma.crypto.CryptoConstants
import sigma.data.{AvlTreeData, CGroupElement, Digest32Coll, SigmaLeaf}
import sigma.interpreter.{ContextExtension, ProverResult}
import sigmastate.crypto.DLogProtocol.DLogProverInput
import sigmastate.crypto.SigmaProtocolPrivateInput
import sigmastate.eval.CPreHeader

import java.nio.{ByteBuffer, ByteOrder}
import scala.util.{Failure, Success, Try}

class EightGateHardeningSpec extends AnyFlatSpec with Matchers {

  private val CostLimit: Long        = 1_000_000L
  private val OneErg: Long           = 1_000_000_000L
  private val DummyTxId: ModifierId  = bytesToId(Blake2b256.hash("PERPS_8GATE_TX".getBytes("UTF-8")))
  private val OracleNft: Array[Byte] = Blake2b256.hash("ERGO_PERPS_ORACLE_NFT_V1".getBytes("UTF-8"))

  private def tok(id: Array[Byte]): (TokenId, Long) = (Digest32Coll @@ id.toColl, 1L)
  private def be64(v: Long): Array[Byte] = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array()

  private def bytesColl(arrs: Seq[Array[Byte]]): Constant[SCollection[SCollection[SByte.type]]] =
    CollectionConstant[SCollection[SByte.type]](Colls.fromArray(arrs.map(_.toColl).toArray), SCollection(SByte))

  private def preHeader(h: Int): CPreHeader =
    CPreHeader(
      version = 3.toByte,
      parentId = Blake2b256.hash(be64(h.toLong)).toColl,
      timestamp = 1765300000000L + h.toLong * 120_000L,
      nBits = 19857408L,
      height = h,
      minerPk = CGroupElement(CryptoConstants.dlogGroup.generator),
      votes = Array[Byte](0, 0, 0).toColl
    )

  private def p2pkTree(dlog: DLogProverInput): ErgoTree =
    ErgoTree.fromProposition(
      ErgoTree.defaultHeaderWithVersion(VersionContext.V6SoftForkVersion),
      dlog.publicImage
    )

  private def verifySpend(
      inputBox: ErgoBox,
      outputs: IndexedSeq[ErgoBoxCandidate],
      height: Int,
      dataInputs: IndexedSeq[ErgoBox],
      ext: ContextExtension = ContextExtension.empty,
      secrets: Seq[SigmaProtocolPrivateInput[_ <: SigmaLeaf]] = Seq.empty
  ): Try[(Boolean, Long, Int)] = Try {
    VersionContext.withVersions(VersionContext.V6SoftForkVersion, VersionContext.V6SoftForkVersion) {
      val utx = new UnsignedErgoLikeTransaction(
        IndexedSeq(new UnsignedInput(inputBox.id, ext)),
        dataInputs.map(b => DataInput(b.id)),
        outputs
      )
      def ctxFor(tx: ErgoLikeTransactionTemplate[_ <: UnsignedInput]) =
        new ErgoLikeContext(
          AvlTreeData.dummy,
          Colls.emptyColl[Header],
          preHeader(height),
          dataInputs,
          IndexedSeq(inputBox),
          tx,
          0,
          ext,
          ValidationRules.currentSettings,
          CostLimit,
          0L,
          VersionContext.V6SoftForkVersion
        )
      val prover     = new SigmaPropProver(secrets)
      val verifier   = new SigmaPropVerifier() { override type CTX = ErgoLikeContext }
      val pres       = prover.prove(inputBox.ergoTree, ctxFor(utx), utx.messageToSign).get
      val pr         = ProverResult(pres.proof, ext)
      val stx        = utx.toSigned(IndexedSeq(pr))
      val (ok, cost) = verifier.verify(inputBox.ergoTree, ctxFor(stx), pr, stx.messageToSign).get
      (ok, cost, pres.proof.length)
    }
  }

  private def assertRejected(res: Try[(Boolean, Long, Int)], label: String): Unit = res match {
    case Success((true, cost, _)) => fail(s"SECURITY FAILURE [$label]: unexpectedly verified true (cost=$cost)")
    case Success((false, _, _))   => ()
    case Failure(_)               => ()
  }

  // =================================================================================================
  // SUITE 1: PerpetualMarginPosition — Stale/Future Oracle, BigInt PnL/Funding Overflow & Bounds
  // =================================================================================================
  "PerpetualMarginPosition (8-Gate Hardening)" should
    "reject stale/future oracles & invalid bounds, survive extreme crash/short BigInt PnL overflows, and handle max-profit cap cleanly" in {
      val (tree, _) = PerpetualContracts.compileV6(
        PerpetualContracts.PerpetualMarginPositionScript,
        PerpetualContracts.oracleEnv(OracleNft)
      )

      val traderSec  = DLogProverInput.random()
      val traderTree = p2pkTree(traderSec)
      val traderHash = Blake2b256.hash(traderTree.bytes)
      val lpTree     = p2pkTree(DLogProverInput.random())
      val lpHash     = Blake2b256.hash(lpTree.bytes)

      val h0         = 3_700_000L
      val margin     = 10L * OneErg
      val notional   = 50L * OneErg
      val lpReserve  = 40L * OneErg
      val maintMarg  = 2L * OneErg
      val fundPerBlk = 1_000_000L
      val keeperBon  = 500_000_000L
      val maxFee     = 2_000_000L

      val posBox = new ErgoBox(
        margin + lpReserve, tree, Colls.emptyColl,
        Map(
          R4 -> GroupElementConstant(traderSec.publicImage.value),
          R5 -> bytesColl(Seq(traderHash, lpHash)),
          R6 -> LongArrayConstant(Array(1L, 200L, notional, margin, maintMarg, h0, fundPerBlk, keeperBon, maxFee))
        ),
        DummyTxId, 0.toShort, h0.toInt
      )
      val liqLpOut = new ErgoBoxCandidate(posBox.value - keeperBon - maxFee, lpTree, (h0 + 200L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(posBox.id)))

      // 1) Gate 4: Stale oracle (oracleH = h0, HEIGHT = h0 + 200 -> 200 blocks old > 60 maxOracleAge!) MUST BE REJECTED!
      val staleCrashOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(165L), R5 -> LongConstant(h0)), DummyTxId, 1.toShort, h0.toInt
      )
      assertRejected(verifySpend(posBox, IndexedSeq(liqLpOut), (h0 + 200L).toInt, IndexedSeq(staleCrashOracle)), "stale oracle (age 200 > 60)")

      // 2) Gate 4: Future-dated oracle (oracleH = HEIGHT + 10) MUST BE REJECTED!
      val futureCrashOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(165L), R5 -> LongConstant(h0 + 210L)), DummyTxId, 2.toShort, (h0 + 200L).toInt
      )
      assertRejected(verifySpend(posBox, IndexedSeq(liqLpOut), (h0 + 200L).toInt, IndexedSeq(futureCrashOracle)), "future oracleH > HEIGHT")

      // 3) Gate 1 & 8: Extreme Long crash where rawPnl = -10^19 < Long.MinValue MUST NOT brick liquidation!
      val whaleLong = new ErgoBox(
        50_000L * OneErg, tree, Colls.emptyColl,
        Map(
          R4 -> GroupElementConstant(traderSec.publicImage.value),
          R5 -> bytesColl(Seq(traderHash, lpHash)),
          R6 -> LongArrayConstant(Array(1L, 100_000L, 100_000L * OneErg, 10_000L * OneErg, 2_000L * OneErg, h0, fundPerBlk, keeperBon, maxFee))
        ),
        DummyTxId, 3.toShort, h0.toInt
      )
      val flashCrashOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(1L), R5 -> LongConstant(h0 + 10L)), DummyTxId, 4.toShort, (h0 + 10L).toInt
      )
      val whaleLiqOut = new ErgoBoxCandidate(whaleLong.value - keeperBon - maxFee, lpTree, (h0 + 10L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(whaleLong.id)))
      val resWhaleLiq = verifySpend(whaleLong, IndexedSeq(whaleLiqOut), (h0 + 10L).toInt, IndexedSeq(flashCrashOracle))
      resWhaleLiq.isSuccess shouldBe true
      resWhaleLiq.get._1 shouldBe true

      // 4) Gate 1 & 8: Extreme Short win where rawPnl = +10^19 > Long.MaxValue MUST NOT brick trader close (clamps cleanly to SELF.value - maxFee)!
      val whaleShort = new ErgoBox(
        50_000L * OneErg, tree, Colls.emptyColl,
        Map(
          R4 -> GroupElementConstant(traderSec.publicImage.value),
          R5 -> bytesColl(Seq(traderHash, lpHash)),
          R6 -> LongArrayConstant(Array(0L, 100_000L, 100_000L * OneErg, 10_000L * OneErg, 2_000L * OneErg, h0, fundPerBlk, keeperBon, maxFee))
        ),
        DummyTxId, 5.toShort, h0.toInt
      )
      val maxWinOut = new ErgoBoxCandidate(whaleShort.value - maxFee, traderTree, (h0 + 10L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(whaleShort.id)))
      val resWhaleShort = verifySpend(whaleShort, IndexedSeq(maxWinOut), (h0 + 10L).toInt, IndexedSeq(flashCrashOracle), ContextExtension(Map(0.toByte -> LongConstant(0L))), Seq(traderSec))
      resWhaleShort.isSuccess shouldBe true
      resWhaleShort.get._1 shouldBe true

      // 5) Gate 1: keeperBon >= SELF.value - maxFee (lpMin <= 0 drain attack) MUST BE REJECTED!
      val badBonusPos = new ErgoBox(
        margin + lpReserve, tree, Colls.emptyColl,
        Map(
          R4 -> GroupElementConstant(traderSec.publicImage.value),
          R5 -> bytesColl(Seq(traderHash, lpHash)),
          R6 -> LongArrayConstant(Array(1L, 200L, notional, margin, maintMarg, h0, fundPerBlk, margin + lpReserve, maxFee))
        ),
        DummyTxId, 6.toShort, h0.toInt
      )
      val freshCrashOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(165L), R5 -> LongConstant(h0 + 10L)), DummyTxId, 7.toShort, (h0 + 10L).toInt
      )
      val stealLpOut = new ErgoBoxCandidate(1_000_000L, lpTree, (h0 + 10L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(badBonusPos.id)))
      assertRejected(verifySpend(badBonusPos, IndexedSeq(stealLpOut), (h0 + 10L).toInt, IndexedSeq(freshCrashOracle)), "keeperBon >= SELF.value LP drain")

      // 6) Gate 1: Negative funding rate (fundPerBlk < 0L) MUST BE REJECTED!
      val negFundPos = new ErgoBox(
        margin + lpReserve, tree, Colls.emptyColl,
        Map(
          R4 -> GroupElementConstant(traderSec.publicImage.value),
          R5 -> bytesColl(Seq(traderHash, lpHash)),
          R6 -> LongArrayConstant(Array(1L, 200L, notional, margin, maintMarg, h0, -1_000_000L, keeperBon, maxFee))
        ),
        DummyTxId, 8.toShort, h0.toInt
      )
      val bullOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(250L), R5 -> LongConstant(h0 + 10L)), DummyTxId, 9.toShort, (h0 + 10L).toInt
      )
      val tNegOut = new ErgoBoxCandidate(20_010_000_000L, traderTree, (h0 + 10L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(negFundPos.id)))
      val lNegOut = new ErgoBoxCandidate(negFundPos.value - 20_010_000_000L - maxFee, lpTree, (h0 + 10L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(negFundPos.id)))
      assertRejected(verifySpend(negFundPos, IndexedSeq(tNegOut, lNegOut), (h0 + 10L).toInt, IndexedSeq(bullOracle), ContextExtension(Map(0.toByte -> LongConstant(0L))), Seq(traderSec)), "negative fundingPerBlock")

      // 7) Gate 1: Invalid isLong == 2L MUST BE REJECTED!
      val badSidePos = new ErgoBox(
        margin + lpReserve, tree, Colls.emptyColl,
        Map(
          R4 -> GroupElementConstant(traderSec.publicImage.value),
          R5 -> bytesColl(Seq(traderHash, lpHash)),
          R6 -> LongArrayConstant(Array(2L, 200L, notional, margin, maintMarg, h0, fundPerBlk, keeperBon, maxFee))
        ),
        DummyTxId, 10.toShort, h0.toInt
      )
      assertRejected(
        verifySpend(badSidePos, IndexedSeq(new ErgoBoxCandidate(badSidePos.value - keeperBon - maxFee, lpTree, (h0 + 10L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(badSidePos.id)))), (h0 + 10L).toInt, IndexedSeq(bullOracle)),
        "invalid isLong == 2L"
      )
    }

  // =================================================================================================
  // SUITE 2: InverseVolatilityVault — Deep-ITM Put BigInt Overflow + Two-Sided Bounds + Oracle Height
  // =================================================================================================
  "InverseVolatilityVault (8-Gate Hardening)" should
    "settle extreme deep-ITM Put without .toLong overflow and reject invalid isCall / future oracle / bad maxFee" in {
      val (tree, _) = PerpetualContracts.compileV6(
        PerpetualContracts.InverseVolatilityVaultScript,
        PerpetualContracts.oracleEnv(OracleNft)
      )
      val buyerTree  = p2pkTree(DLogProverInput.random())
      val buyerHash  = Blake2b256.hash(buyerTree.bytes)
      val writerTree = p2pkTree(DLogProverInput.random())
      val writerHash = Blake2b256.hash(writerTree.bytes)
      val h0         = 3_750_000L
      val expiryH    = h0 + 5_000L
      val maxFee     = 2_000_000L

      // 1) Deep-ITM Put: strike = 100,000, notional = 100,000 ERG, spot = 1 -> rawPayoff = 10^19 > Long.MaxValue!
      //    Previously threw ArithmeticException (.toLong overflow), permanently bricking the option!
      val deepPut = new ErgoBox(
        40_000L * OneErg, tree, Colls.emptyColl,
        Map(
          R4 -> bytesColl(Seq(buyerHash, writerHash)),
          R5 -> LongArrayConstant(Array(0L, 100_000L, 100_000L * OneErg, expiryH, maxFee))
        ),
        DummyTxId, 0.toShort, h0.toInt
      )
      val crashSpot = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(1L), R5 -> LongConstant(expiryH)), DummyTxId, 1.toShort, expiryH.toInt
      )
      val fullBuyerPay = new ErgoBoxCandidate(deepPut.value - maxFee, buyerTree, expiryH.toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(deepPut.id)))
      val resPut = verifySpend(deepPut, IndexedSeq(fullBuyerPay), expiryH.toInt, IndexedSeq(crashSpot))
      resPut.isSuccess shouldBe true
      resPut.get._1 shouldBe true

      // 2) Gate 4: Future-dated oracle (oH = expiryH + 100 > HEIGHT = expiryH) MUST BE REJECTED!
      val futureOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(1L), R5 -> LongConstant(expiryH + 100L)), DummyTxId, 2.toShort, expiryH.toInt
      )
      assertRejected(verifySpend(deepPut, IndexedSeq(fullBuyerPay), expiryH.toInt, IndexedSeq(futureOracle)), "future oracle oH > HEIGHT")

      // 3) Gate 1: Invalid isCall == 2L MUST BE REJECTED!
      val badCallOpt = new ErgoBox(
        40L * OneErg, tree, Colls.emptyColl,
        Map(
          R4 -> bytesColl(Seq(buyerHash, writerHash)),
          R5 -> LongArrayConstant(Array(2L, 200L, 40L * OneErg, expiryH, maxFee))
        ),
        DummyTxId, 3.toShort, h0.toInt
      )
      val otmOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(250L), R5 -> LongConstant(expiryH)), DummyTxId, 4.toShort, expiryH.toInt
      )
      val wOut = new ErgoBoxCandidate(40L * OneErg - maxFee, writerTree, expiryH.toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(badCallOpt.id)))
      assertRejected(verifySpend(badCallOpt, IndexedSeq(wOut), expiryH.toInt, IndexedSeq(otmOracle)), "invalid isCall == 2L")

      // 4) Gate 1: Negative maxFee MUST BE REJECTED!
      val negFeeOpt = new ErgoBox(
        40L * OneErg, tree, Colls.emptyColl,
        Map(
          R4 -> bytesColl(Seq(buyerHash, writerHash)),
          R5 -> LongArrayConstant(Array(1L, 200L, 40L * OneErg, expiryH, -1_000_000L))
        ),
        DummyTxId, 5.toShort, h0.toInt
      )
      val wNegOut = new ErgoBoxCandidate(40L * OneErg + 1_000_000L, writerTree, expiryH.toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(negFeeOpt.id)))
      val otmCallOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(180L), R5 -> LongConstant(expiryH)), DummyTxId, 6.toShort, expiryH.toInt
      )
      assertRejected(verifySpend(negFeeOpt, IndexedSeq(wNegOut), expiryH.toInt, IndexedSeq(otmCallOracle)), "negative maxFee")
    }

  // =================================================================================================
  // GATE 5: Worst-Case Serialized ErgoBox <= 4,096 B for Every Contract
  // =================================================================================================
  "Gate 5 (Worst-Case ErgoBox Serialization)" should "stay strictly <= 4,096 B for every PERPETUAL-FUTURES contract" in {
    val (perpTree, perpBytes) = PerpetualContracts.compileV6(PerpetualContracts.PerpetualMarginPositionScript, PerpetualContracts.oracleEnv(OracleNft))
    val (optTree, optBytes)   = PerpetualContracts.compileV6(PerpetualContracts.InverseVolatilityVaultScript, PerpetualContracts.oracleEnv(OracleNft))

    val h1 = Blake2b256.hash("H1".getBytes("UTF-8"))
    val h2 = Blake2b256.hash("H2".getBytes("UTF-8"))
    val worstPerp = new ErgoBox(
      Long.MaxValue / 2L, perpTree, Colls.emptyColl,
      Map(
        R4 -> GroupElementConstant(DLogProverInput.random().publicImage.value),
        R5 -> bytesColl(Seq(h1, h2)),
        R6 -> LongArrayConstant(Array(1L, Long.MaxValue / 2L, Long.MaxValue / 2L, Long.MaxValue / 4L, Long.MaxValue / 8L, Int.MaxValue.toLong, 1_000_000_000L, 1_000_000_000L, 10_000_000L))
      ),
      DummyTxId, Short.MaxValue, Int.MaxValue
    )
    val worstOpt = new ErgoBox(
      Long.MaxValue / 2L, optTree, Colls.emptyColl,
      Map(
        R4 -> bytesColl(Seq(h1, h2)),
        R5 -> LongArrayConstant(Array(1L, Long.MaxValue / 2L, Long.MaxValue / 2L, Int.MaxValue.toLong, 10_000_000L))
      ),
      DummyTxId, Short.MaxValue, Int.MaxValue
    )

    val perpBoxBytes = ErgoBox.sigmaSerializer.toBytes(worstPerp).length
    val optBoxBytes  = ErgoBox.sigmaSerializer.toBytes(worstOpt).length
    println(f"[Gate 5 PERPS] PerpetualMarginPosition: ErgoTree=${perpBytes.length}%4d B | WorstErgoBox=$perpBoxBytes%4d B (<= 4096)")
    println(f"[Gate 5 PERPS] InverseVolatilityVault:  ErgoTree=${optBytes.length}%4d B | WorstErgoBox=$optBoxBytes%4d B (<= 4096)")
    perpBoxBytes should be <= 4096
    optBoxBytes should be <= 4096
  }
}
