package smtt.example.accounts

import scala.concurrent.{ExecutionContext, Future}

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{
  Address,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart,
  StakeAddress,
  StakePayload
}
import scalus.cardano.ledger.*
import scalus.cardano.node.{Emulator, NodeSubmitError, UtxoQuery, UtxoQueryError, UtxoSource}
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.testing.kit.Party
import scalus.testing.kit.Party.{Alice, Bob, Charles}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import scalus.utils.await
import smtt.AddTest.{chunk, datumOf}
import smtt.BurnTest.holds
import smtt.ClientTest.{Interposed, ok}
import smtt.InitTest
import smtt.TagFixture.{*, given}
import smtt.example.accounts.onchain.{AccountsParams, AccountsRedeemer}
import smtt.offchain.{CatchUp, IntervalTree, SmttClient, SmttError, SmttOffchain}
import smtt.onchain.{Burn, FamilyRules, IndexParams, IntervalDatum, MinterAction, Pool}

class AccountsTest extends AnyFunSuite:
  import AccountsTest.*

  test("an owner opens an account with balance zero, at the address of the hash of the key") {
    val s = Setup()
    assert(s.alice.open(aliceKey).await().isRight)
    val account = ok(s.aliceClient.lookup(aliceKey.hash).await()).get
    assert(account.output.address == s.accountsAt)
    assert(account.output.inlineDatum.contains(BigInt(0).toData))
    assert(holds(account.output, s.o, chunk(s.alice.addressOf(aliceKey))))
    assert(s.alice.addressOf(aliceKey) == IntervalTree.addressOf(aliceKey.hash))
    assert(s.alice.balance(aliceKey).await() == Right(BigInt(0)))
  }

  test("deposits and withdrawals move the balance and the account's lovelace together") {
    val s = Setup()
    assert(s.alice.open(aliceKey).await().isRight)
    val opened = coinOf(s.account(aliceKey))
    assert(s.alice.deposit(aliceKey, 10_000_000L).await().isRight)
    assert(s.alice.withdraw(aliceKey, 4_000_000L).await().isRight)
    assert(s.alice.balance(aliceKey).await() == Right(BigInt(6_000_000L)))
    assert(coinOf(s.account(aliceKey)) == opened + 6_000_000L)
    assert(s.alice.withdraw(aliceKey, 6_000_000L).await().isRight)
    assert(coinOf(s.account(aliceKey)) == opened)
  }

  test("two owners' updates built from one snapshot of the chain are both accepted") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val accountA = s.account(aliceKey)
    val accountB = s.account(bobKey)
    val utxosA = utxosOf(s.provider, Alice)
    val utxosB = utxosOf(s.provider, Bob)
    val txA = s.alice.updateTransaction(
      accountA,
      aliceKey,
      BigInt(15_000_000L),
      utxosA,
      Alice.address,
      Alice.signer
    )
    val txB =
      s.bob.updateTransaction(accountB, bobKey, BigInt(7_000_000L), utxosB, Bob.address, Bob.signer)
    submitOk(s.provider, txA)
    submitOk(s.provider, txB)
    assert(s.alice.balance(aliceKey).await() == Right(BigInt(15_000_000L)))
    assert(s.bob.balance(bobKey).await() == Right(BigInt(7_000_000L)))
  }

  test("two owners deposit at once through their clients, and both go through") {
    val s = Setup()
    s.openBoth(deposit = 1_000_000L)
    given ExecutionContext = s.provider.executionContext
    val both = Future.sequence(
      Seq(s.alice.deposit(aliceKey, 2_000_000L), s.bob.deposit(bobKey, 3_000_000L))
    )
    assert(both.await().forall(_.isRight))
    assert(s.alice.balance(aliceKey).await() == Right(BigInt(3_000_000L)))
    assert(s.bob.balance(bobKey).await() == Right(BigInt(4_000_000L)))
  }

  test("closing an account burns its tag, and the owner never opens one again") {
    val s = Setup()
    assert(s.alice.open(aliceKey).await().isRight)
    assert(s.alice.deposit(aliceKey, 5_000_000L).await().isRight)
    assert(s.alice.close(aliceKey).await().isRight)
    val k = s.alice.addressOf(aliceKey)
    assert(s.alice.balance(aliceKey).await() == Left(SmttError.Absent(k)))
    assert(s.provider.utxos.values.forall(!holds(_, s.o, chunk(k))))
    assert(s.alice.open(aliceKey).await() == Left(SmttError.AddressTaken(k)))
  }

  test("the client refuses amounts that are not positive and withdrawals over the balance") {
    val s = Setup()
    assert(s.alice.open(aliceKey).await().isRight)
    val notPositive = Left(SmttError.Refused("the amount is not positive"))
    assert(s.alice.deposit(aliceKey, 0L).await() == notPositive)
    assert(s.alice.withdraw(aliceKey, -1L).await() == notPositive)
    assert(
      s.alice.withdraw(aliceKey, 1L).await() ==
        Left(SmttError.Refused("the account holds less than the amount"))
    )
  }

  test("an owner without an account has no balance, and cannot deposit or close") {
    val s = Setup()
    val absent = Left(SmttError.Absent(s.alice.addressOf(aliceKey)))
    assert(s.alice.balance(aliceKey).await() == absent)
    assert(s.alice.deposit(aliceKey, 1_000_000L).await() == absent)
    assert(s.alice.close(aliceKey).await() == absent)
  }

  test("a sponsor query the provider answers with an error, or fails, is an error value") {
    val s = Setup()
    assert(s.alice.open(aliceKey).await().isRight)
    val down = UtxoQueryError.NetworkError("down for the test")
    val boom = RuntimeException("boom for the test")
    Seq(Future.successful(Left(down)), Future.failed(boom)).foreach { answer =>
      val failing = Interposed(
        s.provider,
        _ => (),
        query = {
          case UtxoQuery.Simple(_: UtxoSource.FromAddress, _, _, _, _) => Some(answer)
          case _                                                       => None
        }
      )
      s.over(failing, Alice).deposit(aliceKey, 1_000_000L).await() match
        case Left(SmttError.Query(error))    => assert(error == down)
        case Left(SmttError.Provider(cause)) => assert(cause eq boom)
        case other                           => fail(s"expected Query or Provider, got $other")
    }
  }

  test("an account lost at every attempt is a Conflict, another refusal a Submit") {
    val s = Setup()
    assert(s.alice.open(aliceKey).await().isRight)
    val lost = NodeSubmitError.UtxoNotAvailable("spent for the test", Set.empty)
    val refused = NodeSubmitError.ValueNotConserved("refused for the test")
    val conflicting = Interposed(s.provider, _ => (), answer = _ => Some(lost))
    assert(
      s.over(conflicting, Alice).deposit(aliceKey, 1_000_000L).await() ==
        Left(SmttError.Conflict(SmttClient.MaxAttempts))
    )
    val refusing = Interposed(s.provider, _ => (), answer = _ => Some(refused))
    s.over(refusing, Alice).deposit(aliceKey, 1_000_000L).await() match
      case Left(SmttError.Submit(message)) => assert(message.contains("refused for the test"))
      case other                           => fail(s"expected a Submit, got $other")
  }

  test("a deposit the sponsor cannot pay is a Build error") {
    val s = Setup()
    assert(s.alice.open(aliceKey).await().isRight)
    val poor = AccountsClient(
      s.verified(SmttClient(s.provider, s.o, s.script, Charles.address, Alice.signer))
    )
    poor.deposit(aliceKey, 1_000_000L).await() match
      case Left(SmttError.Build(_)) => ()
      case other                    => fail(s"expected a Build error, got $other")
  }

  test("an account without a balance datum is Inconsistent, and no update is built of it") {
    val s = Setup()
    val bare = Utxo(Input(genesisHash, 7), Output(s.accountsAt, Value.ada(2)))
    assert(AccountsClient.balanceOf(bare).isLeft)
    assertThrows[IllegalArgumentException](
      s.alice.updateTransaction(
        bare,
        aliceKey,
        BigInt(1),
        utxosOf(s.provider, Alice),
        Alice.address,
        Alice.signer
      )
    )
  }

  test("forNewFamily: the accounts contract of the family's policy id, end to end") {
    val provider = newProvider()
    val accounts = AccountsClient.forNewFamily(
      provider,
      seedInput,
      threshold = 4,
      sponsor = Alice.address,
      signer = Alice.signer
    )
    val policy = accounts.client.offchain.policyId
    assert(
      accounts.client.offchain.params == IndexParams.of(seedInput, FamilyRules(4, Burn.Tombstone))
    )
    assert(accounts.client.app == AccountsContract.applied(AccountsParams(policy)).script)
    assert(accounts.client.create().await().isRight)
    assert(accounts.open(aliceKey).await().isRight)
    assert(accounts.deposit(aliceKey, 3_000_000L).await().isRight)
    assert(accounts.balance(aliceKey).await() == Right(BigInt(3_000_000L)))
    assert(
      accounts.accountsAddress ==
        AccountsClient.accountsAddress(env.network, accounts.client.app)
    )
  }

  test("a second user attaches to the family, and uses it beside the creator") {
    val provider = newProvider()
    val alice = AccountsClient.forNewFamily(
      provider,
      seedInput,
      threshold = 4,
      sponsor = Alice.address,
      signer = Alice.signer
    )
    assert(alice.client.create().await().isRight)
    val bob = ok(AccountsClient.attach(provider, seedInput, 4, Bob.address, Bob.signer).await())
    assert(bob.client.app == alice.client.app)
    assert(alice.open(aliceKey).await().isRight)
    assert(bob.open(bobKey).await().isRight)
    assert(bob.deposit(bobKey, 2_000_000L).await().isRight)
    assert(alice.balance(bobKey).await() == Right(BigInt(2_000_000L)))
  }

  test("attaching to a family that was never created is Unverified, and gives no client") {
    AccountsClient.attach(newProvider(), seedInput, 4, Bob.address, Bob.signer).await() match
      case Left(SmttError.Unverified(_)) => ()
      case other                         => fail(s"expected Unverified, got $other")
  }

  test("a client that has not verified its family acts on nothing") {
    val s = Setup()
    val unverified = AccountsClient(SmttClient(s.provider, s.o, s.script, Bob.address, Bob.signer))
    unverified.open(bobKey).await() match
      case Left(SmttError.Unverified(_)) => ()
      case other                         => fail(s"expected Unverified, got $other")
    assert(s.bob.balance(bobKey).await() == Left(SmttError.Absent(s.bob.addressOf(bobKey))))
  }

  test("the honest open built by hand passes, so each negative differs in one change") {
    val s = Setup()
    submitOk(s.provider, s.openTx(s.honestOpen(aliceKey)))
    assert(s.alice.balance(aliceKey).await() == Right(BigInt(0)))
  }

  test("an open that mints the tag of another key's address fails") {
    val s = Setup()
    val other = s.honestOpen(aliceKey).copy(k = AccountsClient.addressOf(bobKey))
    submitFails(s.provider, s.openTx(other), "Accounts: wrong tag minted")
  }

  test("an open the owner does not sign fails") {
    val s = Setup()
    submitFails(
      s.provider,
      s.openTx(s.honestOpen(aliceKey).copy(signers = Set.empty)),
      "Accounts: owner did not sign"
    )
  }

  test("an open with a balance other than zero fails") {
    val s = Setup()
    val rich = s.honestOpen(aliceKey).copy(datum = BigInt(5_000_000L).toData)
    submitFails(s.provider, s.openTx(rich), "Accounts: wrong account")
  }

  test("an open whose account has a staking part of someone else fails") {
    val s = Setup()
    val staked = s.honestOpen(aliceKey).copy(chunk = v => TransactionOutput(s.stakedAt, v, zero))
    submitFails(s.provider, s.openTx(staked), "Accounts: wrong account")
  }

  test("an open whose account also holds a token of another policy fails") {
    val s = Setup(junkToken = true)
    val junked = s
      .honestOpen(bobKey)
      .copy(chunk = v => TransactionOutput(s.accountsAt, v + junkValue, zero))
    submitFails(s.provider, s.openTx(junked, Bob), "Accounts: wrong account")
  }

  test("an open whose account carries a reference script fails") {
    val s = Setup()
    val loaded = s
      .honestOpen(aliceKey)
      .copy(chunk =
        v =>
          TransactionOutput.Babbage(
            s.accountsAt,
            v,
            Some(DatumOption.Inline(zero)),
            Some(ScriptRef(s.script))
          )
      )
    submitFails(s.provider, s.openTx(loaded), "Accounts: wrong account")
  }

  test("an open that also pays lovelace alone to the contract fails") {
    val s = Setup()
    val more: TxBuilder => TxBuilder = _.payTo(s.accountsAt, Value.ada(3), zero)
    submitFails(
      s.provider,
      s.openTx(s.honestOpen(aliceKey), more = more),
      "Accounts: foreign output at the contract"
    )
  }

  test("a Close redeemer does not authorize an open") {
    val s = Setup()
    val shape = s.honestOpen(aliceKey).copy(redeemer = AccountsRedeemer.Close(aliceKey).toData)
    submitFails(s.provider, s.openTx(shape), "Accounts: wrong tag burned")
  }

  test("an Update redeemer on the contract's withdrawal fails") {
    val s = Setup()
    val shape = s.honestOpen(aliceKey).copy(redeemer = AccountsRedeemer.Update(aliceKey).toData)
    submitFails(s.provider, s.openTx(shape), "Accounts: updates take no withdrawal")
  }

  test("a parasitic family naming the contract cannot add on its own") {
    val s = Setup()
    val parasite = s.parasite()
    submitFails(
      s.provider,
      parasite.addAlone(AccountsRedeemer.Open(aliceKey).toData),
      "Accounts: wrong tag minted"
    )
  }

  test("a parasitic family naming the contract cannot add beside an honest open") {
    val s = Setup()
    val parasite = s.parasite()
    submitFails(
      s.provider,
      s.openTx(s.honestOpen(aliceKey), evaluator = evalFor(6), more = parasite.addSteps),
      "Accounts: foreign token at the contract"
    )
    submitOk(s.provider, s.openTx(s.honestOpen(aliceKey)))
  }

  test("the honest update built by hand passes") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    submitOk(s.provider, s.updateTx(s.honestUpdate(aliceKey, BigInt(4_000_000L))))
    assert(s.alice.balance(aliceKey).await() == Right(BigInt(4_000_000L)))
  }

  test("spending another owner's account with one's own Update fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val theft = s
      .honestUpdate(aliceKey, BigInt(0))
      .copy(redeemer = AccountsRedeemer.Update(bobKey).toData, sponsor = Bob, signers = Set.empty)
    submitFails(s.provider, s.updateTx(theft), "Accounts: not the owner's account")
  }

  test("spending a UTxO at the contract that holds no account tag fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    submitOk(
      s.provider,
      TxBuilder(env)
        .payTo(s.accountsAt, Value.ada(5), BigInt(5_000_000L).toData)
        .complete(utxosOf(s.provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction
    )
    val bare = Utxo(utxosAt(s.provider, s.accountsAt).find((_, out) => out.value.isOnlyAda).get)
    val shape = s
      .honestUpdate(aliceKey, BigInt(0))
      .copy(account = bare, output = TransactionOutput(s.accountsAt, Value.ada(2), zero))
    submitFails(s.provider, s.updateTx(shape), "Accounts: not an account")
  }

  test("an update the owner does not sign fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val unsigned =
      s.honestUpdate(aliceKey, BigInt(20_000_000L)).copy(sponsor = Bob, signers = Set.empty)
    submitFails(s.provider, s.updateTx(unsigned), "Accounts: owner did not sign")
  }

  test("an update that sends the account to the owner's key fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val honest = s.honestUpdate(aliceKey, BigInt(10_000_000L))
    val away = honest.copy(output = moved(honest.output, Alice.address))
    submitFails(s.provider, s.updateTx(away), "Accounts: account not kept")
  }

  test("an update that writes the account back with a staking part of someone else fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val honest = s.honestUpdate(aliceKey, BigInt(10_000_000L))
    val staked = honest.copy(output = moved(honest.output, s.stakedAt))
    submitFails(s.provider, s.updateTx(staked), "Accounts: account not kept")
  }

  test("an update that adds a token of another policy to the account fails") {
    val s = Setup(junkToken = true)
    s.openBoth(deposit = 10_000_000L)
    val honest = s.honestUpdate(bobKey, BigInt(10_000_000L))
    val junked = honest.copy(output =
      TransactionOutput(s.accountsAt, honest.output.value + junkValue, BigInt(10_000_000L).toData)
    )
    submitFails(s.provider, s.updateTx(junked), "Accounts: account not kept")
  }

  test("an update that writes the account back with a reference script fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val honest = s.honestUpdate(aliceKey, BigInt(10_000_000L))
    val loaded = honest.copy(output =
      TransactionOutput.Babbage(
        s.accountsAt,
        honest.output.value,
        Some(DatumOption.Inline(BigInt(10_000_000L).toData)),
        Some(ScriptRef(s.script))
      )
    )
    submitFails(s.provider, s.updateTx(loaded), "Accounts: account not kept")
  }

  test("an update that writes the balance as a datum hash fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val honest = s.honestUpdate(aliceKey, BigInt(10_000_000L))
    val hashed = honest.copy(output =
      TransactionOutput.Shelley(
        s.accountsAt,
        honest.output.value,
        Some(DatumOption.Inline(BigInt(10_000_000L).toData).dataHash)
      )
    )
    submitFails(s.provider, s.updateTx(hashed), "Accounts: wrong balance")
  }

  test("an update to a negative balance fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    submitFails(
      s.provider,
      s.updateTx(s.honestUpdate(aliceKey, BigInt(-1))),
      "Accounts: negative balance"
    )
  }

  test("a withdrawal that takes more lovelace than the balance drops fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val honest = s.honestUpdate(aliceKey, BigInt(4_000_000L))
    val greedy = honest.copy(output = withCoin(honest.output, honest.output.value.coin.value - 1))
    submitFails(s.provider, s.updateTx(greedy), "Accounts: balance does not match its lovelace")
  }

  test("a deposit whose datum grows more than the lovelace paid in fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val honest = s.honestUpdate(aliceKey, BigInt(10_000_000L))
    val inflated = honest.copy(output =
      TransactionOutput(s.accountsAt, honest.output.value, BigInt(10_000_001L).toData)
    )
    submitFails(s.provider, s.updateTx(inflated), "Accounts: balance does not match its lovelace")
  }

  test("a close the owner does not sign fails") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    submitFails(s.provider, s.closeTx(aliceKey, Bob, Set.empty), "Accounts: owner did not sign")
  }

  test("an Open redeemer does not authorize a close") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    val tx =
      s.closeTx(aliceKey, Alice, Set(aliceAddrKey), Some(AccountsRedeemer.Open(aliceKey).toData))
    submitFails(s.provider, tx, "Accounts: wrong tag minted")
  }

  test("the honest close built by hand passes") {
    val s = Setup()
    s.openBoth(deposit = 10_000_000L)
    submitOk(s.provider, s.closeTx(aliceKey, Alice, Set(aliceAddrKey)))
    assert(s.alice.balance(aliceKey).await().isLeft)
  }

  test("a deregistration certificate of the contract's stake credential is refused") {
    val s = Setup()
    val tx = TxBuilder(env, quarterEval)
      .deregisterStake(
        StakeAddress(env.network, StakePayload.Script(s.script.scriptHash)),
        TwoArgumentPlutusScriptWitness.attached(s.script, ().toData)
      )
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Accounts: certificate refused")
  }

object AccountsTest:
  /** Alice's key, the owner of her account. */
  val aliceKey: PubKeyHash = PubKeyHash(Alice.addrKeyHash)

  /** Bob's key, the owner of his account. */
  val bobKey: PubKeyHash = PubKeyHash(Bob.addrKeyHash)

  /** Alice's key as a required signer. */
  val aliceAddrKey: AddrKeyHash = Alice.addrKeyHash

  /** The balance zero of a new account, as Data. */
  val zero: Data = BigInt(0).toData

  /** The seed of a parasitic family, Alice's second genesis UTxO. */
  val secondSeed: TransactionInput = Input(genesisHash, 1)

  /** A UTxO of Bob's in the genesis with a token of another policy, for the junk token tests. */
  val junkInput: TransactionInput = Input(genesisHash, 12)

  /** One token of another policy. */
  val junkValue: Value =
    Value.asset(InitTest.foreignPolicy, AssetName(ByteString.fromString("junk")), 1L)

  /** The lovelace of `utxo`. */
  def coinOf(utxo: Utxo): Long = utxo.output.value.coin.value

  /** `out` at `address`, with its value and its datum. */
  def moved(out: TransactionOutput, address: Address): TransactionOutput =
    TransactionOutput(address, out.value, out.inlineDatum.get)

  /** `out` with `coin` lovelace. */
  def withCoin(out: TransactionOutput, coin: Long): TransactionOutput =
    TransactionOutput(out.address, Value(Coin(coin), out.value.assets), out.inlineDatum.get)

  /** Budgets the transaction's units evenly over `n` scripts, for a transaction that runs `n`. */
  def evalFor(n: Int): PlutusScriptEvaluator = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / n,
      env.protocolParams.maxTxExecutionUnits.steps / n
    )
  )

  /** An open built by hand: the honest one from [[Setup.honestOpen]], or one change of it.
    *
    * @param chunk
    *   the account output made of the chunk tag's value (the tag and 2 ADA)
    */
  case class OpenShape(
      k: ByteString,
      datum: Data,
      redeemer: Data,
      signers: Set[AddrKeyHash],
      chunk: Value => TransactionOutput
  )

  /** An update built by hand: the honest one from [[Setup.honestUpdate]], or one change of it. */
  case class UpdateShape(
      account: Utxo,
      redeemer: Data,
      output: TransactionOutput,
      signers: Set[AddrKeyHash],
      sponsor: Party
  )

  /** A `Tombstone` family on a fresh emulator whose App is the accounts contract, created by Alice,
    * with the clients of Alice and of Bob.
    *
    * @param junkToken
    *   whether Bob holds [[junkValue]] from the genesis
    */
  case class Setup(junkToken: Boolean = false):
    /** The emulator. */
    val provider: Emulator = newProvider(
      if junkToken then Map(junkInput -> Output(Bob.address, junkValue + Value.ada(5)))
      else Map.empty
    )

    private val p = params(burn = Burn.Tombstone)

    /** The costed off-chain API of the family. */
    val o: SmttOffchain = offchain(p, costing)

    /** The off-chain API of the family that skips the scripts, so failing transactions build. */
    val uncosted: SmttOffchain = offchain(p, quarterEval)

    /** The accounts contract, with error traces. */
    val script: Script.PlutusV3 =
      AccountsContract.applied(AccountsParams(o.policyId)).withErrorTraces.script

    /** The enterprise address of the contract. */
    val accountsAt: Address = AccountsClient.accountsAddress(env.network, script)

    /** The contract's script with a staking part of someone else. */
    val stakedAt: Address = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Script(script.scriptHash),
      ShelleyDelegationPart.Script(o.policyId)
    )

    submitOk(
      provider,
      o.create(utxosOf(provider, Alice) - secondSeed, script, None, Alice.address, Alice.signer)
    )

    /** `c` once it has verified the family, as attaching does. */
    def verified(c: SmttClient): SmttClient =
      assert(c.verify().await() == Right(()))
      c

    /** Alice's client of the family. */
    val aliceClient: SmttClient = verified(
      SmttClient(provider, o, script, Alice.address, Alice.signer)
    )

    /** Alice's accounts client. */
    val alice: AccountsClient = AccountsClient(aliceClient)

    /** Bob's accounts client. */
    val bob: AccountsClient =
      AccountsClient(verified(SmttClient(provider, o, script, Bob.address, Bob.signer)))

    /** The accounts client of `party` over `chain`, whose waits for the view pause a millisecond:
      * a refusal `chain` makes up names an input the view still shows, and each wait runs out.
      */
    def over(chain: Interposed, party: Party): AccountsClient =
      val quick = SmttClient.Confirmation(catchUp = CatchUp(firstDelayMs = 1L, maxDelayMs = 1L))
      AccountsClient(verified(SmttClient(chain, o, script, party.address, party.signer, quick)))

    /** The account of `owner` now. */
    def account(owner: PubKeyHash): Utxo = ok(aliceClient.lookup(owner.hash).await()).get

    /** Alice and Bob open their accounts and deposit `deposit` each. */
    def openBoth(deposit: Long): Unit =
      assert(alice.open(aliceKey).await().isRight)
      assert(bob.open(bobKey).await().isRight)
      assert(alice.deposit(aliceKey, deposit).await().isRight)
      assert(bob.deposit(bobKey, deposit).await().isRight)

    /** The honest open of `owner`'s account. */
    def honestOpen(owner: PubKeyHash): OpenShape = OpenShape(
      k = AccountsClient.addressOf(owner),
      datum = zero,
      redeemer = AccountsRedeemer.Open(owner).toData,
      signers = Set(AddrKeyHash.fromByteString(owner.hash)),
      chunk = v => TransactionOutput(accountsAt, v, zero)
    )

    /** The open of `shape`, sponsored by `sponsor`, built without running the scripts, with the
      * steps `more` after its own.
      */
    def openTx(
        shape: OpenShape,
        sponsor: Party = Alice,
        evaluator: PlutusScriptEvaluator = quarterEval,
        more: TxBuilder => TxBuilder = identity
    ): Transaction =
      val chunkOut: Value => TransactionOutput =
        if shape.datum == zero then shape.chunk
        else v => TransactionOutput(accountsAt, v, shape.datum)
      more(addSteps(o, shape.k, shape.redeemer, chunkOut, script)(TxBuilder(env, evaluator)))
        .requireSignatures(shape.signers)
        .complete(utxosOf(provider, sponsor), sponsor.address)
        .sign(sponsor.signer)
        .transaction

    /** The steps of an add of `k` in the family of `family`, with the chunk `chunkOut` makes of
      * the chunk tag's value and the withdrawal of `contract` with `redeemer`.
      */
    def addSteps(
        family: SmttOffchain,
        k: ByteString,
        redeemer: Data,
        chunkOut: Value => TransactionOutput,
        contract: Script.PlutusV3
    ): TxBuilder => TxBuilder =
      b =>
        val n = IntervalTree.numberOf(k)
        val interval = utxosAt(provider, family.intervalAddress(None))
          .map(Utxo(_))
          .find(u =>
            IntervalTree.boundsOf(family.indexId, u).exists((lo, hi) => lo <= n && n <= hi)
          )
          .get
        val name = chunk(k)
        val old = datumOf(interval)
        val written = TransactionOutput(
          interval.output.address,
          Value(interval.output.value.coin + Coin.ada(1), interval.output.value.assets),
          IntervalDatum(Pool.insert(k, old.names), old.app, old.minter).toData
        )
        def mintRedeemer(tx: Transaction): Data =
          val outputs = tx.body.value.outputs.map(_.value)
          MinterAction
            .Add(
              k,
              BigInt(tx.body.value.inputs.toSeq.indexOf(interval.input)),
              BigInt(outputs.indexWhere(_.address == interval.output.address)),
              BigInt(
                outputs.indexWhere(
                  _.value.assets.assets.get(family.policyId).exists(_.contains(name))
                )
              )
            )
            .toData
        b.spend(interval, (_: Transaction) => ().toData, family.indexScript)
          .mint(family.minterScript, Map(name -> 1L), mintRedeemer)
          .output(written)
          .output(chunkOut(Value.asset(family.policyId, name, 1L, Coin.ada(2))))
          .withdrawRewards(
            StakeAddress(env.network, StakePayload.Script(contract.scriptHash)),
            Coin.zero,
            TwoArgumentPlutusScriptWitness.attached(contract, redeemer)
          )

    /** The honest update of `owner`'s account to `newBalance`, sponsored and signed by the owner.
      */
    def honestUpdate(owner: PubKeyHash, newBalance: BigInt): UpdateShape =
      val acc = account(owner)
      val old = AccountsClient.balanceOf(acc).toOption.get
      val coin = Coin(acc.output.value.coin.value + (newBalance - old).toLong)
      UpdateShape(
        account = acc,
        redeemer = AccountsRedeemer.Update(owner).toData,
        output = TransactionOutput(
          acc.output.address,
          Value(coin, acc.output.value.assets),
          newBalance.toData
        ),
        signers = Set(AddrKeyHash.fromByteString(owner.hash)),
        sponsor = if owner == aliceKey then Alice else Bob
      )

    /** The update of `shape`, built without running the scripts. */
    def updateTx(shape: UpdateShape): Transaction =
      TxBuilder(env, quarterEval)
        .spend(shape.account, shape.redeemer, script)
        .output(shape.output)
        .requireSignatures(shape.signers)
        .complete(utxosOf(provider, shape.sponsor), shape.sponsor.address)
        .sign(shape.sponsor.signer)
        .transaction

    /** The close of `owner`'s account, sponsored by `sponsor` with the required `signers`, with
      * `redeemer` for the spend and the withdrawal, built without running the scripts.
      */
    def closeTx(
        owner: PubKeyHash,
        sponsor: Party,
        signers: Set[AddrKeyHash],
        redeemer: Option[Data] = None
    ): Transaction =
      uncosted.burn(
        utxosOf(provider, sponsor),
        account(owner),
        script,
        redeemer.getOrElse(AccountsRedeemer.Close(owner).toData),
        sponsor.address,
        sponsor.signer,
        requiredSigners = signers
      )

    /** A parasitic `Tombstone` family that names this contract as its App, created by Alice. */
    def parasite(): Parasite = Parasite(this)

  /** A family seeded by [[secondSeed]] whose App is the contract of `s`, and its adds. */
  class Parasite(s: Setup):
    /** Its off-chain API, untraced, so a transaction of both families fits. */
    val o: SmttOffchain =
      SmttOffchain(env, quarterEval, IndexParams.of(secondSeed, FamilyRules(4, Burn.Tombstone)))

    submitOk(
      s.provider,
      o.create(
        utxosOf(s.provider, Alice),
        s.script,
        None,
        Alice.address,
        Alice.signer,
        registered = true
      )
    )

    private val k = IntervalTree.addressOf(ByteString.fromString("parasite"))

    /** The steps of the parasite's add of its chunk into the contract's address. */
    val addSteps: TxBuilder => TxBuilder = b =>
      val name = chunk(k)
      val root = Utxo(utxosAt(s.provider, o.intervalAddress(None)).head)
      val old = datumOf(root)
      val written = TransactionOutput(
        root.output.address,
        Value(root.output.value.coin + Coin.ada(1), root.output.value.assets),
        IntervalDatum(Pool.insert(k, old.names), old.app, old.minter).toData
      )
      def addRedeemer(tx: Transaction): Data =
        val outputs = tx.body.value.outputs.map(_.value)
        MinterAction
          .Add(
            k,
            BigInt(tx.body.value.inputs.toSeq.indexOf(root.input)),
            BigInt(outputs.indexWhere(_.address == root.output.address)),
            BigInt(
              outputs.indexWhere(_.value.assets.assets.get(o.policyId).exists(_.contains(name)))
            )
          )
          .toData
      b.spend(root, (_: Transaction) => ().toData, o.indexScript)
        .mint(o.minterScript, Map(name -> 1L), addRedeemer)
        .output(written)
        .payTo(s.accountsAt, Value.asset(o.policyId, name, 1L), zero)

    /** The parasite's add alone, authorized by the contract's withdrawal with `redeemer`. */
    def addAlone(redeemer: Data): Transaction =
      addSteps(TxBuilder(env, quarterEval))
        .withdrawRewards(
          StakeAddress(env.network, StakePayload.Script(s.script.scriptHash)),
          Coin.zero,
          TwoArgumentPlutusScriptWitness.attached(s.script, redeemer)
        )
        .requireSignatures(Set(aliceAddrKey))
        .complete(utxosOf(s.provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction
