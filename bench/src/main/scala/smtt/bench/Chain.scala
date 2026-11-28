package smtt.bench

import scalus.cardano.address.Address
import scalus.cardano.ledger.*
import scalus.cardano.ledger.utils.MinCoinSizedTransactionOutput
import scalus.cardano.node.{Emulator, SubmitError}
import scalus.cardano.txbuilder.TxBuilder
import scalus.testing.kit.Party
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data
import scalus.utils.await

/** How the transactions carry their scripts. */
enum Scripts:
  /** Each script is a witness of every transaction that runs it. */
  case Attached

  /** Each script sits once in a reference UTxO, which the transactions that run it read. */
  case Referenced

/** The emulator setup every measurement shares: the protocol parameters, the evaluators, funded
  * parties and the submit helpers.
  */
object Chain:
  /** The network and protocol parameters of every measurement: Scalus 1.5.0's
    * `CardanoInfo.mainnet`, which the emulator's default context uses too.
    */
  given env: CardanoInfo = CardanoInfo.mainnet

  /** Runs and costs every script, as a real submitter does. */
  val costing: PlutusScriptEvaluator =
    PlutusScriptEvaluator(env, EvaluatorMode.EvaluateAndComputeCost)

  /** Skips the scripts with a quarter of the transaction budget each, so a transaction a script
    * refuses is still built and the emulator's refusal can be read.
    */
  val uncosted: PlutusScriptEvaluator = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / 4,
      env.protocolParams.maxTxExecutionUnits.steps / 4
    )
  )

  /** The genesis UTxO number `index`. */
  def genesis(index: Int): TransactionInput = TransactionInput(genesisHash, index)

  /** `count` genesis UTxOs of `ada` each for `party`, numbered from `from`. */
  def funds(party: Party, from: Int, count: Int, ada: Long): Utxos =
    (from until from + count).map(i => genesis(i) -> Output(party.address, Value.ada(ada))).toMap

  /** A fresh emulator over `utxos`. */
  def emulator(utxos: Utxos): Emulator = Emulator(initialUtxos = utxos)

  /** The UTxOs at `address` now. */
  def utxosAt(provider: Emulator, address: Address): Utxos =
    provider.findUtxos(address).await().fold(e => throw IllegalStateException(e.toString), identity)

  /** Submits `tx` and waits for the answer. */
  def submit(provider: Emulator, tx: Transaction): Either[SubmitError, TransactionHash] =
    provider.submit(tx).await()

  /** Submits `tx`, failing when the emulator refuses it. */
  def submitOk(provider: Emulator, tx: Transaction): Unit =
    submit(provider, tx).left.foreach(e => throw IllegalStateException(s"refused: $e"))

  /** `u` written back with `datum`, its lovelace topped up to the min-ADA of the new datum. */
  def writtenBack(u: Utxo, datum: Data): TransactionOutput =
    val unpaid = TransactionOutput(u.output.address, u.output.value, datum)
    val minAda = minAdaOf(unpaid)
    val coin = if minAda > u.output.value.coin then minAda else u.output.value.coin
    TransactionOutput(u.output.address, Value(coin, u.output.value.assets), datum)

  /** The min-ADA of `out` under the protocol parameters of [[env]]. */
  def minAdaOf(out: TransactionOutput): Coin =
    MinCoinSizedTransactionOutput.computeMinAda(Sized(out), env.protocolParams)

  /** Deploys each of `scripts` to a reference UTxO at Bob's address (out of Alice's fee inputs),
    * paid from Alice's UTxO `from`; the transaction, and the UTxOs by script hash.
    */
  def deploy(
      provider: Emulator,
      scripts: Seq[Script.PlutusV3],
      from: TransactionInput
  ): (Transaction, Map[ScriptHash, Utxo]) =
    val outputs = scripts.map { s =>
      val bare = TransactionOutput(Bob.address, Value.lovelace(0), None, Some(ScriptRef(s)))
      TransactionOutput(Bob.address, Value(minAdaOf(bare)), None, Some(ScriptRef(s)))
    }
    val input = Utxo(from, utxosAt(provider, Alice.address)(from))
    val tx = outputs
      .foldLeft(TxBuilder(env).spend(input))(_.output(_))
      .complete(Map.empty, Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(provider, tx)
    val refs = scripts.map { s =>
      val index = tx.body.value.outputs.indexWhere(_.value.scriptRef.contains(ScriptRef(s)))
      s.scriptHash -> Utxo(TransactionInput(tx.id, index), tx.body.value.outputs(index).value)
    }
    (tx, refs.toMap)
