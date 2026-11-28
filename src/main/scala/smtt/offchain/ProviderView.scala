package smtt.offchain

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

import scalus.cardano.ledger.{PolicyId, Transaction, TransactionInput, TransactionOutput}
import scalus.cardano.node.{BlockchainProvider, UtxoQuery, UtxoQueryError, UtxoSource}

/** How [[Submission]] waits for a provider whose view of the UTxOs lags the ledger: it reads the
  * view again, within the bound of [[CatchUp]], until the view shows what it waits for.
  *
  * It reads the view the way the client does: the UTxOs at an address, and the UTxOs that hold
  * a token of the family. A wait that runs out of reads ends without an error, and so does a read
  * the provider answers with an error: the next read of the operation decides what happens then.
  *
  * @param family
  *   the policies of the family's tokens, Index's and Minter's
  */
final private[offchain] class ProviderView(
    provider: BlockchainProvider,
    family: Set[PolicyId],
    bound: CatchUp
):
  private given ExecutionContext = provider.executionContext

  /** Waits until the view shows the effect of the confirmed `tx`: every output of it listed at
    * its address and as the holder of each token of the family it holds, and each token of the
    * family that `tx` burns held by no UTxO.
    */
  def applied(tx: Transaction): Future[Unit] =
    val body = tx.body.value
    val outputs =
      body.outputs.map(_.value).zipWithIndex.map((out, i) => TransactionInput(tx.id, i) -> out)
    val burned = body.mint.toSeq.flatMap(_.assets).flatMap { (policy, names) =>
      names.collect { case (name, n) if n < 0 && family(policy) => (policy, name) }
    }
    waited {
      val atAddresses = outputs.groupBy(_._2.address).toSeq.map { (address, outs) =>
        listed(UtxoSource.FromAddress(address))(listing => outs.forall(o => listing.contains(o._1)))
      }
      val asHolders = outputs.flatMap((input, out) =>
        tokensOf(out).map(source => listed(source)(_.contains(input)))
      )
      val gone = burned.map((policy, name) => listed(UtxoSource.FromAsset(policy, name))(_.isEmpty))
      all(atAddresses ++ asHolders ++ gone)
    }

  /** Waits until the view no longer shows a state that the ledger refused `tx` over, spending an
    * input that is gone: until it shows none of `unavailable`, or, when the refusal names no
    * input, until it shows one input of `tx` gone.
    */
  def spent(unavailable: Set[TransactionInput], tx: Transaction): Future[Unit] =
    val suspects = if unavailable.nonEmpty then unavailable else tx.body.value.inputs.toSet
    waited {
      Future
        .sequence(suspects.toSeq.map(hidden))
        .map(seen =>
          if seen.contains(None) then None
          else if unavailable.nonEmpty then Some(seen.forall(_.contains(true)))
          else Some(seen.exists(_.contains(true)))
        )
    }

  /** Whether the view shows `input` nowhere: not at the address of its output, not as the holder
    * of a token of the family. Its output is read by its transaction, which on Blockfrost lists
    * spent outputs too; when the view has no output there, `input` is gone already.
    */
  private def hidden(input: TransactionInput): Future[Option[Boolean]] =
    query(UtxoSource.FromTransaction(input.transactionId)).flatMap {
      case None          => Future.successful(None)
      case Some(outputs) =>
        outputs.get(input) match
          case None      => Future.successful(Some(true))
          case Some(out) =>
            val sources = UtxoSource.FromAddress(out.address) +: tokensOf(out)
            all(sources.map(source => listed(source)(!_.contains(input))))
    }

  /** The sources that list the holder of each token of the family in `out`. */
  private def tokensOf(out: TransactionOutput): Seq[UtxoSource] =
    out.value.assets.assets.toSeq.flatMap { (policy, names) =>
      if family(policy) then names.keys.map(name => UtxoSource.FromAsset(policy, name))
      else Seq.empty
    }

  /** `test` of the UTxOs that `source` lists now; `None` when the provider cannot answer. */
  private def listed(source: UtxoSource)(
      test: Map[TransactionInput, TransactionOutput] => Boolean
  ): Future[Option[Boolean]] =
    query(source).map(_.map(test))

  /** The UTxOs that `source` lists now, none for a source the provider does not know; `None`
    * when the provider answers with another error or fails.
    */
  private def query(source: UtxoSource): Future[Option[Map[TransactionInput, TransactionOutput]]] =
    Future
      .delegate(provider.findUtxos(UtxoQuery(source)))
      .map {
        case Right(utxos)                     => Some(utxos)
        case Left(UtxoQueryError.NotFound(_)) => Some(Map.empty)
        case Left(_)                          => None
      }
      .recover { case NonFatal(_) => None }

  /** Every check true, `None` when one could not be answered. */
  private def all(checks: Seq[Future[Option[Boolean]]]): Future[Option[Boolean]] =
    Future
      .sequence(checks)
      .map(seen => if seen.contains(None) then None else Some(seen.forall(_.contains(true))))

  /** Runs `check` until it is true, unanswered, or out of reads, pausing between the reads. */
  private def waited(check: => Future[Option[Boolean]]): Future[Unit] =
    def read(n: Int, pause: Long): Future[Unit] = check.flatMap {
      case Some(false) if n < bound.attempts =>
        Pause
          .of(pause)
          .flatMap(_ => read(n + 1, math.min(pause * 2, bound.maxDelayMs)))
      case _ => Future.unit
    }
    read(1, bound.firstDelayMs)
