package smtt.offchain

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal
import scala.util.{Failure, Success, Try}

import scalus.cardano.address.Address
import scalus.cardano.ledger.{Transaction, TransactionHash, Utxos}
import scalus.cardano.node.{BlockchainProvider, NodeSubmitError}

/** How [[SmttClient]] sends a transaction: built over the sponsor's UTxOs of the moment,
  * submitted, awaited, and built again while it loses the race for an input.
  *
  * A provider's view of the UTxOs may lag the ledger, so the client never builds on a view older
  * than its own last confirmed transaction: once confirmed, a transaction is awaited again until
  * the view shows it ([[ProviderView.applied]]). A refusal for a spent input is taken for a
  * stale view, of this client's transactions or of anyone's: before the next attempt reads the
  * chain, the client waits until the view drops that input ([[ProviderView.spent]]). Both waits
  * are bounded by [[SmttClient.Confirmation.catchUp]].
  *
  * @param offchain
  *   the family: its seed is the one sponsor UTxO with a reference script that may be spent, and
  *   its tokens are what the waits read
  */
final private[offchain] class Submission(
    provider: BlockchainProvider,
    sponsor: Address,
    offchain: SmttOffchain,
    confirmation: SmttClient.Confirmation,
    maxAttempts: Int
):
  private given ExecutionContext = provider.executionContext

  import Submission.{Attempt, Outcome}

  private val view =
    ProviderView(provider, Set(offchain.indexId, offchain.policyId), confirmation.catchUp)

  /** Runs `attempt` again while it loses the race for an input, at most `maxAttempts` times,
    * waiting before each next attempt for the provider's view to drop the spent input.
    */
  def retried(attempt: => Attempt): Future[Either[SmttError, TransactionHash]] =
    def run(n: Int): Future[Either[SmttError, TransactionHash]] = attempt.flatMap {
      case Outcome.Done(result)                      => Future.successful(result)
      case Outcome.Lost(caughtUp) if n < maxAttempts => caughtUp().flatMap(_ => run(n + 1))
      case Outcome.Lost(_) => Future.successful(Left(SmttError.Conflict(n)))
    }
    run(1)

  /** Builds the transaction over the sponsor's [[coins]] now, submits it and waits for it, then
    * for the provider's view to show it.
    */
  def sent(build: Utxos => Transaction): Attempt =
    provider.findUtxos(sponsor).flatMap {
      case Left(e)      => Future.failed(SmttClient.Stop(SmttError.Query(e)))
      case Right(utxos) =>
        Try(build(coins(utxos))) match
          case Failure(NonFatal(e)) => Future.successful(Outcome.Done(Left(SmttError.Build(e))))
          case Failure(fatal)       => Future.failed(fatal)
          case Success(tx)          =>
            provider.submitAndPoll(tx, confirmation.attempts, confirmation.delayMs).flatMap {
              case Right(hash) => view.applied(tx).map(_ => Outcome.Done(Right(hash)))
              case Left(e: NodeSubmitError.UtxoNotAvailable) =>
                Future.successful(Outcome.Lost(() => view.spent(e.unavailableInputs, tx)))
              case Left(e) => Future.successful(Outcome.Done(Left(SmttError.Submit(e.message))))
            }
    }

  /** The sponsor's UTxOs a transaction may spend: none that carries a reference script, since
    * spending it would destroy the script for everyone who reads it, but the seed, which the
    * `Init` must spend.
    */
  private def coins(utxos: Utxos): Utxos =
    utxos.filter((input, out) => out.scriptRef.isEmpty || input == offchain.seedInput)

/** The outcome of one attempt. */
private[offchain] object Submission:
  /** One attempt of an operation. */
  type Attempt = Future[Outcome]

  /** How one attempt ended. */
  enum Outcome:
    /** The operation ended, with its result. */
    case Done(result: Either[SmttError, TransactionHash])

    /** The attempt lost the race for an input; `caughtUp` waits for the provider's view to drop
      * it, before the next attempt.
      */
    case Lost(caughtUp: () => Future[Unit])
