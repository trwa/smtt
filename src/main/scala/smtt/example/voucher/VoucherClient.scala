package smtt.example.voucher

import java.time.Instant

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

import scalus.cardano.address.{
  Address,
  Network,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart
}
import scalus.cardano.ledger.*
import scalus.cardano.node.BlockchainProvider
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{TransactionSigner, TxBuilder}
import scalus.crypto.ed25519.{JvmEd25519Signer, SigningKey}
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import smtt.example.voucher.onchain.{
  Receipt,
  Voucher,
  VoucherParams,
  VoucherRedeemer,
  VoucherTreasury
}
import smtt.offchain.{AppAuth, SmttClient, SmttError}
import smtt.onchain.{Burn, FamilyRules}

/** The off-chain side of the voucher treasury: redeem a voucher, reclaim its receipt.
  *
  * Redemptions contend for the treasury's UTxOs, and so do reclaims: anyone may reclaim a receipt,
  * and a reclaim may spend every free treasury UTxO and write them back as one output, since it
  * takes nothing. A redemption built from the UTxOs read before then loses them, reads the
  * treasury again in its next attempt and goes through, or ends in
  * [[smtt.offchain.SmttError.Conflict]] when it loses every attempt. That is contention, not a
  * lock: each such reclaim pays a beneficiary and burns a receipt, so it happens at most once per
  * receipt not yet reclaimed.
  *
  * @param client
  *   the client of the tag family whose App is the treasury: the treasury script is its
  *   [[smtt.offchain.SmttClient.app]], the chain its provider, the network and the family its
  *   off-chain API, and its sponsor pays the fees and the receipt's min-ADA. When the family reads
  *   the treasury from a reference UTxO ([[smtt.offchain.SmttOffchain.scriptRefs]]), so do the
  *   redemption's spends
  */
class VoucherClient(val client: SmttClient):
  private val provider: BlockchainProvider = client.provider

  private val env: CardanoInfo = client.offchain.env

  private val minter: PolicyId = client.offchain.policyId

  private val treasury: Script.PlutusV3 = client.app

  private given ExecutionContext = provider.executionContext

  /** The enterprise address of the treasury, where its funds and its receipts sit. */
  val treasuryAddress: Address = VoucherClient.treasuryAddress(env.network, treasury)

  /** Redeems `v` with the authority's `signature`: adds its address, which mints the receipt to
    * the treasury, spends treasury UTxOs (those with an inline datum, lovelace only and no
    * receipt), pays the amount to the beneficiary's enterprise address tagged with the address,
    * and writes the rest back to the treasury as one output, valid up to the voucher's deadline.
    *
    * The treasury UTxOs are chosen in each attempt, from the treasury as read then, so a
    * redemption that loses them to another one, or reads them from a view that lags, reads the
    * treasury again and retries (see [[smtt.offchain.SmttClient.addRaw]]).
    *
    * @return
    *   the hash of the redemption, [[smtt.offchain.SmttError.AddressTaken]] when the voucher was
    *   already redeemed, [[smtt.offchain.SmttError.Refused]] when the amount is not positive, when
    *   the treasury holds less than the amount or when the amount or the deadline does not fit a
    *   Long, or another [[smtt.offchain.SmttError]]: as with [[smtt.offchain.SmttClient]], the
    *   future always completes successfully
    */
  def redeem(v: Voucher, signature: ByteString): Future[Either[SmttError, TransactionHash]] =
    if !v.amount.isValidLong || !v.validUntil.isValidLong then
      Future.successful(
        Left(SmttError.Refused("the voucher's amount or deadline does not fit a Long"))
      )
    else if v.amount <= 0 then
      Future.successful(Left(SmttError.Refused("the voucher's amount is not positive")))
    else
      val receipt = Receipt(v.id, v.beneficiary).toData
      client
        .addRaw(addressOf(v), receipt, () => authorization(v, signature))
        .recover { case NonFatal(e) => Left(SmttError.Provider(e)) }

  /** The authorization of one attempt of the redemption of `v`: the treasury UTxOs that cover the
    * amount, read now, spent with the treasury's redeemer.
    */
  private def authorization(v: Voucher, signature: ByteString): Future[Either[SmttError, AppAuth]] =
    Future.delegate(provider.findUtxos(treasuryAddress)).map {
      case Left(e)      => Left(SmttError.Query(e))
      case Right(utxos) =>
        val free = utxos.toSeq.filter((_, out) => spendable(out)).map(Utxo(_))
        VoucherClient
          .covering(free, v.amount.toLong)
          .toRight(SmttError.Refused("the treasury holds less than the amount"))
          .map { inputs =>
            val redeemer = VoucherRedeemer.Redeem(v, signature).toData
            AppAuth(redeemer, extra = redemption(v, redeemer, inputs))
          }
    }

  /** Reclaims the receipt of the redeemed `v`: burns its chunk tag and pays its lovelace to the
    * beneficiary's enterprise address, tagged with the voucher's address. The address stays in
    * its pool, so the voucher is never redeemed again.
    *
    * @return
    *   the hash of the reclaim, or [[smtt.offchain.SmttError.Absent]] when no receipt of `v`
    *   exists, or another [[smtt.offchain.SmttError]]; the future always completes successfully
    */
  def reclaim(v: Voucher): Future[Either[SmttError, TransactionHash]] =
    val k = addressOf(v)
    client.lookupRaw(k).flatMap {
      case Left(e)            => Future.successful(Left(e))
      case Right(None)        => Future.successful(Left(SmttError.Absent(k)))
      case Right(Some(chunk)) =>
        val pay: TxBuilder => TxBuilder = _.payTo(
          VoucherClient.beneficiaryAddress(env.network, v.beneficiary),
          Value(chunk.output.value.coin),
          k.toData
        )
        client.burnRaw(k, AppAuth(VoucherRedeemer.Reclaim(k).toData, extra = pay))
    }

  /** The address of `v` in this family. */
  def addressOf(v: Voucher): ByteString = VoucherClient.addressOf(minter, v)

  /** Whether the treasury's rules let a redemption spend `out` and write it back. */
  private def spendable(out: TransactionOutput): Boolean =
    out.value.isOnlyAda && (out.datumOption match
      case Some(DatumOption.Inline(_)) => true
      case _                           => false)

  /** The steps a redemption of `v` adds to the add of its address. */
  private def redemption(v: Voucher, redeemer: Data, inputs: Seq[Utxo]): TxBuilder => TxBuilder =
    builder =>
      val taken = inputs.map(_.output.value.coin.value).sum
      val change = taken - v.amount.toLong
      val paid = inputs
        .foldLeft(builder)((b, u) =>
          if client.references(treasury) then b.spend(u, redeemer)
          else b.spend(u, redeemer, treasury)
        )
        .payTo(
          VoucherClient.beneficiaryAddress(env.network, v.beneficiary),
          Value.lovelace(v.amount.toLong),
          addressOf(v).toData
        )
        .validTo(Instant.ofEpochMilli(v.validUntil.toLong))
      if change == 0L then paid
      else paid.payTo(treasuryAddress, Value.lovelace(change), VoucherClient.FundsDatum)

/** The addresses and the signature of the vouchers, and the client of a new treasury. */
object VoucherClient:
  /** The voucher client of a new `Tombstone` family whose App is the treasury of `authority`: the
    * treasury is applied to the family's policy id by [[smtt.offchain.SmttClient.forNewFamily]],
    * which takes the other parameters.
    *
    * @param authority
    *   the Ed25519 verification key that signs the vouchers, 32 bytes
    */
  def forNewFamily(
      provider: BlockchainProvider,
      seed: TransactionInput,
      threshold: BigInt,
      authority: ByteString,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): VoucherClient =
    VoucherClient(
      SmttClient.forNewFamily(
        provider,
        seed,
        FamilyRules(threshold, Burn.Tombstone),
        policy => VoucherContract.applied(VoucherParams(policy, authority)).script,
        sponsor,
        signer,
        confirmation,
        scriptRefs
      )
    )

  /** The inline datum of the treasury's funds: the treasury keeps its funds only in an output
    * with this datum, and the builder spends a script UTxO only with a datum.
    */
  val FundsDatum: Data = VoucherTreasury.FundsDatum

  /** The address of `v` in the family of `minter`: the hash of
    * `serialiseData((minter, v))` (blake2b-256, 32 bytes), as the treasury computes it.
    */
  def addressOf(minter: PolicyId, v: Voucher): ByteString =
    VoucherTreasury.addressOf(minter, v)

  /** The authority's Ed25519 signature of `v` for the family of `minter`, over
    * `serialiseData((minter, v))`: done off-chain, by the authority alone.
    */
  def sign(minter: PolicyId, v: Voucher, signingKey: SigningKey): ByteString =
    JvmEd25519Signer.sign(signingKey, VoucherTreasury.signedBytes(minter, v))

  /** The enterprise address of `treasury` on `network`. */
  def treasuryAddress(network: Network, treasury: Script.PlutusV3): Address =
    ShelleyAddress(
      network,
      ShelleyPaymentPart.Script(treasury.scriptHash),
      ShelleyDelegationPart.Null
    )

  /** The enterprise address of `beneficiary` on `network`, the only one the treasury pays. */
  def beneficiaryAddress(network: Network, beneficiary: PubKeyHash): Address =
    ShelleyAddress(
      network,
      ShelleyPaymentPart.Key(AddrKeyHash.fromByteString(beneficiary.hash)),
      ShelleyDelegationPart.Null
    )

  /** The largest of `utxos` first, until they hold at least `amount` lovelace; `None` when all of
    * them hold less.
    */
  private def covering(utxos: Seq[Utxo], amount: Long): Option[Seq[Utxo]] =
    val sorted = utxos.sortBy(-_.output.value.coin.value)
    val sums = sorted.scanLeft(0L)(_ + _.output.value.coin.value)
    sums.indexWhere(_ >= amount) match
      case -1 => None
      case n  => Some(sorted.take(n))
