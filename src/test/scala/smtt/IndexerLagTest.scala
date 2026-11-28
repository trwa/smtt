package smtt

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}

import scala.concurrent.duration.{DurationInt, FiniteDuration}
import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.StakeAddress
import scalus.cardano.ledger.*
import scalus.cardano.node.{
  BlockchainProvider,
  Emulator,
  EmulatorBase,
  NodeSubmitError,
  SubmitError,
  TransactionStatus,
  UtxoQuery,
  UtxoQueryError
}
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.uplc.builtin.{ByteString, Data}
import scalus.utils.await
import smtt.AddTest.{addr, datumOf, intervalOf}
import smtt.BurnTest.lovelaceOf
import smtt.ClientTest.{Interposed, auth, chunkDatum, clientSetup, intervalsOf, key}
import smtt.TagFixture.{*, given}
import smtt.example.voucher.VoucherClient
import smtt.example.voucher.VoucherTest.{Setup, beneficiary, signed, voucher}
import smtt.example.voucher.onchain.Voucher
import smtt.offchain.emulator.EmulatorAccounts
import smtt.offchain.{CatchUp, IntervalTree, SmttClient, SmttError, SmttOffchain, StakeAccounts}

class IndexerLagTest extends AnyFunSuite:
  import IndexerLagTest.*

  test("over an indexer that lags each submission, vouchers redeem, split the root, and go on") {
    val s = Setup()
    val lagging = Lagging(s.provider, lag = 40)
    val vouchers = VoucherClient(
      SmttClient(lagging, s.o, s.script, Bob.address, Bob.signer, Quick, verified = true)
    )
    val roots = intervalsOf(s.provider, s.o).size
    issued.foreach { v =>
      val result = vouchers.redeem(v, signed(v)).await()
      assert(result.isRight, s"${v.id}: $result")
    }
    assert(intervalsOf(s.provider, s.o).size > roots, "the redemptions split no interval")
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == issued.size * Small)
    assert(lagging.staleReads.get > 0)
  }

  test("over an indexer that never catches up, the next redemption gives up with Conflict") {
    val s = Setup()
    val lagging = Lagging(s.provider, lag = Int.MaxValue)
    val vouchers = VoucherClient(
      SmttClient(lagging, s.o, s.script, Bob.address, Bob.signer, Quick, verified = true)
    )
    val first = vouchers.redeem(issued(0), signed(issued(0))).await()
    assert(first.isRight, first)
    val second = vouchers.redeem(issued(1), signed(issued(1))).await()
    assert(second == Left(SmttError.Conflict(SmttClient.MaxAttempts)))
    assert(lagging.submits.get == 1 + SmttClient.MaxAttempts)
  }

  test("a redemption that first reads a spent treasury UTxO reads the treasury again, and passes") {
    val s = Setup()
    val lagging = Lagging(s.provider, lag = 0)
    lagging.staleFor(10)
    val other = s.vouchers.redeem(issued(0), signed(issued(0))).await()
    assert(other.isRight, other)
    val vouchers = VoucherClient(
      SmttClient(lagging, s.o, s.script, Bob.address, Bob.signer, Quick, verified = true)
    )
    val result = vouchers.redeem(issued(1), signed(issued(1))).await()
    assert(result.isRight, result)
    assert(lagging.submits.get == 2)
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == 2 * Small)
  }

  test("an input spent by a transaction the indexer has not seen: the client waits, then adds") {
    val (provider, o, _) = clientSetup()
    val lagging = Lagging(provider, lag = 0)
    lagging.staleFor(40)
    submitOk(provider, AddTest.honestAdd(provider, o, addr(7)))
    val client = SmttClient(
      lagging,
      o,
      contractOf(o).script,
      Alice.address,
      Alice.signer,
      Quick,
      verified = true
    )
    val result = client.addKey(key("alice"), chunkDatum, auth).await()
    assert(result.isRight, result)
    assert(lagging.submits.get == 2)
    val pool = datumOf(intervalOf(provider, o)).names.asScala
    assert(pool.toSet == Set(addr(7), IntervalTree.addressOf(key("alice"))))
  }

  test("a view the provider cannot read once the add is confirmed ends the wait at once") {
    val (provider, o, _) = clientSetup()
    val submitted = AtomicBoolean(false)
    val broken = Interposed(
      provider,
      _ => submitted.set(true),
      query = _ => Option.when(submitted.get)(Future.successful(Left(down)))
    )
    val result = patientClient(broken, o).addKey(key("alice"), chunkDatum, auth).await(Brief)
    assert(result.isRight, result)
  }

  test("a view the provider cannot read after a lost race ends the wait, and the read fails") {
    val (provider, o, _) = clientSetup()
    val submitted = AtomicBoolean(false)
    val broken = Interposed(
      provider,
      _ => submitted.set(true),
      answer = _ => Some(NodeSubmitError.UtxoNotAvailable("spent for the test")),
      query = _ => Option.when(submitted.get)(Future.successful(Left(down)))
    )
    val result = patientClient(broken, o).addKey(key("alice"), chunkDatum, auth).await(Brief)
    assert(result == Left(SmttError.Query(down)))
    assert(broken.submits.get == 1)
  }

object IndexerLagTest:
  /** The error of a provider that cannot read the view. */
  val down: UtxoQueryError = UtxoQueryError.NetworkError("down for the test")

  /** Far less than one pause of [[patientClient]]: a test that waits for the view times out. */
  val Brief: FiniteDuration = 10.seconds

  /** Alice's client over `provider`, whose every wait for the view pauses a minute first. */
  def patientClient(provider: BlockchainProvider, o: SmttOffchain): SmttClient =
    val confirmation =
      SmttClient.Confirmation(catchUp = CatchUp(attempts = 2, firstDelayMs = 60_000L))
    SmttClient(
      provider,
      o,
      contractOf(o).script,
      Alice.address,
      Alice.signer,
      confirmation,
      verified = true
    )

  /** The amount of each voucher of these tests. */
  val Small: Long = 5_000_000L

  /** Seven vouchers of [[Small]]: the first four fill the root's pool, the fifth splits it. */
  val issued: Seq[Voucher] =
    (1 to 7).map(i => voucher.copy(id = ByteString.fromString(s"lag-$i"), amount = BigInt(Small)))

  /** A confirmation whose wait for the indexer pauses 1 ms, up to 4 ms, at most 60 times. */
  val Quick: SmttClient.Confirmation =
    SmttClient.Confirmation(catchUp = CatchUp(60, firstDelayMs = 1L, maxDelayMs = 4L))

  /** The emulator behind an indexer that lags: after each submission the emulator accepts, the
    * next `lag` queries are answered from the UTxOs as they were before it, as Blockfrost answers
    * for a while after it confirms a transaction. A submission accepted during a lag keeps the
    * older view and starts the count again; [[staleFor]] starts a lag at once.
    */
  class Lagging(inner: Emulator, lag: Int) extends BlockchainProvider, StakeAccounts:
    /** The submissions so far, accepted or not. */
    val submits: AtomicInteger = AtomicInteger(0)

    /** The queries answered from the old view so far. */
    val staleReads: AtomicInteger = AtomicInteger(0)

    private val lock = Object()

    private val view: AtomicReference[Option[Utxos]] = AtomicReference(None)

    private val remaining: AtomicInteger = AtomicInteger(0)

    /** Answers the next `n` queries from the UTxOs of now. */
    def staleFor(n: Int): Unit = lock.synchronized {
      view.set(Some(inner.utxos))
      remaining.set(n)
    }

    def executionContext: ExecutionContext = inner.executionContext
    def cardanoInfo: CardanoInfo = inner.cardanoInfo
    def fetchLatestParams: Future[ProtocolParams] = inner.fetchLatestParams
    def currentSlot: Future[SlotNo] = inner.currentSlot
    def getDatum(datumHash: DataHash): Future[Option[Data]] = inner.getDatum(datumHash)
    override def checkTransaction(txHash: TransactionHash): Future[TransactionStatus] =
      inner.checkTransaction(txHash)
    override def pollForConfirmation(
        txHash: TransactionHash,
        maxAttempts: Int,
        delayMs: Long
    ): Future[TransactionStatus] = inner.pollForConfirmation(txHash, maxAttempts, delayMs)
    def rewardsOf(account: StakeAddress): Future[Either[SmttError, Option[Coin]]] =
      EmulatorAccounts(inner).rewardsOf(account)

    def findUtxos(q: UtxoQuery): Future[Either[UtxoQueryError, Utxos]] =
      val old = lock.synchronized {
        if remaining.get > 0 then
          val _ = remaining.decrementAndGet()
          view.get
        else None
      }
      old match
        case Some(utxos) =>
          val _ = staleReads.incrementAndGet()
          Future.successful(Right(EmulatorBase.evalQuery(utxos, q)))
        case None => inner.findUtxos(q)

    def submit(transaction: Transaction): Future[Either[SubmitError, TransactionHash]] =
      val _ = submits.incrementAndGet()
      val before = inner.utxos
      inner
        .submit(transaction)
        .map { result =>
          if result.isRight then
            lock.synchronized {
              if remaining.get == 0 then view.set(Some(before))
              remaining.set(lag)
            }
          result
        }(using inner.executionContext)
