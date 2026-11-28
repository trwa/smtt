package smtt.offchain

import scalus.cardano.node.UtxoQueryError
import scalus.uplc.builtin.ByteString

/** Why an operation of [[SmttClient]] did not happen. */
enum SmttError:
  /** The address `k` is in its interval's pool: its tag is live, or it was burned in a family that
    * is not [[smtt.onchain.Burn.Recycle]], and then it can never be added again.
    */
  case AddressTaken(k: ByteString)

  /** No UTxO holds the chunk tag of the address `k`: it was never added, or it was burned. */
  case Absent(k: ByteString)

  /** Every one of `attempts` attempts lost the race for an input to another transaction. */
  case Conflict(attempts: Int)

  /** The ledger refused the transaction at submission, for another reason than a spent input, or
    * did not confirm it within the bound of [[SmttClient.Confirmation]].
    */
  case Submit(message: String)

  /** A caller of the client found a precondition of the transaction unmet before building it (an
    * amount that is not positive, funds that do not cover it, a number that does not fit a
    * `Long`): nothing was built or sent.
    */
  case Refused(reason: String)

  /** The transaction could not be built: a script failed while the builder costed it (App refusing,
    * for example), or a builder refused its arguments.
    */
  case Build(cause: Throwable)

  /** The raw name `k` is not 32 bytes long. */
  case InvalidAddress(k: ByteString)

  /** The provider answered a query with an error. */
  case Query(error: UtxoQueryError)

  /** A future of the provider failed instead of answering. */
  case Provider(cause: Throwable)

  /** The family does not verify (see [[Verification.check]]): its root interval names another
    * `minter` than Minter applied to Index, another `app` than App, or it is missing, or the
    * threshold is out of range. The client never uses such a family.
    */
  case Unverified(reason: String)

  /** The UTxOs read do not form the tree of a family: a name held twice, an interval missing or
    * without its datum. A ledger never reaches such a state; a provider that lags or lies shows it.
    */
  case Inconsistent(message: String)
