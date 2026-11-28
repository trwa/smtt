package smtt.offchain

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

import scalus.cardano.ledger.{AssetName, Coin, PolicyId, Script, Utxo}
import scalus.cardano.node.{BlockchainProvider, UtxoQuery, UtxoQueryError, UtxoSource}
import scalus.uplc.builtin.ByteString
import smtt.onchain.{IntervalDatum, Names}

/** What [[SmttClient]] reads from the chain about one family, each read failing with a
  * [[SmttClient.Stop]] when the provider cannot answer or the chain is no tree.
  */
final private[offchain] class ChainReads(provider: BlockchainProvider, offchain: SmttOffchain):
  private given ExecutionContext = provider.executionContext

  private val accounts = StakeAccounts(provider)

  /** The one UTxO that holds the token `name` of `policy`, if any. */
  def holderOf(policy: PolicyId, name: AssetName): Future[Option[Utxo]] =
    val query = UtxoQuery(UtxoSource.FromAsset(policy, name))
    provider.findUtxos(query).flatMap {
      case Right(utxos) if utxos.size <= 1 => Future.successful(utxos.headOption.map(Utxo(_)))
      case Right(utxos) => stop(SmttError.Inconsistent(s"${utxos.size} UTxOs hold $name"))
      case Left(UtxoQueryError.NotFound(_)) => Future.successful(None)
      case Left(e)                          => stop(SmttError.Query(e))
    }

  /** The UTxO that holds the tag of the raw name `k`, if any. */
  def chunkOf(k: ByteString): Future[Option[Utxo]] =
    holderOf(offchain.policyId, AssetName(Names.chunkName(k)))

  /** The reward balance of `script`'s stake account, `None` when it is not registered. */
  def rewardsOf(script: Script.PlutusV3): Future[Option[Coin]] =
    accounts.rewardsOf(offchain.appAccount(script)).flatMap {
      case Right(balance) => Future.successful(balance)
      case Left(e)        => stop(e)
    }

  /** The interval that holds `k` now. */
  def liveInterval(k: ByteString): Future[Utxo] =
    IntervalTree
      .findInterval(
        offchain.indexId,
        IntervalTree.numberOf(k),
        lo => holderOf(offchain.indexId, AssetName(Names.boundaryName(lo)))
      )
      .recoverWith { case e: IntervalTree.BrokenTree =>
        stop(SmttError.Inconsistent(e.getMessage))
      }

  /** The pool of `interval`. */
  def poolOf(interval: Utxo): Future[Seq[ByteString]] =
    interval.output.inlineDatum.flatMap(d => Try(d.to[IntervalDatum]).toOption) match
      case Some(datum) => Future.successful(datum.names.asScala)
      case None        => stop(SmttError.Inconsistent(s"${interval.input} has no interval datum"))

  /** A future failed with `error`, which the client turns back into a `Left`. */
  def stop[A](error: SmttError): Future[A] = Future.failed(SmttClient.Stop(error))
