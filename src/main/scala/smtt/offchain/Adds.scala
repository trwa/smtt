package smtt.offchain

import scala.concurrent.{ExecutionContext, Future}

import scalus.cardano.address.Address
import scalus.cardano.ledger.{Coin, Script}
import scalus.cardano.txbuilder.TransactionSigner
import scalus.uplc.builtin.{ByteString, Data}

/** One attempt of an add of [[SmttClient]], built from the chain as read now. */
final private[offchain] class Adds(
    offchain: SmttOffchain,
    app: Script.PlutusV3,
    sponsor: Address,
    signer: TransactionSigner,
    reads: ChainReads,
    submission: Submission
)(using ExecutionContext):
  import Submission.Attempt, Submission.Outcome.Done
  import reads.{liveInterval, poolOf, rewardsOf}
  import submission.sent

  /** Splits while the interval of `k` is full, then asks `authorize` for the add's authorization
    * and adds; an error of `authorize` ends the operation.
    */
  def once(
      k: ByteString,
      chunkDatum: Data,
      authorize: () => Future[Either[SmttError, AppAuth]]
  ): Attempt =
    for
      interval <- liveInterval(k)
      pool <- poolOf(interval)
      result <-
        if pool.contains(k) then Future.successful(Done(Left(SmttError.AddressTaken(k))))
        else if pool.size >= offchain.params.rules.threshold then
          sent(offchain.split(_, interval, sponsor, signer)).flatMap {
            case Done(Right(_)) => once(k, chunkDatum, authorize)
            case lostOrRefused  => Future.successful(lostOrRefused)
          }
        else
          authorize().flatMap {
            case Left(error) => Future.successful(Done(Left(error)))
            case Right(auth) =>
              rewardsOf(app).flatMap { balance =>
                sent(
                  offchain.add(
                    _,
                    interval,
                    k,
                    app,
                    chunkDatum,
                    auth.redeemer,
                    sponsor,
                    signer,
                    auth.signers,
                    auth.extra,
                    balance.getOrElse(Coin.zero)
                  )
                )
              }
          }
    yield result
