package smtt.example.voucher.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

/** A voucher the authority signs off-chain: pay `amount` lovelace to `beneficiary`, valid until
  * `validUntil`. The treasury pays it at most once, since redeeming it mints the chunk tag of its
  * address, which can never be minted again.
  *
  * @param id
  *   the authority's number of the voucher, so two vouchers with the same terms differ
  * @param beneficiary
  *   the key whose enterprise address is paid
  * @param amount
  *   the lovelace the treasury pays
  * @param validUntil
  *   the latest upper validity bound of a redemption, in POSIX milliseconds
  */
case class Voucher(id: ByteString, beneficiary: PubKeyHash, amount: BigInt, validUntil: PosixTime)
    derives FromData,
      ToData,
      Eq

/** The parameters of the treasury.
  *
  * @param minter
  *   the tag family, of burn mode `Tombstone`, whose chunk tags are the receipts of the redeemed
  *   vouchers
  * @param authority
  *   the Ed25519 verification key that signs the vouchers, 32 bytes
  */
case class VoucherParams(minter: PolicyId, authority: ByteString) derives FromData, ToData, Eq

/** The redeemer of the treasury, the same for its withdrawal and its spends.
  *
  *   - `Redeem(voucher, signature)`: the transaction adds the address of `voucher` and pays it.
  *   - `Reclaim(k)`: the transaction burns the receipt of address `k`.
  */
enum VoucherRedeemer derives FromData, ToData, Eq:
  case Redeem(voucher: Voucher, signature: ByteString)
  case Reclaim(k: ByteString)

/** The inline datum of a receipt, the chunk at the treasury that a redemption creates.
  *
  * @param id
  *   the id of the redeemed voucher
  * @param beneficiary
  *   the key whose enterprise address the reclaim pays the receipt's lovelace to
  */
case class Receipt(id: ByteString, beneficiary: PubKeyHash) derives FromData, ToData, Eq
