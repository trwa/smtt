package smtt.offchain

import scalus.cardano.address.{Address, ShelleyAddress, ShelleyPaymentPart}
import scalus.cardano.ledger.*
import scalus.cardano.ledger.utils.MinCoinSizedTransactionOutput
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import smtt.onchain.{IntervalDatum, Names, Pool}

/** What the builders of [[SmttOffchain]] read off outputs and addresses. */
private[offchain] object Outputs:
  /** The min-ADA of `out` under the protocol parameters of `env`. */
  def minAdaOf(out: TransactionOutput, env: CardanoInfo): Coin =
    MinCoinSizedTransactionOutput.computeMinAda(Sized(out), env.protocolParams)

  /** `interval` written back with `datum`, its lovelace raised to the min-ADA of the result when
    * below it, and lowered to it when `lower` and above it.
    */
  def rewritten(interval: Utxo, datum: Data, env: CardanoInfo, lower: Boolean): TransactionOutput =
    val old = interval.output
    val minAda = minAdaOf(TransactionOutput(old.address, old.value, datum), env)
    val coin = old.value.coin
    val lovelace = if minAda > coin || lower then minAda else coin
    TransactionOutput(old.address, Value(lovelace, old.value.assets), datum)

  /** `interval` written back by a Recycle burn of `k`: its pool without `k`, its lovelace the new
    * min-ADA.
    */
  def recycled(interval: Utxo, k: ByteString, env: CardanoInfo): TransactionOutput =
    val old = datumOf(interval)
    val datum = IntervalDatum(Pool.remove(k, old.names), old.app, old.minter).toData
    rewritten(interval, datum, env, lower = true)

  /** The halves `[lo, m]` and `[m + 1, hi]` of the full `interval`, at its address, with its
    * `app` and `minter` and its pool partitioned at `m`. The right half gets its min-ADA and
    * the left half the rest of the input's lovelace, or its own min-ADA when that is more.
    */
  def halves(
      interval: Utxo,
      index: PolicyId,
      lo: BigInt,
      m: BigInt,
      hi: BigInt,
      env: CardanoInfo
  ): (TransactionOutput, TransactionOutput) =
    val old = datumOf(interval)
    val (leftPool, rightPool) = Pool.partition(Names.encode(m), old.names)
    def half(a: BigInt, b: BigInt, pool: OnchainList[ByteString], coin: Coin) =
      val names =
        Map(AssetName(Names.boundaryName(a)) -> 1L, AssetName(Names.boundaryName(b)) -> 1L)
      TransactionOutput(
        interval.output.address,
        Value.assets(Map(index -> names), coin),
        IntervalDatum(pool, old.app, old.minter).toData
      )
    val rightCoin = minAdaOf(half(m + 1, hi, rightPool, Coin.zero), env)
    val rest = interval.output.value.coin.value - rightCoin.value
    val leftMin = minAdaOf(half(lo, m, leftPool, Coin.zero), env)
    (
      half(lo, m, leftPool, Coin(math.max(leftMin.value, rest))),
      half(m + 1, hi, rightPool, rightCoin)
    )

  /** The payment key hash of `sponsor`, when it is a key address. */
  def sponsorKey(sponsor: Address): Option[AddrKeyHash] = sponsor match
    case ShelleyAddress(_, ShelleyPaymentPart.Key(h), _) => Some(h)
    case _                                               => None

  /** Whether `utxos` hold a UTxO at `sponsor` besides `seed`: the builder takes collateral only
    * among the sponsor's UTxOs that are not inputs already, and without one it builds a script
    * transaction with no collateral, which the ledger refuses.
    */
  def collateralBesides(seed: TransactionInput, utxos: Utxos, sponsor: Address): Boolean =
    utxos.exists((input, out) => input != seed && out.address == sponsor)

  /** The index of the output of `tx` at `address` that holds the token `name` of `policyId`, or
    * any token of it when `name` is empty.
    */
  def holderIndex(
      tx: Transaction,
      policyId: PolicyId,
      address: Address,
      name: Option[AssetName]
  ): Int =
    val index = tx.body.value.outputs.indexWhere { out =>
      out.value.address == address &&
      out.value.value.assets.assets.get(policyId).exists(held => name.forall(held.contains))
    }
    require(index >= 0, s"no output at $address holds ${name.getOrElse("a token of the policy")}")
    index

  /** The interval datum of `interval`. */
  def datumOf(interval: Utxo): IntervalDatum = interval.output.inlineDatum
    .getOrElse(throw IllegalArgumentException(s"${interval.input} has no inline datum"))
    .to[IntervalDatum]
