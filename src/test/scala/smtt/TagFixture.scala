package smtt

import org.scalatest.Assertions.fail
import scalus.cardano.address.Address
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.testing.kit.Party
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.testing.kit.TestUtil
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import scalus.utils.await
import smtt.example.RamContract
import smtt.example.onchain.RamParams
import smtt.offchain.SmttOffchain
import smtt.onchain.{Burn, FamilyRules, IndexParams}

/** The shared emulator setup of the tag tests: a funded Alice, both scripts of a family with error
  * traces, and the submit helpers of the testkit.
  */
object TagFixture:
  given env: CardanoInfo = TestUtil.testEnvironment

  /** The seed of every family in the tests: the first genesis UTxO, Alice's. */
  val seedInput: TransactionInput = Input(genesisHash, 0)

  /** Index with error traces, so a failure carries its message. */
  private val tracedIndex: PlutusV3[Data => Data => Unit] = IndexContract.compiled.withErrorTraces

  /** Minter with error traces, so a failure carries its message. */
  private val tracedMinter: PlutusV3[Data => Data => Unit] = MinterContract.compiled.withErrorTraces

  /** Builds with the evaluator that skips the scripts, so a failing transaction is built anyway. */
  val noEval: PlutusScriptEvaluator = PlutusScriptEvaluator.constMaxBudget(env)

  /** Skips the scripts like [[noEval]], with a quarter of the transaction budget per script, so a
    * transaction that runs up to four scripts stays under the ledger's limit.
    */
  val quarterEval: PlutusScriptEvaluator = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / 4,
      env.protocolParams.maxTxExecutionUnits.steps / 4
    )
  )

  /** Runs and costs every script, as a real submitter does. */
  val costing: PlutusScriptEvaluator =
    PlutusScriptEvaluator(env, EvaluatorMode.EvaluateAndComputeCost)

  /** The parameters of a test family. */
  def params(burn: Burn = Burn.Disabled, threshold: BigInt = BigInt(4)): IndexParams =
    IndexParams.of(seedInput, FamilyRules(threshold, burn))

  /** The off-chain API of a family, over the traced scripts. */
  def offchain(p: IndexParams, evaluator: PlutusScriptEvaluator): SmttOffchain =
    SmttOffchain(env, evaluator, p, tracedIndex, tracedMinter)

  /** A fresh emulator, the costed off-chain API and the uncosted one (it builds failing
    * transactions too) of the family chosen by `burn` and `threshold`.
    */
  def createSetup(
      burn: Burn = Burn.Disabled,
      threshold: BigInt = BigInt(4)
  ): (Emulator, SmttOffchain, SmttOffchain) =
    val p = params(burn, threshold)
    (newProvider(), offchain(p, costing), offchain(p, noEval))

  /** Alice holds the seed and two more UTxOs, Bob one. */
  val genesisUtxos: Utxos = Map(
    seedInput -> Output(Alice.address, Value.ada(10_000)),
    Input(genesisHash, 1) -> Output(Alice.address, Value.ada(10_000)),
    Input(genesisHash, 2) -> Output(Alice.address, Value.ada(10_000)),
    Input(genesisHash, 3) -> Output(Bob.address, Value.ada(10_000))
  )

  /** A fresh emulator over [[genesisUtxos]] and `extra`. */
  def newProvider(extra: Utxos = Map.empty): Emulator =
    Emulator(initialUtxos = genesisUtxos ++ extra)

  /** The example App of a family: Alice is its admin. */
  def contractOf(o: SmttOffchain): PlutusV3[Data => Unit] =
    RamContract.applied(RamParams(o.policyId, PubKeyHash(Alice.addrKeyHash))).withErrorTraces

  /** The UTxOs of `party` now. */
  def utxosOf(provider: Emulator, party: Party): Utxos =
    provider.findUtxos(party.address).await().toOption.get

  /** The UTxOs at `address` now. */
  def utxosAt(provider: Emulator, address: Address): Utxos =
    provider.findUtxos(address).await().toOption.get

  /** Alice creates the family of `o` with App from [[contractOf]]; returns the transaction. */
  def created(provider: Emulator, o: SmttOffchain): Transaction =
    val tx = o.create(
      utxosOf(provider, Alice),
      contractOf(o).script,
      None,
      Alice.address,
      Alice.signer
    )
    submitOk(provider, tx)
    tx

  /** The transaction is accepted. */
  def submitOk(provider: Emulator, tx: Transaction): Unit =
    provider.submit(tx).await() match
      case Left(e)  => fail(s"submit failed: $e")
      case Right(_) => ()

  /** The transaction is refused and the script log of the refusal holds `message`. */
  def submitFails(provider: Emulator, tx: Transaction, message: String): Unit =
    provider.submit(tx).await() match
      case Left(e) =>
        if !e.toString.contains(message) then fail(s"expected '$message' in: $e")
      case Right(_) => fail(s"expected a refusal with '$message', but the transaction passed")
