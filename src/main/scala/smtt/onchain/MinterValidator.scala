package smtt.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

import Intervals.{interval, requireBoundaryHolders}

/** Minter: the policy of a family's tags, parameterized by [[MinterParams]] (Index's policy
  * id among them). It mints and burns only tags; it reads an interval only through Index's two
  * boundary tokens.
  *
  * The mint purpose holds Minter's rules; the redeemer selects the transition and each branch
  * checks the transaction. Minter leaves the interval's identity to Index: an interval lives only
  * at Index's address (Index's boundary tokens are minted there and Index's spend keeps them
  * there), so every transaction that touches one also runs Index's spend, which, beside a mint that
  * is not under Index, writes the one interval back at the same full address with the same
  * boundaries, `app` and `minter` and a canonical datum
  * (`Index: interval changed beyond its pool`). Minter checks what Index cannot know: the name, the
  * pool updated by exactly that name, the lovelace of an add, the exact mint, the tag born at App
  * and App's authorization. Every other purpose fails: Minter has no address of its own, and the
  * intervals it rewrites are spent under Index, which accepts them beside a mint under Minter.
  *
  * The helpers are public, not private: an inline handler cannot reach a private member once
  * compiled.
  */
@Compile
object MinterValidator extends DataParameterizedValidator:

  /** Selects the transition of the redeemer. */
  override inline def mint(param: Data, redeemer: Data, policyId: PolicyId, tx: TxInfo): Unit =
    redeemer.to[MinterAction] match
      case MinterAction.Add(k, intervalIn, intervalOut, chunkOut) =>
        add(param.to[MinterParams], k, intervalIn, intervalOut, chunkOut, policyId, tx)
      case MinterAction.Burn(k, chunkIn, intervalIn, intervalOut) =>
        burn(param.to[MinterParams], k, chunkIn, intervalIn, intervalOut, policyId, tx)

  /** Minter is a policy, nothing else: a spend, a certificate, a withdrawal, a vote or a proposal
    * under its hash fails, so the script never runs outside a mint.
    */
  override inline def spend(
      param: Data,
      datum: Option[Data],
      redeemer: Data,
      tx: TxInfo,
      ownRef: TxOutRef
  ): Unit = fail("Minter: purpose not supported")

  /** See [[spend]]. */
  override inline def reward(
      param: Data,
      redeemer: Data,
      stakingKey: Credential,
      tx: TxInfo
  ): Unit = fail("Minter: purpose not supported")

  /** See [[spend]]. */
  override inline def certify(param: Data, redeemer: Data, cert: TxCert, tx: TxInfo): Unit =
    fail("Minter: purpose not supported")

  /** See [[spend]]. */
  override inline def vote(param: Data, redeemer: Data, voter: Voter, tx: TxInfo): Unit =
    fail("Minter: purpose not supported")

  /** See [[spend]]. */
  override inline def propose(param: Data, proposalProcedure: ProposalProcedure, tx: TxInfo): Unit =
    fail("Minter: purpose not supported")

  /** `Add(k)`: mints the tag of `k` to App and records `k` in the pool of the one interval whose
    * range holds it, an interval of this family (its datum names this policy). The interval keeps
    * at least its lovelace and its pool becomes the old one with `k` inserted; Index keeps the rest
    * of it (see the object's comment). App authorizes the add through a withdrawal from its stake
    * credential in the same transaction.
    */
  def add(
      p: MinterParams,
      k: ByteString,
      intervalIn: BigInt,
      intervalOut: BigInt,
      chunkOut: BigInt,
      policyId: PolicyId,
      tx: TxInfo
  ): Unit =
    val name = Names.chunkName(k)
    val input = tx.inputs.at(intervalIn).resolved
    val old = interval(input, p.index)
    require(old.datum.minter === policyId, "Add: interval of another family")
    val address = Names.decode(k)
    require(old.lo <= address && address <= old.hi, "Add: address outside interval")
    require(!old.datum.names.contains(k), "Add: address already minted")
    require(old.datum.names.length < p.rules.threshold, "Add: pool full")
    require(tx.mint.hasOnly(policyId, name, 1), "Add: wrong tokens minted")
    val out = tx.outputs.at(intervalOut)
    val next = interval(out, p.index)
    require(next.datum.names === Pool.insert(k, old.datum.names), "Add: pool not updated")
    require(out.value.hasSameTokensAndAtLeastAda(input.value), "Add: lovelace decreased")
    requireBornInContract(tx, chunkOut, old.datum.app, policyId, name)
    requireBoundaryHolders(tx, p.index, BigInt(1), BigInt(1))

  /** `Burn(k)`: unless the family is [[Burn.Disabled]], burns exactly the tag of `k`, which input
    * `chunkIn` holds at a script payment credential `Script(h')`; the contract `h'` authorizes
    * the burn through a withdrawal from its stake credential. In a [[Burn.Tombstone]] family no
    * interval is read or written, so `k` stays in its pool and can never be added again; in a
    * [[Burn.Recycle]] family [[recycle]] takes `k` out of its interval's pool.
    */
  def burn(
      p: MinterParams,
      k: ByteString,
      chunkIn: BigInt,
      intervalIn: BigInt,
      intervalOut: BigInt,
      policyId: PolicyId,
      tx: TxInfo
  ): Unit =
    p.rules.burn match
      case Burn.Disabled => fail("Burn: disabled for this family")
      case _             => ()
    val name = Names.chunkName(k)
    require(tx.mint.hasOnly(policyId, name, -1), "Burn: wrong tokens burned")
    val holder = tx.inputs.at(chunkIn).resolved
    require(holder.value.hasNft(policyId, name), "Burn: tag not held by a contract")
    val h = holder.address.credential.scriptHashOrFail("Burn: tag not held by a contract")
    require(
      tx.withdrawals.contains(Credential.ScriptCredential(h)),
      "Burn: contract did not authorize"
    )
    p.rules.burn match
      case Burn.Recycle => recycle(p.index, k, intervalIn, intervalOut, policyId, tx)
      case _            => requireBoundaryHolders(tx, p.index, BigInt(0), BigInt(0))

  /** The interval part of a [[Burn.Recycle]] burn: input `intervalIn` is the interval of this
    * family whose range holds `k`, with `k` in its pool, and output `intervalOut` writes it back
    * with the pool without `k`; Index keeps the rest of it (see the object's comment). Its lovelace
    * may decrease, since the pool needs less min-ADA.
    */
  def recycle(
      index: PolicyId,
      k: ByteString,
      intervalIn: BigInt,
      intervalOut: BigInt,
      policyId: PolicyId,
      tx: TxInfo
  ): Unit =
    val input = tx.inputs.at(intervalIn).resolved
    val old = interval(input, index)
    require(old.datum.minter === policyId, "Burn: interval of another family")
    val address = Names.decode(k)
    require(old.lo <= address && address <= old.hi, "Burn: address outside interval")
    require(old.datum.names.contains(k), "Burn: address not in pool")
    val out = tx.outputs.at(intervalOut)
    val next = interval(out, index)
    require(next.datum.names === Pool.remove(k, old.datum.names), "Burn: pool not updated")
    requireBoundaryHolders(tx, index, BigInt(1), BigInt(1))

  /** The tag `name` is in output `chunkOut`, at the payment credential `Script(h)`, and App runs:
    * the transaction withdraws from the stake credential `Script(h)`.
    */
  def requireBornInContract(
      tx: TxInfo,
      chunkOut: BigInt,
      h: ValidatorHash,
      policyId: PolicyId,
      name: TokenName
  ): Unit =
    val chunk = tx.outputs.at(chunkOut)
    require(
      chunk.address.credential === Credential.ScriptCredential(h) &&
        chunk.value.hasNft(policyId, name),
      "Add: tag not sent to app"
    )
    require(
      tx.withdrawals.contains(Credential.ScriptCredential(h)),
      "Add: app did not authorize"
    )
