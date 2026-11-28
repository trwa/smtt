package smtt.example.registry.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

/** The parameters of the registry.
  *
  * @param minter
  *   the tag family, of burn mode `Tombstone`, whose chunk tags are the entries of the used nonces
  */
case class RegistryParams(minter: PolicyId) derives FromData, ToData, Eq

/** The redeemer of the registry, the same for its withdrawal and its spends.
  *
  *   - `Use(owner, nonce)`: the transaction adds the address of `(owner, nonce)`, so the nonce is
  *     used from now on.
  *   - `Release(owner, nonce)`: the transaction burns the entry of `(owner, nonce)` and frees its
  *     min-ADA; the address stays in its pool, so the nonce stays used.
  */
enum RegistryRedeemer derives FromData, ToData, Eq:
  case Use(owner: PubKeyHash, nonce: ByteString)
  case Release(owner: PubKeyHash, nonce: ByteString)

/** The inline datum of an entry, the chunk at the registry that a use creates.
  *
  * @param owner
  *   the key that used the nonce
  * @param nonce
  *   the nonce, any bytes the owner chooses
  */
case class Entry(owner: PubKeyHash, nonce: ByteString) derives FromData, ToData, Eq
