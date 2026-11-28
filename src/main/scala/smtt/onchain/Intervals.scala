package smtt.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*
import scalus.uplc.builtin.Builtins.*

/** How both scripts of a family read intervals: by the two boundary tokens of Index, whose policy
  * id each caller passes as `index`. A UTxO is an interval only because it holds them; its address
  * and datum shape alone prove nothing.
  */
@Compile
object Intervals:
  /** Reads `out` as a well-formed interval of Index, or fails: no reference script, exactly two
    * boundary tokens of `index` and nothing but lovelace beside them, an inline `IntervalDatum`.
    * The address is the caller's to check.
    */
  def interval(out: TxOut, index: PolicyId): IntervalUtxo =
    require(out.referenceScript.isEmpty, "Interval: reference script not allowed")
    val limits = boundaries(out.value, index)
    IntervalUtxo(
      limits._1,
      limits._2,
      out.datum.inlineOrFail[IntervalDatum]("Interval: datum not inline")
    )

  /** The two boundaries `(lo, hi)`, `lo < hi`, of a value that holds lovelace and exactly two
    * boundary tokens of `index`, quantity 1 each; fails on any other value.
    */
  def boundaries(value: Value, index: PolicyId): (BigInt, BigInt) =
    val policy = value.withoutLovelace.toSortedMap
      .singleOrFail("Interval: must hold exactly two boundary tokens")
    require(policy._1 === index, "Interval: must hold exactly two boundary tokens")
    // The ledger orders asset names byte by byte and holds each once; boundary names are all 32
    // bytes, so the first is the lower number and lo < hi holds.
    policy._2.toList match
      case List.Cons(lo, rest) =>
        rest match
          case List.Cons(hi, more) =>
            require(
              more.isEmpty && isBoundaryNft(lo) && isBoundaryNft(hi),
              "Interval: must hold exactly two boundary tokens"
            )
            (byteStringToInteger(true, lo._1), byteStringToInteger(true, hi._1))
          case List.Nil => fail("Interval: must hold exactly two boundary tokens")
      case List.Nil => fail("Interval: must hold exactly two boundary tokens")

  /** Whether a token entry is one boundary token. */
  def isBoundaryNft(token: (TokenName, BigInt)): Boolean =
    token._2 === BigInt(1) && Names.isName(token._1)

  /** Whether `value` holds any token of `index`: every token of Index is a boundary. */
  def holdsBoundary(value: Value, index: PolicyId): Boolean = value.tokens(index).nonEmpty

  /** The global accounting of boundaries: exactly `inputs` inputs and `outputs` outputs hold a
    * boundary token of `index`, the intervals the branch reads and writes, and no other.
    */
  def requireBoundaryHolders(
      tx: TxInfo,
      index: PolicyId,
      inputs: BigInt,
      outputs: BigInt
  ): Unit =
    require(
      tx.inputs.count(input => holdsBoundary(input.resolved.value, index)) === inputs &&
        tx.outputs.count(output => holdsBoundary(output.value, index)) === outputs,
      "Interval: other boundary tokens in transaction"
    )
