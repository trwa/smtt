package smtt.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

import Intervals.{holdsBoundary, interval, requireBoundaryHolders}

/** Index: one Plutus V3 script, the policy of the boundary tokens and the address of
  * the intervals at once.
  *
  * Its mint purpose runs `Init` and `Split`, the transitions that mint boundaries; each checks the
  * whole transaction. Its spend purpose guards the intervals at its address: it accepts a spend
  * only beside a mint under Index, whose mint purpose then checks the transaction, or under the
  * Minter the interval's datum names, which checks it in turn; there it also keeps the interval's
  * identity (address, boundaries, `app`, `minter`), so only its pool changes. Every other
  * purpose fails.
  *
  * The helpers are public, not private: an inline handler cannot reach a private member once
  * compiled.
  */
@Compile
object IndexValidator extends DataParameterizedValidator:

  /** Selects the transition of the redeemer. */
  override inline def mint(param: Data, redeemer: Data, policyId: PolicyId, tx: TxInfo): Unit =
    redeemer.to[IndexAction] match
      case IndexAction.Init(intervalOut) =>
        init(param.to[IndexParams], intervalOut, policyId, tx)
      case IndexAction.Split(intervalIn, leftOut, rightOut) =>
        split(param.to[IndexParams], intervalIn, leftOut, rightOut, policyId, tx)

  /** Succeeds only beside a mint under Index or under the spent interval's Minter. */
  override inline def spend(
      param: Data,
      datum: Option[Data],
      redeemer: Data,
      tx: TxInfo,
      ownRef: TxOutRef
  ): Unit = requireTransition(tx, ownRef)

  /** Index is a policy and an address, nothing else: a certificate, a withdrawal, a vote or a
    * proposal under its hash fails, so the script never runs outside a mint or a spend.
    */
  override inline def reward(
      param: Data,
      redeemer: Data,
      stakingKey: Credential,
      tx: TxInfo
  ): Unit = fail("Index: purpose not supported")

  /** See [[reward]]. */
  override inline def certify(param: Data, redeemer: Data, cert: TxCert, tx: TxInfo): Unit =
    fail("Index: purpose not supported")

  /** See [[reward]]. */
  override inline def vote(param: Data, redeemer: Data, voter: Voter, tx: TxInfo): Unit =
    fail("Index: purpose not supported")

  /** See [[reward]]. */
  override inline def propose(param: Data, proposalProcedure: ProposalProcedure, tx: TxInfo): Unit =
    fail("Index: purpose not supported")

  /** The spend coupling: Index's policy id is the script hash of the own input's address, and the
    * mint field has an entry for it, or for the `minter` of the own input's inline datum (a
    * UTxO without one leaves only Index). Beside a mint under Index, Index's own transition checks
    * the transaction; beside a mint only under Minter, [[requireSameIdentity]] keeps every
    * interval what it was but for its pool, whatever that policy is. The two messages before the
    * others are unreachable on a real ledger: the spend purpose runs only for an input at this
    * script.
    */
  def requireTransition(tx: TxInfo, ownRef: TxOutRef): Unit =
    val ownInput = tx.findInputOrFail(ownRef, "Spend: own input not found")
    val ownHash =
      ownInput.resolved.address.credential.scriptHashOrFail("Spend: own input not at a script")
    if tx.mint.tokens(ownHash).isEmpty then
      val minted = ownInput.resolved.datum match
        case OutputDatum.OutputDatum(d) => tx.mint.tokens(d.to[IntervalDatum].minter).nonEmpty
        case _                          => false
      require(minted, "Index: no transition")
      requireSameIdentity(tx, ownHash)

  /** Outside a mint under Index: exactly one input and one output hold boundaries of `index`, and
    * the output is the input written back at the same full address, with the same two
    * boundaries and only lovelace beside them, and the same `app` and `minter`, the
    * datum compared as `Data`; only the pool and the lovelace may change. So after the `Init` no
    * transaction but Index's own `Split`, which copies them, changes an interval's `app` or
    * `minter`, and a client that reads them from the chain reads what the `Init` wrote.
    */
  def requireSameIdentity(tx: TxInfo, index: PolicyId): Unit =
    val input = tx.inputs.filter(i => holdsBoundary(i.resolved.value, index)) match
      case List.Cons(only, List.Nil) => only.resolved
      case _                         => fail("Index: interval changed beyond its pool")
    val output = tx.outputs.filter(o => holdsBoundary(o.value, index)) match
      case List.Cons(only, List.Nil) => only
      case _                         => fail("Index: interval changed beyond its pool")
    val old = interval(input, index)
    val next = interval(output, index)
    require(
      output.address === input.address && next.lo === old.lo && next.hi === old.hi &&
        output.hasInlineDatum(
          IntervalDatum(next.datum.names, old.datum.app, old.datum.minter)
        ),
      "Index: interval changed beyond its pool"
    )

  /** `Init`: spends the seed, mints exactly the two root boundaries to one interval output at
    * this script, with an empty pool. The creator chooses `app`, `minter` and the staking
    * part. The datum is compared as `Data`, since the derived decoder accepts extra fields.
    *
    * Init accepts extra outputs at Index's address that hold no boundary token: anything sent there
    * without boundary tokens is not an interval and is not protected.
    */
  def init(p: IndexParams, intervalOut: BigInt, policyId: PolicyId, tx: TxInfo): Unit =
    val _ = tx.findInputOrFail(p.seed, "Init: seed not spent")
    require(p.rules.threshold >= BigInt(4), "Init: threshold below 4")
    require(tx.mint.tokens(policyId) === rootTokens, "Init: wrong tokens minted")
    val out = tx.outputs.at(intervalOut)
    require(
      out.address.credential === Credential.ScriptCredential(policyId),
      "Init: interval not at the index"
    )
    val datum = interval(out, policyId).datum
    require(datum.names.isEmpty, "Init: pool not empty")
    require(
      out.hasInlineDatum(IntervalDatum(List.Nil, datum.app, datum.minter)),
      "Init: interval datum not canonical"
    )
    requireBoundaryHolders(tx, policyId, BigInt(0), BigInt(1))

  /** `Split`: divides the full interval `[lo, hi]` at `m = (lo + hi) / 2` into `[lo, m]` and
    * `[m + 1, hi]`, minting exactly the two new boundaries. Both halves keep the input's full
    * address, `app` and `minter`, the pool is partitioned at `m` and compared as `Data`, and
    * the halves hold at least the input's lovelace together. `lo < m` and `m + 1 < hi` keep the
    * new names apart from `lo` and `hi`; since the live intervals are disjoint, no other interval
    * holds them either.
    */
  def split(
      p: IndexParams,
      intervalIn: BigInt,
      leftOut: BigInt,
      rightOut: BigInt,
      policyId: PolicyId,
      tx: TxInfo
  ): Unit =
    val input = tx.inputs.at(intervalIn).resolved
    val old = interval(input, policyId)
    require(old.datum.names.length === p.rules.threshold, "Split: pool not full")
    // Boundaries are non-negative, so `/` floors here.
    val m = (old.lo + old.hi) / BigInt(2)
    require(old.lo < m && m + 1 < old.hi, "Split: interval too small")
    require(tx.mint.tokens(policyId) === splitTokens(m), "Split: wrong tokens minted")
    val left = tx.outputs.at(leftOut)
    val right = tx.outputs.at(rightOut)
    val l = interval(left, policyId)
    val r = interval(right, policyId)
    val h = old.datum.app
    val t = old.datum.minter
    require(
      (leftOut !== rightOut) &&
        left.address === input.address && right.address === input.address &&
        l.lo === old.lo && l.hi === m && r.lo === m + 1 && r.hi === old.hi &&
        l.datum.app === h && r.datum.app === h &&
        l.datum.minter === t && r.datum.minter === t,
      "Split: outputs malformed"
    )
    val parts = Pool.partition(Names.encode(m), old.datum.names)
    require(
      left.hasInlineDatum(IntervalDatum(parts._1, h, t)) &&
        right.hasInlineDatum(IntervalDatum(parts._2, h, t)),
      "Split: pool not partitioned"
    )
    require(
      left.value.getLovelace + right.value.getLovelace >= input.value.getLovelace,
      "Split: lovelace decreased"
    )
    requireBoundaryHolders(tx, policyId, BigInt(1), BigInt(2))

  /** The boundaries `m` and `m + 1`, one each, in ledger order. */
  def splitTokens(m: BigInt): SortedMap[TokenName, BigInt] = SortedMap.unsafeFromList(
    List.Cons(
      (Names.boundaryName(m), BigInt(1)),
      List.Cons((Names.boundaryName(m + 1), BigInt(1)), List.Nil)
    )
  )

  /** The two root boundaries `0` and `2^256 - 1`, one each, in ledger order. */
  def rootTokens: SortedMap[TokenName, BigInt] = SortedMap.unsafeFromList(
    List.Cons(
      (Names.boundaryName(BigInt(0)), BigInt(1)),
      List.Cons((Names.boundaryName(Names.MaxAddress), BigInt(1)), List.Nil)
    )
  )
