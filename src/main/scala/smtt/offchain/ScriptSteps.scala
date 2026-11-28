package smtt.offchain

import scalus.cardano.ledger.{AssetName, Script, ScriptHash, Transaction, Utxo}
import scalus.cardano.txbuilder.{TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.uplc.builtin.Data

/** The builder steps that run a script, each either with the script attached to the transaction
  * or with the script read from a reference UTxO, when `refs` holds one for its hash.
  *
  * @param refs
  *   the UTxOs that carry a script as a reference script, by the script's hash
  */
final case class ScriptSteps(refs: Map[ScriptHash, Utxo]):
  /** `b` with the reference UTxOs of those of `scripts` that have one, each once. */
  def referencing(b: TxBuilder, scripts: Script.PlutusV3*): TxBuilder =
    scripts.map(_.scriptHash).distinct.flatMap(refs.get) match
      case Seq()         => b
      case first +: rest => b.references(first, rest*)

  /** Spends `utxo`, locked by `script`, with the redeemer `redeemer` builds. */
  def spend(
      b: TxBuilder,
      utxo: Utxo,
      redeemer: Transaction => Data,
      script: Script.PlutusV3
  ): TxBuilder =
    if refs.contains(script.scriptHash) then b.spend(utxo, redeemer)
    else b.spend(utxo, redeemer, script)

  /** Mints `assets` under `script`'s policy with the redeemer `redeemer` builds. */
  def mint(
      b: TxBuilder,
      script: Script.PlutusV3,
      assets: Map[AssetName, Long],
      redeemer: Transaction => Data
  ): TxBuilder =
    if refs.contains(script.scriptHash) then b.mint(script.scriptHash, assets, redeemer)
    else b.mint(script, assets, redeemer)

  /** The witness of a purpose of `script` with two arguments (reward, certify). */
  def witness(script: Script.PlutusV3, redeemer: Data): TwoArgumentPlutusScriptWitness =
    if refs.contains(script.scriptHash) then TwoArgumentPlutusScriptWitness.reference(redeemer)
    else TwoArgumentPlutusScriptWitness.attached(script, redeemer)
