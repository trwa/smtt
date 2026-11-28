package smtt.example.voucher.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*
import scalus.uplc.builtin.Builtins.{
  bData,
  blake2b_256,
  constrData,
  lengthOfByteString,
  mkCons,
  mkNilData,
  serialiseData,
  verifyEd25519Signature
}
import scalus.uplc.builtin.Data.toData
import smtt.onchain.{AppMessages, Names, SmttApp}

/** The voucher treasury: the App of a `Tombstone` tag family, which pays a
  * voucher signed by the authority at most once. The family must be `Tombstone`: in a `Recycle`
  * family a reclaimed voucher's address could be added again, and the voucher paid twice.
  *
  * Its funds sit at its own enterprise address, and anyone may add to them. A redemption is one
  * transaction: Minter's `Add` of the voucher's address, the treasury's withdrawal with
  * `Redeem`, the treasury inputs spent and the payment to the beneficiary. The chunk tag it
  * mints stays at the treasury as the receipt, until a `Reclaim` burns it and pays its lovelace to
  * the beneficiary. Either way the address stays in its pool, so the voucher is never paid again.
  *
  * The authority signs `serialiseData((minter, voucher))`, and the voucher's address is the hash
  * of the same bytes, so a voucher binds to one family. Every payment to a beneficiary carries the
  * inline datum `k`, so one output never pays two vouchers, and the funds the treasury keeps go
  * back as one output of a fixed form, so nobody can lock or fragment them.
  *
  * A voucher with `amount <= 0` is accepted: it moves nothing out of the treasury, and what the
  * authority signs is its own responsibility. [[smtt.example.voucher.VoucherClient.redeem]] refuses
  * one before building, so its sponsor does not pay the receipt and the fee for nothing.
  *
  * It is written on [[smtt.onchain.SmttApp]], which finds the tag added or burned, refuses foreign
  * tokens at the treasury's payment credential, keeps unburned receipts in place and accepts only
  * the treasury's own registration; the treasury gives the rules of a redemption, a reclaim and a
  * spend of its funds, and the words of each refusal.
  */
@Compile
object VoucherTreasury extends SmttApp[VoucherParams]:

  /** Reads the parameters of the treasury. */
  inline def decode(params: Data): VoucherParams = params.to[VoucherParams]

  /** The family whose tags are the receipts. */
  inline def minter(p: VoucherParams): PolicyId = p.minter

  /** The treasury's own words for the refusals [[smtt.onchain.SmttApp]] makes: those the treasury
    * made itself before it was written on [[smtt.onchain.SmttApp]].
    */
  inline def messages: AppMessages = AppMessages(
    certificate = "Voucher: certificate refused",
    mint = "Voucher: wrong tag minted",
    chunkOutput = "Voucher: wrong receipt",
    chunkInput = "Voucher: receipt not burned",
    foreignToken = "Voucher: treasury overspent",
    refused = "Voucher: refused",
    chunkNotKept = "Voucher: receipts are permanent",
    chunkTags = "Voucher: receipt holds several tags"
  )

  /** An add is a redemption: see [[redeems]]. The amount withdrawn is not read: the ledger wants
    * the account's whole reward balance withdrawn, which anyone can make more than zero, and the
    * sponsor of the transaction receives it, not the treasury.
    */
  inline def mayCreate(
      p: VoucherParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[VoucherRedeemer] match
      case VoucherRedeemer.Redeem(voucher, signature) =>
        redeems(p, Address(self, Option.None), name, chunk, voucher, signature, tx)
        true
      case VoucherRedeemer.Reclaim(_) => fail("Voucher: receipt not burned")

  /** A burn is a reclaim: see [[reclaims]]. */
  inline def mayBurn(
      p: VoucherParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[VoucherRedeemer] match
      case VoucherRedeemer.Reclaim(k) =>
        reclaims(p, Address(self, Option.None), k, name, chunk, tx)
        true
      case VoucherRedeemer.Redeem(_, _) => fail("Voucher: wrong tag minted")

  /** Never: a receipt is spent only when the same transaction burns it. */
  inline def mayUpdate(
      p: VoucherParams,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = permanent(tx, before)

  /** Never: a receipt is never moved away. */
  inline def mayLeave(
      p: VoucherParams,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = permanent(tx, before)

  /** The treasury's funds are spent only in a transaction where the treasury's reward runs, which
    * bounds what leaves it.
    */
  inline def maySpendOther(p: VoucherParams, utxo: TxOut, redeemer: Data, tx: TxInfo): Boolean =
    require(
      tx.withdrawals.contains(utxo.address.credential),
      "Voucher: no redemption in transaction"
    )
    true

  /** `false`, after the check that the treasury's reward runs: a receipt not burned never leaves
    * and never changes. A helper, not private: an inline handler cannot reach a private member
    * once compiled.
    */
  def permanent(tx: TxInfo, receipt: TxOut): Boolean =
    require(
      tx.withdrawals.contains(receipt.address.credential),
      "Voucher: no redemption in transaction"
    )
    false

  /** The inline datum of the treasury's funds: `Constr 0 []`, the unit value as Data. */
  val FundsDatum: Data = constrData(0, mkNilData())

  /** The bytes the authority signs for `v`, and whose hash is its address: the voucher bound to
    * the family of `minter`.
    */
  def signedBytes(minter: PolicyId, v: Voucher): ByteString =
    // The pair as Data, `Constr 0 [policy, voucher]`, written with builtins: the compiler cannot
    // lower the derived ToData of a tuple whose element has a derived instance.
    serialiseData(constrData(0, mkCons(bData(minter), mkCons(v.toData, mkNilData()))))

  /** The address of `v` in the family of `minter`: the hash of [[signedBytes]], 32 bytes. */
  def addressOf(minter: PolicyId, v: Voucher): ByteString =
    blake2b_256(signedBytes(minter, v))

  /** The redemption of `v`: the authority signed it, the transaction ends by its deadline, mints
    * exactly the chunk tag of its address into a receipt at `own`, pays the beneficiary at least
    * the amount in outputs tagged with the address, and takes at most the amount from the
    * treasury. A helper, not private: an inline handler cannot reach a private member once
    * compiled.
    *
    * The receipt holds lovelace and its tag only, with no reference script: a token or a script
    * the redeemer put there would make its reclaim dearer, and a reference script of the tag
    * script or of the treasury would make a reclaim that attaches that script fail on the ledger.
    */
  def redeems(
      p: VoucherParams,
      own: Address,
      name: ByteString,
      receipt: TxOut,
      v: Voucher,
      signature: ByteString,
      tx: TxInfo
  ): Unit =
    require(
      lengthOfByteString(signature) === BigInt(64) &&
        lengthOfByteString(p.authority) === BigInt(32) &&
        verifyEd25519Signature(p.authority, signedBytes(p.minter, v), signature),
      "Voucher: bad signature"
    )
    require(tx.validToOrFail("Voucher: expired") <= v.validUntil, "Voucher: expired")
    val k = addressOf(p.minter, v)
    require(name === Names.chunkName(k), "Voucher: wrong tag minted")
    require(
      receipt.address === own &&
        receipt.hasInlineDatum(Receipt(v.id, v.beneficiary)) &&
        receipt.referenceScript.isEmpty &&
        receipt.value.withoutLovelace === Value(p.minter, name, BigInt(1)),
      "Voucher: wrong receipt"
    )
    require(
      paidTagged(tx, paidAddress(v.beneficiary), k) >= v.amount,
      "Voucher: beneficiary underpaid"
    )
    keepsTreasury(tx, own, p.minter, v.amount)

  /** The reclaim of the receipt of address `k`: the transaction burns its chunk tag, pays its
    * lovelace to the beneficiary its datum names in outputs tagged with `k`, and takes nothing
    * from the treasury.
    */
  def reclaims(
      p: VoucherParams,
      own: Address,
      k: ByteString,
      name: ByteString,
      receipt: TxOut,
      tx: TxInfo
  ): Unit =
    require(name === Names.chunkName(k), "Voucher: receipt not burned")
    val datum = receipt.datum.inlineOrFail[Receipt]("Voucher: wrong receipt")
    require(
      paidTagged(tx, paidAddress(datum.beneficiary), k) >= receipt.value.getLovelace,
      "Voucher: reclaim not paid to beneficiary"
    )
    keepsTreasury(tx, own, p.minter, BigInt(0))

  /** The treasury loses at most `allowance` lovelace and nothing else. Its inputs are all those at
    * its payment credential, whatever their staking part, without a token of `minter` (the
    * receipts). What it keeps is the one output at its payment credential without such a token,
    * if any: at its own enterprise address, with the inline [[FundsDatum]], no reference script,
    * lovelace only. Another form could lock the funds (a datum hash nobody knows), make spending
    * them dear (tokens, a reference script) or fragment them (two outputs).
    */
  def keepsTreasury(tx: TxInfo, own: Address, minter: PolicyId, allowance: BigInt): Unit =
    val spent = tx.inputs.foldLeft(Value.zero) { (sum, in) =>
      val out = in.resolved
      if out.address.credential === own.credential && isFree(out.value, minter) then sum + out.value
      else sum
    }
    val outs = tx.outputs.filter { out =>
      out.address.credential === own.credential && isFree(out.value, minter)
    }
    val kept = outs match
      case List.Nil                 => BigInt(0)
      case List.Cons(out, List.Nil) =>
        require(
          out.address === own &&
            out.datum === OutputDatum.OutputDatum(FundsDatum) &&
            out.referenceScript.isEmpty &&
            out.value === Value.lovelace(out.value.getLovelace),
          "Voucher: treasury overspent"
        )
        out.value.getLovelace
      case _ => fail("Voucher: treasury overspent")
    require(
      Value.lovelace(kept + allowance).containsAtLeast(spent),
      "Voucher: treasury overspent"
    )

  /** The lovelace of the outputs at `addr` whose inline datum is `k`. */
  def paidTagged(tx: TxInfo, addr: Address, k: ByteString): BigInt =
    val tag = OutputDatum.OutputDatum(k.toData)
    tx.outputs.foldLeft(BigInt(0)) { (sum, out) =>
      if out.address === addr && out.datum === tag then sum + out.value.getLovelace else sum
    }

  /** Whether `value` holds no token of `minter`. */
  def isFree(value: Value, minter: PolicyId): Boolean = value.tokens(minter).isEmpty

  /** The enterprise address of `beneficiary`: the payment counts only there, so nobody can attach
    * a staking part of their own to the beneficiary's funds.
    */
  def paidAddress(beneficiary: PubKeyHash): Address =
    Address(Credential.PubKeyCredential(beneficiary), Option.None)
