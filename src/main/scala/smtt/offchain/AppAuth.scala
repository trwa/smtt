package smtt.offchain

import scalus.cardano.ledger.AddrKeyHash
import scalus.cardano.txbuilder.TxBuilder
import scalus.uplc.builtin.Data

/** What App needs to authorize an add, a burn or an update.
  *
  * @param redeemer
  *   the redeemer of App's withdrawal, and of its spend in a burn or an update
  * @param signers
  *   the keys App wants among the signatories besides the sponsor's; the client's signer must hold
  *   them
  * @param extra
  *   more steps of the transaction that App wants besides the add, the burn or the update itself,
  *   for example a payment its rules require. It is a function, so two `AppAuth` values are equal
  *   only when this field is the same function object.
  */
case class AppAuth(
    redeemer: Data,
    signers: Set[AddrKeyHash] = Set.empty,
    extra: TxBuilder => TxBuilder = identity
)
