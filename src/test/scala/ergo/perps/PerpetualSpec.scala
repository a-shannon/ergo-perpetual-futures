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

class PerpetualSpec extends AnyFlatSpec with Matchers {

  private val CostLimit: Long       = 1_000_000L
  private val OneErg: Long          = 1_000_000_000L
  private val DummyTxId: ModifierId = bytesToId(Blake2b256.hash("PERPS_DUMMY_TX".getBytes("UTF-8")))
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
  // SUITE 1: PerpetualMarginPosition — 5x Long PnL + Continuous Funding + 0-Sig Crash Liquidation
  // =================================================================================================
  "PerpetualMarginPosition (5x Leveraged Long + Continuous Funding + 0-Sig Liquidation)" should
    "settle profitable 5x Long close minus block funding, block premature liquidation of healthy position, and liquidate underwater position with 0 sigs" in {
      println("\n=== 1. PERPETUAL MARGIN POSITION (5x Long PnL + Funding + 0-Sig Liquidation) ===")
      val (tree, bytes) = PerpetualContracts.compileV6(
        PerpetualContracts.PerpetualMarginPositionScript,
        PerpetualContracts.oracleEnv(OracleNft)
      )
      bytes.length should be < 4096

      val traderSec  = DLogProverInput.random()
      val traderTree = p2pkTree(traderSec)
      val traderHash = Blake2b256.hash(traderTree.bytes)
      val lpTree     = p2pkTree(DLogProverInput.random())
      val lpHash     = Blake2b256.hash(lpTree.bytes)

      val h0         = 3_700_000L
      val entryPrice = 200L // $2.00 scaled by 100
      val margin     = 10L * OneErg
      val notional   = 50L * OneErg // 5x leverage!
      val lpReserve  = 40L * OneErg // total box = 50 ERG
      val maintMarg  = 2L * OneErg  // liquidate if equity <= 2 ERG
      val fundPerBlk = 1_000_000L   // 0.001 ERG / block
      val keeperBon  = 500_000_000L // 0.5 ERG keeper bonus
      val maxFee     = 2_000_000L

      val posBox = new ErgoBox(
        margin + lpReserve, tree, Colls.emptyColl,
        Map(
          R4 -> GroupElementConstant(traderSec.publicImage.value),
          R5 -> bytesColl(Seq(traderHash, lpHash)),
          R6 -> LongArrayConstant(Array(1L, entryPrice, notional, margin, maintMarg, h0, fundPerBlk, keeperBon, maxFee))
        ),
        DummyTxId, 0.toShort, h0.toInt
      )

      // 1) Bull Rally: Price rises +25% ($2.00 -> $2.50) after 100 blocks!
      //    rawPnl = 50 ERG * (250 - 200) / 250 = +10.0 ERG; funding = 100 * 0.001 = 0.1 ERG => equity = 19.9 ERG!
      val bullOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(250L), R5 -> LongConstant(h0 + 100L)), DummyTxId, 1.toShort, (h0 + 100L).toInt
      )
      val expectedEq = 19_900_000_000L
      val lpBack     = posBox.value - expectedEq - maxFee
      val tOut       = new ErgoBoxCandidate(expectedEq, traderTree, (h0 + 100L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(posBox.id)))
      val lpOut      = new ErgoBoxCandidate(lpBack, lpTree, (h0 + 100L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(posBox.id)))

      val (okClose, costClose, _) = verifySpend(posBox, IndexedSeq(tOut, lpOut), (h0 + 100L).toInt, IndexedSeq(bullOracle), ContextExtension(Map(0.toByte -> LongConstant(0L))), Seq(traderSec)).get
      okClose shouldBe true
      println(f"[PerpPosition +25%% 5x Close]        ErgoTree=${bytes.length}%4d B | Equity=19.9 ERG | BlockCost=$costClose%4d (${costClose / 10000.0}%.2f%% of 1M)")

      // NEGATIVE 1: Keeper attempts to liquidate healthy position at $2.50 -> REJECTED!
      val liqLpOut = new ErgoBoxCandidate(posBox.value - keeperBon - maxFee, lpTree, (h0 + 100L).toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(posBox.id)))
      assertRejected(verifySpend(posBox, IndexedSeq(liqLpOut), (h0 + 100L).toInt, IndexedSeq(bullOracle)), "Liquidating healthy perp position")

      // 2) Crash: Price drops to $1.65 -> rawPnl = 50 * (-35) / 165 = -10.606 ERG => equity = 0 <= 2 ERG -> 0-SIG LIQUIDATION!
      val crashOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(165L), R5 -> LongConstant(h0 + 100L)), DummyTxId, 2.toShort, (h0 + 100L).toInt
      )
      val (okLiq, costLiq, pfLiq) = verifySpend(posBox, IndexedSeq(liqLpOut), (h0 + 100L).toInt, IndexedSeq(crashOracle)).get
      okLiq shouldBe true
      pfLiq shouldBe 0
      println(f"[PerpPosition 0-Sig Liquidation]    Proof=${pfLiq}%2d B | LP Protected=49.5 ERG | BlockCost=$costLiq%4d (${costLiq / 10000.0}%.2f%% of 1M)")
    }

  // =================================================================================================
  // SUITE 2: InverseVolatilityVault — 0-Sig Cash-Settled European Call Option
  // =================================================================================================
  "InverseVolatilityVault (0-Sig Cash-Settled European Call Option)" should
    "settle in-the-money Call splitting exact payoff to Buyer & remainder to Writer, settle OTM 100% to Writer, and block early settlement" in {
      println("\n=== 2. INVERSE VOLATILITY VAULT (0-Sig Cash-Settled European Call Option) ===")
      val (tree, bytes) = PerpetualContracts.compileV6(
        PerpetualContracts.InverseVolatilityVaultScript,
        PerpetualContracts.oracleEnv(OracleNft)
      )
      bytes.length should be < 4096

      val buyerTree  = p2pkTree(DLogProverInput.random())
      val buyerHash  = Blake2b256.hash(buyerTree.bytes)
      val writerTree = p2pkTree(DLogProverInput.random())
      val writerHash = Blake2b256.hash(writerTree.bytes)

      val h0       = 3_750_000L
      val expiryH  = h0 + 5_000L
      val strike   = 200L // $2.00
      val notional = 40L * OneErg
      val maxFee   = 2_000_000L

      val optBox = new ErgoBox(
        40L * OneErg, tree, Colls.emptyColl,
        Map(
          R4 -> bytesColl(Seq(buyerHash, writerHash)),
          R5 -> LongArrayConstant(Array(1L, strike, notional, expiryH, maxFee))
        ),
        DummyTxId, 0.toShort, h0.toInt
      )

      // 1) ITM Settlement at $2.50: payoff = 40 * (250 - 200) / 250 = 8.0 ERG -> Buyer gets 8 ERG, Writer keeps 31.998 ERG!
      val itmOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(250L), R5 -> LongConstant(expiryH)), DummyTxId, 1.toShort, expiryH.toInt
      )
      val buyerPay  = new ErgoBoxCandidate(8L * OneErg, buyerTree, expiryH.toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(optBox.id)))
      val writerPay = new ErgoBoxCandidate(32L * OneErg - maxFee, writerTree, expiryH.toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(optBox.id)))

      // NEGATIVE 1: Early settlement 1 block before expiryH -> REJECTED!
      assertRejected(verifySpend(optBox, IndexedSeq(buyerPay, writerPay), (expiryH - 1L).toInt, IndexedSeq(itmOracle)), "Early option settlement")

      val (okItm, costItm, pfItm) = verifySpend(optBox, IndexedSeq(buyerPay, writerPay), expiryH.toInt, IndexedSeq(itmOracle)).get
      okItm shouldBe true
      pfItm shouldBe 0
      println(f"[EuropeanOption 0-Sig ITM Settle]   ErgoTree=${bytes.length}%4d B | Buyer=8 ERG | Writer=32 ERG | BlockCost=$costItm%4d (${costItm / 10000.0}%.2f%%)")

      // 2) OTM Settlement at $1.80: 100% returns cleanly to Option Writer (0 sigs!)
      val otmOracle = new ErgoBox(
        1_000_000L, p2pkTree(DLogProverInput.random()), Colls.fromItems(tok(OracleNft)),
        Map(R4 -> LongConstant(180L), R5 -> LongConstant(expiryH)), DummyTxId, 2.toShort, expiryH.toInt
      )
      val writerAll = new ErgoBoxCandidate(40L * OneErg - maxFee, writerTree, expiryH.toInt, Colls.emptyColl, Map(R4 -> ByteArrayConstant(optBox.id)))
      val (okOtm, costOtm, _) = verifySpend(optBox, IndexedSeq(writerAll), expiryH.toInt, IndexedSeq(otmOracle)).get
      okOtm shouldBe true
      println(f"[EuropeanOption 0-Sig OTM Settle]   Writer=40 ERG | BlockCost=$costOtm%4d (${costOtm / 10000.0}%.2f%% of 1M)")
    }
}
