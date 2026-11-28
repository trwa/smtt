package smtt.example

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{StakeAddress, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{NativeScriptWitness, TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.testing.kit.Party
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.testing.kit.ScalusTest
import scalus.testing.kit.TestUtil
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import scalus.utils.await
import smtt.example.onchain.RamParams

class RamValidatorTest extends AnyFunSuite, ScalusTest:
  import RamValidatorTest.*

  test("registering the stake credential of App succeeds") {
    val provider = newProvider()
    submitOk(provider, registrationTx(provider))
  }

  test("a delegation certificate is refused") {
    val provider = newProvider()
    submitOk(provider, registrationTx(provider))
    submitFails(provider, delegationTx(provider), "Ram: certificate refused")
  }

  test("a deregistration certificate is refused") {
    val provider = newProvider()
    submitOk(provider, registrationTx(provider))
    submitFails(provider, deregistrationTx(provider), "Ram: certificate refused")
  }

  test("an add signed by the admin succeeds") {
    val provider = newProvider()
    submitOk(provider, registrationTx(provider))
    submitOk(provider, addTx(provider, Alice))
  }

  test("an add not signed by the admin is refused") {
    val provider = newProvider()
    submitOk(provider, registrationTx(provider))
    submitFails(provider, addTx(provider, Bob), "Ram: admin did not sign")
  }

  test("a withdrawal that mints no tag is refused, even signed by the admin") {
    val provider = newProvider()
    submitOk(provider, registrationTx(provider))
    submitFails(provider, zeroWithdrawalTx(provider, Alice), "Ram: wrong tag minted")
  }

  test("a burn signed by the admin succeeds through the withdrawal") {
    val (provider, locked) = providerWithLockedTag()
    submitOk(provider, registrationTx(provider))
    submitOk(provider, burnTx(provider, locked, chunkTag, withdraw = true))
    assert(utxosAtV(provider).isEmpty)
  }

  test("a burn not signed by the admin is refused in the withdrawal") {
    val (provider, locked) = providerWithLockedTag()
    submitOk(provider, registrationTx(provider))
    submitFails(
      provider,
      burnTx(provider, locked, chunkTag, withdraw = true, signer = Bob),
      "Ram: admin did not sign"
    )
  }

  test("a spend of a UTxO at App without a chunk tag is refused") {
    val provider = newProvider()
    submitOk(provider, fundsTx(provider))
    val funds = Utxo(utxosAtV(provider).head)
    submitFails(provider, spendFundsTx(provider, funds), "Ram: refused")
  }

  test("a spend signed by the admin that keeps the chunk tag succeeds") {
    val (provider, locked) = providerWithLockedTag()
    submitOk(provider, spendTx(provider, locked, Alice, backToV = true, keepTag = true))
  }

  test("a spend signed by the admin that burns the chunk tag succeeds") {
    val (provider, locked) = providerWithLockedTag()
    submitOk(provider, burnTx(provider, locked, chunkTag))
    assert(utxosAtV(provider).isEmpty)
  }

  test("a spend that burns another tag of the policy and moves its own away is refused") {
    val (provider, locked) = providerWithLockedTag()
    submitFails(provider, burnTx(provider, locked, otherTag), "Ram: chunk tag not kept")
  }

  test("a spend not signed by the admin is refused") {
    val (provider, locked) = providerWithLockedTag()
    submitFails(
      provider,
      spendTx(provider, locked, Bob, backToV = true, keepTag = true),
      "Ram: admin did not sign"
    )
  }

  test("a spend that moves the chunk tag to another address is refused") {
    val (provider, locked) = providerWithLockedTag()
    submitFails(
      provider,
      spendTx(provider, locked, Alice, backToV = false, keepTag = true),
      "Ram: chunk tag not kept"
    )
  }

  test("a spend that strips the chunk tag from the continuing output is refused") {
    val (provider, locked) = providerWithLockedTag()
    submitFails(
      provider,
      spendTx(provider, locked, Alice, backToV = true, keepTag = false),
      "Ram: chunk tag not kept"
    )
  }

object RamValidatorTest extends ScalusTest:
  private given env: CardanoInfo = TestUtil.testEnvironment

  /** Minter of the tests: a native script Alice signs, so a test mints a tag by hand. */
  private val minterScript =
    Script.Native(Timelock.Signature(AddrKeyHash.fromByteString(Alice.addrKeyHash)))
  private val minter = minterScript.scriptHash
  private val chunkTag = AssetName(ByteString.fromHex("01" + "00" * 30 + "07"))

  /** A second tag of the policy, which Alice keeps in her wallet. */
  private val otherTag = AssetName(ByteString.fromHex("01" + "00" * 30 + "08"))

  private val params = RamParams(minter, PubKeyHash(Alice.addrKeyHash))

  /** The example contract applied to its parameters, with error traces so a failure shows its
    * message.
    */
  private val v = RamContract.applied(params).withErrorTraces

  private val stakeAddress = StakeAddress(env.network, StakePayload.Script(v.script.scriptHash))

  private val witness = TwoArgumentPlutusScriptWitness.attached(v.script, ().toData)

  /** Builds with the evaluator that skips the scripts, so a failing transaction is built anyway. */
  private val noEval = PlutusScriptEvaluator.constMaxBudget(env)

  /** Skips the scripts like [[noEval]], with a third of the transaction budget per script, so a
    * transaction that runs two scripts stays under the ledger's limit.
    */
  private val thirdEval = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / 3,
      env.protocolParams.maxTxExecutionUnits.steps / 3
    )
  )

  def newProvider(): Emulator = Emulator(
    initialUtxos = Map(
      Input(genesisHash, 0) -> Output(Alice.address, Value.ada(10_000)),
      Input(genesisHash, 1) -> Output(Bob.address, Value.ada(10_000))
    )
  )

  private def utxosOf(provider: Emulator, party: Party) =
    provider.findUtxos(party.address).await().toOption.get

  /** The UTxOs at the address of App now. */
  def utxosAtV(provider: Emulator): Utxos =
    provider.findUtxos(v.address(env.network)).await().toOption.get

  /** Alice registers the stake credential of App and pays the deposit. */
  def registrationTx(provider: Emulator): Transaction =
    TxBuilder(env, noEval)
      .registerStake(stakeAddress, witness)
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction

  def deregistrationTx(provider: Emulator): Transaction =
    TxBuilder(env, noEval)
      .deregisterStake(stakeAddress, witness)
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction

  /** Alice delegates the votes of App's stake credential to the predefined DRep that always
    * abstains, which needs no registration, with App as the certify witness.
    */
  def delegationTx(provider: Emulator): Transaction =
    TxBuilder(env, noEval)
      .delegateVoteToDRep(stakeAddress, DRep.AlwaysAbstain, witness)
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction

  /** A withdrawal of zero lovelace: it runs the reward purpose of App, the add authorization.
    * `signer` pays and is a required signer: the script context lists only the required signers
    * as signatories, never the other witness keys.
    */
  def zeroWithdrawalTx(provider: Emulator, signer: Party): Transaction =
    TxBuilder(env, noEval)
      .withdrawRewards(stakeAddress, Coin.zero, witness)
      .requireSignature(AddrKeyHash.fromByteString(signer.addrKeyHash))
      .complete(utxosOf(provider, signer), signer.address)
      .sign(signer.signer)
      .transaction

  /** Alice mints two chunk tags, pays one to App and keeps the other: the state a spend test starts
    * from.
    */
  def providerWithLockedTag(): (Emulator, Utxo) =
    val provider = newProvider()
    val mintTx = TxBuilder(env, noEval)
      .mint(minter, Map(chunkTag -> 1L, otherTag -> 1L), NativeScriptWitness.attached(minterScript))
      .payTo(v.address(env.network), Value.asset(minter, chunkTag, 1L, Coin.ada(5)), ())
      .payTo(Alice.address, Value.asset(minter, otherTag, 1L, Coin.ada(2)))
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(provider, mintTx)
    val locked = provider.findUtxos(v.address(env.network)).await().toOption.get.head
    (provider, Utxo(locked))

  /** Spends the locked tag. `backToV` and `keepTag` choose where the output goes and what it holds.
    */
  def spendTx(
      provider: Emulator,
      locked: Utxo,
      signer: Party,
      backToV: Boolean,
      keepTag: Boolean
  ): Transaction =
    val to = if backToV then v.address(env.network) else signer.address
    val value =
      if keepTag then Value.asset(minter, chunkTag, 1L, Coin.ada(5)) else Value.ada(5)
    TxBuilder(env, noEval)
      .spend(locked, (), v)
      .requireSignature(AddrKeyHash.fromByteString(signer.addrKeyHash))
      .payTo(to, value, ())
      .complete(utxosOf(provider, signer), signer.address)
      .sign(signer.signer)
      .transaction

  /** Alice spends the locked tag, burns the tag `burned` from wherever it is and takes the
    * chunk's lovelace. With `withdraw` the transaction also withdraws from App, which runs its
    * reward purpose, the burn authorization; `signer` is then the required signer, and Alice's
    * key still signs the transaction, which Minter needs.
    */
  def burnTx(
      provider: Emulator,
      locked: Utxo,
      burned: AssetName,
      withdraw: Boolean = false,
      signer: Party = Alice
  ): Transaction =
    val wallet = utxosOf(provider, Alice).filter { case (_, out) =>
      out.value.assets.assets.get(minter).exists(_.contains(burned))
    }
    val base = TxBuilder(env, if withdraw then thirdEval else noEval)
      .spend(locked, (), v)
      .spend(wallet)
      .mint(minter, Map(burned -> -1L), NativeScriptWitness.attached(minterScript))
      .requireSignature(AddrKeyHash.fromByteString(signer.addrKeyHash))
    val built = if withdraw then base.withdrawRewards(stakeAddress, Coin.zero, witness) else base
    val signed = built
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
    (if signer == Alice then signed else signed.sign(signer.signer)).transaction

  /** The add of a chunk tag: `signer` is the required signer of a transaction that mints the tag,
    * pays it to App and withdraws zero from App, which runs App's reward purpose, the add
    * authorization. Alice's key signs it too, which Minter needs.
    */
  def addTx(provider: Emulator, signer: Party): Transaction =
    val signed = TxBuilder(env, noEval)
      .mint(minter, Map(chunkTag -> 1L), NativeScriptWitness.attached(minterScript))
      .payTo(v.address(env.network), Value.asset(minter, chunkTag, 1L, Coin.ada(5)), ())
      .withdrawRewards(stakeAddress, Coin.zero, witness)
      .requireSignature(AddrKeyHash.fromByteString(signer.addrKeyHash))
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
    (if signer == Alice then signed else signed.sign(signer.signer)).transaction

  /** Alice pays lovelace to App without a tag: funds that are not a chunk. */
  def fundsTx(provider: Emulator): Transaction =
    TxBuilder(env, noEval)
      .payTo(v.address(env.network), Value.ada(5), ())
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction

  /** Alice, the admin, spends the funds at App and pays them back to App. */
  def spendFundsTx(provider: Emulator, funds: Utxo): Transaction =
    TxBuilder(env, noEval)
      .spend(funds, (), v)
      .requireSignature(AddrKeyHash.fromByteString(Alice.addrKeyHash))
      .payTo(v.address(env.network), Value.ada(5), ())
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction

  def submitOk(provider: Emulator, tx: Transaction): Unit =
    provider.submit(tx).await() match
      case Left(e)  => fail(s"submit failed: $e")
      case Right(_) => ()

  /** The transaction is refused and the script log of the refusal holds `message`. */
  def submitFails(provider: Emulator, tx: Transaction, message: String): Unit =
    provider.submit(tx).await() match
      case Left(e) =>
        assert(e.toString.contains(message), s"expected '$message' in: $e")
        ()
      case Right(_) => fail(s"expected a refusal with '$message', but the transaction passed")
