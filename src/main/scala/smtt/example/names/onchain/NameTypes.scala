package smtt.example.names.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

/** The parameters of the registry.
  *
  * @param minter
  *   the tag family, of burn mode `Recycle`, whose chunk tags are the registered names
  */
case class NamesParams(minter: PolicyId) derives FromData, ToData, Eq

/** The inline datum of a name's chunk: who holds the name and until when.
  *
  * @param owner
  *   the key that may renew or transfer the name
  * @param expiry
  *   the first instant, in POSIX milliseconds, at which the name is expired: from then on anyone
  *   may release it
  */
case class NameRecord(owner: PubKeyHash, expiry: PosixTime) derives FromData, ToData, Eq

/** The redeemer of the registry, the same for its withdrawal and its spends.
  *
  *   - `Register(k)`: the transaction adds the name `k` (its bytes padded to the width).
  *   - `Release(k)`: the transaction burns the expired name `k`, which returns to its pool.
  *   - `Renew(expiry)`: the owner moves the expiry of the spent chunk later, to `expiry`.
  *   - `Transfer(owner)`: the owner hands the spent chunk to the key `owner`.
  */
enum NamesRedeemer derives FromData, ToData, Eq:
  case Register(k: ByteString)
  case Release(k: ByteString)
  case Renew(expiry: PosixTime)
  case Transfer(owner: PubKeyHash)
