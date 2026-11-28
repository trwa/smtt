package smtt.example.names.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*
import smtt.onchain.{AppMessages, HoldsOnlyChunks, SmttApp}

/** The name registry: the App of a `Recycle` tag family whose chunk tags are
  * names that expire.
  *
  * A name's address is its bytes padded to the width of an address, and its chunk sits at the
  * registry's enterprise address with a [[NameRecord]]: the owner and the expiry. The owner
  * registers it with an expiry in the future, and until then may renew it (a later expiry) or
  * transfer it (another owner) by spending the chunk and writing it back. From the expiry on
  * anyone may release it: the burn takes the name out of its pool, so anyone may register it
  * again. The chunk's lovelace goes wherever the releaser says, which is what pays someone to
  * release expired names.
  *
  * It is written on [[smtt.onchain.SmttApp]], which finds the tag added or burned, refuses foreign
  * tokens at the registry's payment credential, keeps a chunk whose tag is not burned at its full
  * address with its tokens, refuses a UTxO there without a tag ([[smtt.onchain.HoldsOnlyChunks]])
  * and accepts only the registry's own registration. The registry gives the rules of a register,
  * a release, a renewal and a transfer, and the words of each refusal.
  */
@Compile
object NameRegistry extends SmttApp[NamesParams], HoldsOnlyChunks[NamesParams]:

  /** Reads the parameters of the registry. */
  inline def decode(params: Data): NamesParams = params.to[NamesParams]

  /** The family whose tags are the names. */
  inline def minter(p: NamesParams): PolicyId = p.minter

  /** The registry's own words for the refusals [[smtt.onchain.SmttApp]] makes. The hooks never
    * return `false` (they fail with their own message instead), so `refused` is the refusal of a
    * UTxO at the registry without a tag.
    */
  inline def messages: AppMessages = AppMessages(
    certificate = "Names: certificate refused",
    mint = "Names: wrong tag minted",
    chunkOutput = "Names: wrong chunk",
    chunkInput = "Names: tag not burned",
    foreignToken = "Names: foreign output at contract",
    refused = "Names: not a chunk",
    chunkNotKept = "Names: chunk not kept",
    chunkTags = "Names: chunk holds several tags"
  )

  /** An add is a register: see [[registers]]. The amount withdrawn is not read: the ledger wants
    * the account's whole reward balance withdrawn, which anyone can make more than zero, and the
    * sponsor of the transaction receives it.
    */
  inline def mayCreate(
      p: NamesParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[NamesRedeemer] match
      case NamesRedeemer.Register(k) =>
        registers(p.minter, Address(self, Option.None), k, name, chunk, tx)
        true
      case _ => fail("Names: wrong redeemer")

  /** A burn is a release: see [[releases]]. Who may release is the expiry's to say: anyone, from
    * the expiry on.
    */
  inline def mayBurn(
      p: NamesParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[NamesRedeemer] match
      case NamesRedeemer.Release(k) =>
        releases(Address(self, Option.None), k, name, chunk, tx)
        true
      case _ => fail("Names: wrong redeemer")

  /** A chunk written back at its full address with its tokens is a renewal or a transfer: see
    * [[rewrites]]. A spend with `Release` must burn the tag instead.
    */
  inline def mayUpdate(
      p: NamesParams,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[NamesRedeemer] match
      case NamesRedeemer.Renew(expiry) =>
        val old = recordOf(before)
        require(expiry > old.expiry, "Names: expiry not extended")
        rewrites(after, old, NameRecord(old.owner, expiry), tx)
        true
      case NamesRedeemer.Transfer(owner) =>
        val old = recordOf(before)
        rewrites(after, old, NameRecord(owner, old.expiry), tx)
        true
      case NamesRedeemer.Release(_) => fail("Names: tag not burned")
      case _                        => fail("Names: wrong redeemer")

  /** Never: a name's tag stays at the registry until it is burned. A spend with `Release` that
    * does not burn the tag says so.
    */
  inline def mayLeave(
      p: NamesParams,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[NamesRedeemer] match
      case NamesRedeemer.Release(_) => fail("Names: tag not burned")
      case _                        => false

  /** The register of `k`, whose tag `name` the transaction mints into `chunk`: `name` is `k`, the
    * chunk sits at `own` with lovelace, the tag and an inline record only, the record's owner
    * signs, the transaction ends by the record's expiry, and no other output sits at the
    * registry's payment credential. A helper, not private: an inline hook cannot reach a private
    * member once compiled.
    */
  def registers(
      minter: PolicyId,
      own: Address,
      k: ByteString,
      name: ByteString,
      chunk: TxOut,
      tx: TxInfo
  ): Unit =
    require(name === k, "Names: wrong tag minted")
    val record = chunk.datum.inlineOrFail[NameRecord]("Names: wrong chunk")
    require(
      chunk.address === own &&
        chunk.referenceScript.isEmpty &&
        chunk.value.withoutLovelace === Value(minter, name, BigInt(1)),
      "Names: wrong chunk"
    )
    require(tx.isSignedBy(record.owner), "Names: owner did not sign")
    require(
      tx.validToOrFail("Names: expiry not in the future") <= record.expiry,
      "Names: expiry not in the future"
    )
    onlyAt(tx, own, BigInt(1))

  /** The release of `k`, whose tag `name` the transaction burns from `chunk`: `name` is `k`, the
    * transaction starts at or after the expiry of the chunk's record, and writes nothing to the
    * registry's payment credential.
    */
  def releases(own: Address, k: ByteString, name: ByteString, chunk: TxOut, tx: TxInfo): Unit =
    require(name === k, "Names: tag not burned")
    val record = chunk.datum.inlineOrFail[NameRecord]("Names: wrong chunk")
    require(tx.validFromOrFail("Names: not expired") >= record.expiry, "Names: not expired")
    onlyAt(tx, own, BigInt(0))

  /** The renewal or transfer of a chunk into `after`, from `old` to `next`: its owner signs, the
    * transaction ends by its expiry, and `after` carries no reference script and `next` inline.
    * [[smtt.onchain.SmttApp]] has checked that `after` is at the same full address with the same
    * tokens; its lovelace is the owner's, who signs.
    */
  def rewrites(after: TxOut, old: NameRecord, next: NameRecord, tx: TxInfo): Unit =
    require(tx.isSignedBy(old.owner), "Names: owner did not sign")
    require(tx.validToOrFail("Names: expired") <= old.expiry, "Names: expired")
    require(after.referenceScript.isEmpty, "Names: chunk not kept")
    require(after.hasInlineDatum(next), "Names: wrong record")

  /** The record of the chunk `chunk`: its inline datum. */
  def recordOf(chunk: TxOut): NameRecord =
    chunk.datum.inlineOrFail[NameRecord]("Names: not a chunk")

  /** Exactly `n` outputs of the transaction sit at the payment credential of `own`. */
  def onlyAt(tx: TxInfo, own: Address, n: BigInt): Unit =
    val at = tx.outputs.foldLeft(BigInt(0)) { (count, out) =>
      if out.address.credential === own.credential then count + 1 else count
    }
    require(at === n, "Names: foreign output at contract")
