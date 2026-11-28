package smtt.example.accounts.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

/** The parameters of the accounts contract.
  *
  * @param minter
  *   the tag family, of burn mode `Tombstone`, whose chunk tags mark the accounts: one per owner,
  *   at the address of the hash of the owner's key
  */
case class AccountsParams(minter: PolicyId) derives FromData, ToData, Eq

/** The redeemer of the accounts contract, the same for its withdrawal and its spends. Each names
  * the owner whose account the transaction opens, updates or closes.
  *
  *   - `Open(owner)`: the transaction adds the account of `owner`, with balance zero.
  *   - `Update(owner)`: the transaction spends the account of `owner` and writes it back with a
  *     new balance, a deposit or a withdrawal; it takes no withdrawal of the contract.
  *   - `Close(owner)`: the transaction burns the account of `owner`.
  */
enum AccountsRedeemer derives FromData, ToData, Eq:
  case Open(owner: PubKeyHash)
  case Update(owner: PubKeyHash)
  case Close(owner: PubKeyHash)
