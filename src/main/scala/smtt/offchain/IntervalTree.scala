package smtt.offchain

import scala.concurrent.{ExecutionContext, Future}

import scalus.cardano.ledger.{PolicyId, Utxo}
import scalus.uplc.builtin.{Builtins, ByteString}
import smtt.onchain.Names

/** The off-chain view of the interval tree: key hashing and the search for the interval that holds
  * an address, with no indexer.
  */
object IntervalTree:
  /** The UTxOs fetched do not form a tree of midpoint splits of the root. */
  final class BrokenTree(message: String) extends Exception(message)

  /** The name of `key`: blake2b-256 of `key`, all 32 bytes, so the tree stays balanced whatever
    * keys the users choose.
    */
  def addressOf(key: ByteString): ByteString = Builtins.blake2b_256(key)

  /** The address `k` encodes, as a number. */
  def numberOf(k: ByteString): BigInt = BigInt(1, k.bytes)

  /** The boundaries `(lo, hi)` of `interval` under Index's policy id `index`, when it holds exactly
    * two boundary tokens of it, each once.
    */
  def boundsOf(index: PolicyId, interval: Utxo): Option[(BigInt, BigInt)] =
    val tokens = interval.output.value.assets.assets.get(index).toSeq.flatMap(_.toSeq)
    val names = tokens.collect { case (name, 1L) if Names.isName(name.bytes) => name.bytes }
    if tokens.size == 2 && names.size == 2 then
      val Seq(lo, hi) = names.map(numberOf).sorted
      Some((lo, hi))
    else None

  /** The interval of the family whose bounds script has the policy id `index` that holds the
    * name `k`.
    *
    * Every interval comes from midpoint splits of the root, so the candidates are computable: start
    * at the root `[0, MaxAddress]`, fetch the live interval whose lower boundary is the
    * candidate's, and stop when its upper boundary is not below `k`. Otherwise descend into the
    * halves of the candidate while `k` is in the left one, whose lower boundary is the same, and
    * fetch again at the first right half that holds `k`. One fetch per level of the tree that `k`
    * crosses on the way down.
    *
    * @param fetchByLower
    *   the UTxO that holds the boundary token of the given lower boundary, if any
    * @return
    *   the interval; a future failed with [[BrokenTree]] when the UTxOs fetched do not form a tree
    *   of midpoint splits, with `IllegalArgumentException` when `k` is outside the address space,
    *   or with the failure of `fetchByLower`
    */
  def findInterval(
      index: PolicyId,
      k: BigInt,
      fetchByLower: BigInt => Future[Option[Utxo]]
  )(using ExecutionContext): Future[Utxo] =
    def visit(lo: BigInt, hi: BigInt): Future[Utxo] =
      fetchByLower(lo).flatMap {
        case None       => Future.failed(BrokenTree(s"no interval has the lower boundary $lo"))
        case Some(utxo) =>
          boundsOf(index, utxo) match
            case Some((`lo`, x)) if x <= hi =>
              if k <= x then Future.successful(utxo)
              else
                val (nextLo, nextHi) = rightHalfOf(lo, hi, k)
                visit(nextLo, nextHi)
            case other =>
              Future.failed(
                BrokenTree(s"${utxo.input} has the boundaries $other, not [$lo, <= $hi]")
              )
      }
    if k < 0 || k > Names.MaxAddress then
      Future.failed(IllegalArgumentException(s"Name: out of range: $k"))
    else visit(BigInt(0), Names.MaxAddress)

  /** The first right half on the way from `[lo, hi]` down to `k`; `k` is above the live interval
    * that starts at `lo`, so such a half exists.
    */
  private def rightHalfOf(lo: BigInt, hi: BigInt, k: BigInt): (BigInt, BigInt) =
    val m = (lo + hi) / 2
    if k <= m then rightHalfOf(lo, m, k) else (m + 1, hi)
