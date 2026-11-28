package smtt

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{StakeAddress, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.node.{
  BlockchainProvider,
  BlockfrostProvider,
  SubmitError,
  UtxoQuery,
  UtxoQueryError
}
import scalus.uplc.builtin.Data
import scalus.utils.await
import smtt.TagFixture.{*, given}
import smtt.offchain.blockfrost.BlockfrostAccounts
import smtt.offchain.{SmttError, StakeAccounts}
import sttp.client4.testing.BackendStub
import sttp.model.StatusCode

/** The stake accounts of the emulator and of Blockfrost, and of a provider that cannot read them.
  */
class StakeAccountsTest extends AnyFunSuite:
  import StakeAccountsTest.*

  test("the emulator's accounts: unregistered, registered with no balance, then rewarded") {
    val (provider, o, _) = createSetup()
    val account = o.appAccount(contractOf(o).script)
    val accounts = StakeAccounts(provider)
    assert(accounts.rewardsOf(account).await() == Right(None))
    val _ = created(provider, o)
    assert(accounts.rewardsOf(account).await() == Right(Some(Coin.zero)))
    provider.addRewards(account.credential, Coin.ada(3))
    assert(accounts.rewardsOf(account).await() == Right(Some(Coin.ada(3))))
  }

  test("Blockfrost's accounts: an active account has its withdrawable amount") {
    val accounts = StakeAccounts(blockfrost(200, accountJson(active = true, withdrawable = 7)))
    assert(accounts.rewardsOf(someAccount).await() == Right(Some(Coin(7))))
  }

  test("Blockfrost's accounts: a deregistered account and one never seen are not registered") {
    val inactive = blockfrost(200, accountJson(active = false, withdrawable = 0))
    assert(StakeAccounts(inactive).rewardsOf(someAccount).await() == Right(None))
    val unknown = blockfrost(404, """{"status_code":404,"error":"Not Found"}""")
    assert(StakeAccounts(unknown).rewardsOf(someAccount).await() == Right(None))
  }

  test("Blockfrost's accounts: any other refusal is a Provider error") {
    val failing = blockfrost(500, """{"status_code":500,"error":"Internal Server Error"}""")
    StakeAccounts(failing).rewardsOf(someAccount).await() match
      case Left(SmttError.Provider(e)) => assert(e.getMessage.startsWith("HTTP 500 "))
      case other                       => fail(s"expected a Provider error, got $other")
  }

  test("a provider that cannot read stake accounts reads every account as not registered") {
    assert(StakeAccounts(Opaque(newProvider())).rewardsOf(someAccount).await() == Right(None))
  }

  test("Scalus's Blockfrost fails a 404 with the text StakeAccounts reads as never seen") {
    val failed = blockfrost(404, """{"status_code":404,"error":"Not Found"}""")
      .fetchAccount(someAccount.toBech32.get)
      .failed
      .await()
    assert(failed.getMessage.startsWith("HTTP 404 "), failed.getMessage)
    assert(BlockfrostAccounts.neverSeen(failed))
    assert(!BlockfrostAccounts.neverSeen(RuntimeException("HTTP 500 for /accounts: {}")))
    assert(!BlockfrostAccounts.neverSeen(RuntimeException()))
  }

object StakeAccountsTest:
  /** A stake address of a script, for the queries that do not reach a ledger. */
  val someAccount: StakeAddress =
    StakeAddress(env.network, StakePayload.Script(ScriptHash.fromHex("00" * 28)))

  /** Blockfrost over a backend that answers every request with `status` and `body`. */
  def blockfrost(status: Int, body: String): BlockfrostProvider =
    val ec = ExecutionContext.global
    val backend = BackendStub
      .asynchronousFuture(using ec)
      .whenAnyRequest
      .thenRespondAdjust(body, StatusCode(status))
    BlockfrostProvider("key", "http://blockfrost.invalid", 1, env)(using backend, ec)

  /** The body of Blockfrost's `/accounts/{stake_address}` for an account. */
  def accountJson(active: Boolean, withdrawable: Long): String =
    s"""{"stake_address":"stake1","active":$active,"active_epoch":1,
       |"controlled_amount":"$withdrawable","rewards_sum":"$withdrawable","withdrawals_sum":"0",
       |"reserves_sum":"0","treasury_sum":"0","withdrawable_amount":"$withdrawable",
       |"pool_id":null}""".stripMargin

  /** The emulator behind a provider that does not mix in [[StakeAccounts]]. */
  class Opaque(inner: BlockchainProvider) extends BlockchainProvider:
    def executionContext: ExecutionContext = inner.executionContext
    def cardanoInfo: CardanoInfo = inner.cardanoInfo
    def fetchLatestParams: Future[ProtocolParams] = inner.fetchLatestParams
    def findUtxos(q: UtxoQuery): Future[Either[UtxoQueryError, Utxos]] = inner.findUtxos(q)
    def currentSlot: Future[SlotNo] = inner.currentSlot
    def getDatum(datumHash: DataHash): Future[Option[Data]] = inner.getDatum(datumHash)
    def submit(transaction: Transaction): Future[Either[SubmitError, TransactionHash]] =
      inner.submit(transaction)
