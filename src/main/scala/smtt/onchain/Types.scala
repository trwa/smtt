package smtt.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

/** The rules every transition of a family obeys, fixed at `Init`: both scripts take them as part
  * of their parameters, so they are part of both policy ids.
  *
  * @param threshold
  *   the largest pool of an interval, at least 4 so a full interval can always be split
  * @param burn
  *   what a burn of a tag of the family does, see [[Burn]]
  */
case class FamilyRules(threshold: BigInt, burn: Burn) derives FromData, ToData, Eq

/** The parameters of Index of a family: together they fix Index's policy id, and
  * through it Minter and the family.
  *
  * @param seed
  *   the UTxO the `Init` transaction spends, so the family is created once
  * @param rules
  *   the rules of the family
  */
case class IndexParams(seed: TxOutRef, rules: FamilyRules) derives FromData, ToData, Eq

/** The off-chain constructor of [[IndexParams]]. */
object IndexParams:
  /** The parameters of the family seeded by the ledger input `seed`, the UTxO of the sponsor the
    * `Init` spends: the inverse of `SmttOffchain.seedInput`.
    */
  def of(
      // Named in full: this file keeps to the two imports of on-chain code.
      seed: scalus.cardano.ledger.TransactionInput,
      rules: FamilyRules
  ): IndexParams =
    IndexParams(TxOutRef(TxId(seed.transactionId), BigInt(seed.index)), rules)

/** The parameters of Minter of a family: Index's policy id and the same rules as Index's, of
  * which Minter enforces the threshold of an add and the burn mode. `SmttOffchain` derives them
  * from the [[IndexParams]], so a family has one Minter.
  *
  * @param index
  *   the policy id of Index: Minter reads an interval only through Index's two boundary tokens
  * @param rules
  *   the rules of the family, as in Index
  */
case class MinterParams(index: PolicyId, rules: FamilyRules) derives FromData, ToData, Eq

/** What a burn does in a tag family. The mode is a parameter of both policies, so it is part of
  * the family's identity: anyone checks it by recomputing the policy ids from the parameters.
  */
enum Burn derives FromData, ToData, Eq:
  /** Tags are never burned: a tag, once minted, exists forever. */
  case Disabled

  /** The burn destroys the tag and returns its min-ADA; its name stays in its interval's pool, so
    * it can never be minted again.
    */
  case Tombstone

  /** The burn removes the name from its interval's pool, so a new tag with that name can be
    * minted later (by an add that App authorizes); the burned token itself is gone for good. The
    * burn spends the interval, so it contends with the adds into it.
    */
  case Recycle

/** The inline datum of an interval UTxO.
  *
  * @param names
  *   the names taken in the interval: strictly ascending, 32 bytes each (a [[Pool]])
  * @param app
  *   the hash of App, the application contract every tag of the family is born in; fixed at
  *   `Init`
  * @param minter
  *   the policy id of Minter, the family's tags; written at `Init` and copied by every transition.
  *   Index cannot check it, since Minter's id depends on Index's: a client verifies it before
  *   using the family
  */
case class IntervalDatum(names: List[ByteString], app: ValidatorHash, minter: PolicyId)
    derives FromData,
      ToData,
      Eq

/** The mint redeemer of Index: the transition and the indices of the inputs and outputs it reads,
  * so the script finds them without a search.
  *
  *   - `Init(intervalOut)`: creates the family, the root interval is output `intervalOut`.
  *   - `Split(intervalIn, leftOut, rightOut)`: splits a full interval at its midpoint.
  */
enum IndexAction derives FromData, ToData, Eq:
  case Init(intervalOut: BigInt)
  case Split(intervalIn: BigInt, leftOut: BigInt, rightOut: BigInt)

/** The mint redeemer of Minter, with the indices it reads, as in [[IndexAction]].
  *
  *   - `Add(k, intervalIn, intervalOut, chunkOut)`: mints the tag of name `k`.
  *   - `Burn(k, chunkIn, intervalIn, intervalOut)`: burns the tag of name `k`, held by input
  *     `chunkIn`; in a [[Burn.Recycle]] family the interval of `k` is input `intervalIn` and is
  *     written back as output `intervalOut`, which the other modes ignore.
  */
enum MinterAction derives FromData, ToData, Eq:
  case Add(k: ByteString, intervalIn: BigInt, intervalOut: BigInt, chunkOut: BigInt)
  case Burn(k: ByteString, chunkIn: BigInt, intervalIn: BigInt, intervalOut: BigInt)

/** A well-formed interval UTxO as the scripts read it: its boundaries, as numbers, and its datum.
  *
  * @param lo
  *   the lower boundary, inclusive
  * @param hi
  *   the upper boundary, inclusive, greater than `lo`
  * @param datum
  *   the inline datum
  */
case class IntervalUtxo(lo: BigInt, hi: BigInt, datum: IntervalDatum)
