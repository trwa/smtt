package smtt.offchain.blockfrost

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal
import scala.util.{Failure, Success}

import scalus.cardano.node.{BlockchainProvider, BlockfrostProvider}
import smtt.offchain.{SmttError, StakeAccounts}

/** The stake accounts of Blockfrost, read from its `/accounts` endpoint. */
object BlockfrostAccounts:
  /** The accounts Blockfrost reports: an account it never saw (HTTP 404) or one deregistered
    * (`active` false) is not registered, and its balance is `withdrawable_amount`.
    */
  def apply(blockfrost: BlockfrostProvider): StakeAccounts = account =>
    given ExecutionContext = blockfrost.executionContext
    account.toBech32 match
      case Failure(e)       => Future.successful(Left(SmttError.Provider(e)))
      case Success(address) =>
        blockfrost
          .fetchAccount(address)
          .map(info => Right(Option.when(info.active)(info.withdrawableAmount)))
          .recover {
            case e if neverSeen(e) => Right(None)
            case NonFatal(e)       => Left(SmttError.Provider(e))
          }

  /** Whether a failed account query of Blockfrost is its HTTP 404, an account it never saw.
    *
    * Scalus 1.5's `BlockfrostProvider` exposes no status: its private `fetchJson` fails the future
    * with `RuntimeException("HTTP <code> for <url>: <body>")` for any status but success, so this
    * reads Scalus's internal message text, the one place that does. `StakeAccountsTest` pins that
    * text; a Scalus upgrade that changes it turns a fresh App's create into a loud Provider error.
    */
  private[smtt] def neverSeen(e: Throwable): Boolean =
    Option(e.getMessage).exists(_.startsWith("HTTP 404 "))

/** The adapter that lets [[smtt.offchain.StakeAccounts.apply]] read Blockfrost. */
final class BlockfrostSource extends StakeAccounts.Source:
  /** [[BlockfrostAccounts]] of `provider` when it is Blockfrost. */
  def accountsOf(provider: BlockchainProvider): Option[StakeAccounts] = provider match
    case blockfrost: BlockfrostProvider => Some(BlockfrostAccounts(blockfrost))
    case _                              => None
