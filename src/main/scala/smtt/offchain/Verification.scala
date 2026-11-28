package smtt.offchain

import scala.util.Try

import scalus.cardano.address.{Address, ShelleyAddress, ShelleyPaymentPart}
import scalus.cardano.ledger.{Script, Utxo}
import smtt.onchain.IntervalDatum

/** The off-chain check that a family is the one its parameters describe: the trust boundary of
  * SMTT. Index cannot check on-chain that the `minter` its `Init` writes is Minter applied to
  * Index, since Minter's id depends on Index's; every transition after the `Init` copies the
  * datum's `minter` and `app` unchanged, so a family is correct exactly when its root interval says
  * so.
  */
object Verification:
  /** Whether `root`, the UTxO that holds the boundary `0` of `offchain`'s Index, makes the family
    * of `offchain` with the app `app` a correct one:
    *
    *   - the threshold is between 4 and [[SmttOffchain.maxThreshold]];
    *   - the root interval exists, sits at an address whose payment part is Index, and holds
    *     exactly two boundaries of Index, the lower one `0`;
    *   - its inline datum is an `IntervalDatum` whose `minter` is Minter applied to Index's id and
    *     the same rules (so the burn mode is the expected one), and whose `app`
    *     is the hash of `app`.
    *
    * @return
    *   `Right(())`, or `Left` with the first rule that fails, in the order above
    */
  def check(
      offchain: SmttOffchain,
      app: Script.PlutusV3,
      root: Option[Utxo]
  ): Either[String, Unit] =
    val t = offchain.params.rules.threshold
    for
      _ <- rule(
        t >= 4 && t <= SmttOffchain.maxThreshold,
        s"threshold $t outside [4, ${SmttOffchain.maxThreshold}]"
      )
      interval <- root.toRight("no interval holds the boundary 0: the family was never created")
      _ <- rule(atBounds(interval.output.address, offchain), s"${interval.input} is not at Index")
      _ <- rule(
        IntervalTree.boundsOf(offchain.indexId, interval).exists(_._1 == 0),
        s"${interval.input} does not hold two boundaries of Index from 0"
      )
      datum <- interval.output.inlineDatum
        .flatMap(d => Try(d.to[IntervalDatum]).toOption)
        .toRight(s"${interval.input} has no interval datum")
      _ <- rule(
        datum.minter == offchain.policyId,
        s"Minter ${datum.minter.toHex} is not Minter applied to Index (${offchain.policyId.toHex})"
      )
      _ <- rule(
        datum.app == app.scriptHash,
        s"the app ${datum.app.toHex} is not App (${app.scriptHash.toHex})"
      )
    yield ()

  /** `Right(())` when `holds`, `Left(reason)` otherwise. */
  private def rule(holds: Boolean, reason: => String): Either[String, Unit] =
    Either.cond(holds, (), reason)

  /** Whether the payment part of `address` is Index's script. */
  private def atBounds(address: Address, offchain: SmttOffchain): Boolean = address match
    case ShelleyAddress(_, ShelleyPaymentPart.Script(h), _) => h == offchain.indexId
    case _                                                  => false
