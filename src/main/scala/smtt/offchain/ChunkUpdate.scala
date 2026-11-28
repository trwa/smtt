package smtt.offchain

import scalus.cardano.address.Address
import scalus.cardano.ledger.{Script, Transaction, Utxo, Utxos}
import scalus.cardano.txbuilder.{TransactionSigner, TxBuilder}

/** The transaction that writes a piece of state: it spends a chunk at App and lets App's rules
  * decide where it goes. It touches no interval and mints nothing, so it never waits for an add.
  */
object ChunkUpdate:
  /** Spends `chunk` at `app` (App) with the redeemer of `auth`, then applies `rewrite`, the
    * steps that write the chunk back or move it, and the extra steps of `auth`; balanced over
    * `utxos`, the sponsor's, and signed by `signer`.
    *
    * @param offchain
    *   the family, for its network, its evaluator and its reference scripts
    * @param rewrite
    *   the outputs (and any other steps) App's spend wants, for example the chunk at the same
    *   address with its tag and a new inline datum
    */
  def transaction(
      offchain: SmttOffchain,
      utxos: Utxos,
      chunk: Utxo,
      app: Script.PlutusV3,
      auth: AppAuth,
      rewrite: TxBuilder => TxBuilder,
      sponsor: Address,
      signer: TransactionSigner
  ): Transaction =
    val steps = ScriptSteps(offchain.scriptRefs)
    val referenced = steps.referencing(TxBuilder(offchain.env, offchain.evaluator), app)
    val spent = steps.spend(referenced, chunk, _ => auth.redeemer, app)
    auth
      .extra(rewrite(spent))
      .requireSignatures(auth.signers ++ Outputs.sponsorKey(sponsor))
      .complete(utxos, sponsor)
      .sign(signer)
      .transaction
