package smtt.example.registry.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*
import scalus.uplc.builtin.Builtins.{
  bData,
  blake2b_256,
  constrData,
  mkCons,
  mkNilData,
  serialiseData
}
import scalus.uplc.builtin.Data.toData
import smtt.onchain.{AppMessages, Names, SmttApp, TagsStayAtApp}

/** The anti-replay registry: the App of a `Tombstone` tag family, where each
  * key records the nonces it uses, each at most once. The family must be `Tombstone`: in a
  * `Recycle` family a released nonce's address could be added again, and the nonce replayed.
  *
  * The address of a nonce is the hash of `serialiseData((minter, owner, nonce))`, so a nonce
  * binds to its owner and its family. A use is one transaction: Minter's `Add` of the
  * address, the registry's withdrawal with `Use`, signed by the owner; the chunk tag it mints
  * stays at the registry as the entry, with the datum `Entry(owner, nonce)`. A `Release` signed by
  * the owner burns the entry and frees its min-ADA; the address stays in its pool, so the nonce is
  * never used again.
  *
  * It is written on [[smtt.onchain.SmttApp]], which finds the tag added or burned, refuses foreign
  * tokens at the registry's payment credential, keeps every entry not burned in place
  * ([[smtt.onchain.TagsStayAtApp]], and no update) and accepts only the registry's own
  * registration; the registry gives the rules of a use and a release, and the words of each
  * refusal.
  *
  * A UTxO at the registry without a tag of the family is nobody's: a use or a release may spend
  * it, since it holds nothing the registry keeps.
  */
@Compile
object RegistryValidator extends SmttApp[RegistryParams], TagsStayAtApp[RegistryParams]:

  /** Reads the parameters of the registry. */
  inline def decode(params: Data): RegistryParams = params.to[RegistryParams]

  /** The family whose tags are the entries. */
  inline def minter(p: RegistryParams): PolicyId = p.minter

  /** The registry's own words for the refusals [[smtt.onchain.SmttApp]] makes. `refused` is never
    * reached: no hook of the registry returns `false`, each fails with its own message instead.
    */
  inline def messages: AppMessages = AppMessages(
    certificate = "Registry: certificate refused",
    mint = "Registry: wrong tag minted",
    chunkOutput = "Registry: wrong entry",
    chunkInput = "Registry: entry not burned",
    foreignToken = "Registry: wrong entry",
    refused = "Registry: refused",
    chunkNotKept = "Registry: entries are permanent",
    chunkTags = "Registry: entry holds several tags"
  )

  /** An add is a use: see [[uses]]. The amount withdrawn is not read: the ledger wants the
    * account's whole reward balance withdrawn, which anyone can make more than zero, and the
    * sponsor of the transaction receives it.
    */
  inline def mayCreate(
      p: RegistryParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[RegistryRedeemer] match
      case RegistryRedeemer.Use(owner, nonce) =>
        uses(p, Address(self, Option.None), owner, nonce, name, chunk, tx)
        true
      case RegistryRedeemer.Release(_, _) => fail("Registry: entry not burned")

  /** A burn is a release: see [[releases]]. */
  inline def mayBurn(
      p: RegistryParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[RegistryRedeemer] match
      case RegistryRedeemer.Release(owner, nonce) =>
        releases(p, Address(self, Option.None), owner, nonce, name, tx)
        true
      case RegistryRedeemer.Use(_, _) => fail("Registry: wrong tag minted")

  /** Never: an entry is spent only when the same transaction burns it. */
  inline def mayUpdate(
      p: RegistryParams,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = false

  /** A UTxO at the registry without a tag of the family is spent only in a transaction where the
    * registry's reward runs: a use or a release.
    */
  inline def maySpendOther(p: RegistryParams, utxo: TxOut, redeemer: Data, tx: TxInfo): Boolean =
    require(tx.withdrawals.contains(utxo.address.credential), "Registry: no withdrawal")
    true

  /** The use of `nonce` by `owner`: the owner signed, the tag minted is the one of its address, and
    * the only output at the registry's payment credential is the entry `chunk`, at `own`, with the
    * datum `Entry(owner, nonce)` and no reference script ([[smtt.onchain.SmttApp]] refuses any
    * other token in it). A helper, not private: an inline handler cannot reach a private member
    * once compiled.
    */
  def uses(
      p: RegistryParams,
      own: Address,
      owner: PubKeyHash,
      nonce: ByteString,
      name: ByteString,
      chunk: TxOut,
      tx: TxInfo
  ): Unit =
    require(tx.isSignedBy(owner), "Registry: owner did not sign")
    require(
      name === Names.chunkName(addressOf(p.minter, owner, nonce)),
      "Registry: wrong tag minted"
    )
    require(
      chunk.address === own &&
        chunk.datum === OutputDatum.OutputDatum(Entry(owner, nonce).toData) &&
        chunk.referenceScript.isEmpty,
      "Registry: wrong entry"
    )
    outputsAt(tx, own) match
      case List.Cons(_, List.Nil) => ()
      case _                      => fail("Registry: wrong entry")

  /** The release of the entry of `nonce` of `owner`: the owner signed, the tag burned is the one
    * of its address, and the transaction writes nothing to the registry's payment credential.
    */
  def releases(
      p: RegistryParams,
      own: Address,
      owner: PubKeyHash,
      nonce: ByteString,
      name: ByteString,
      tx: TxInfo
  ): Unit =
    require(tx.isSignedBy(owner), "Registry: owner did not sign")
    require(
      name === Names.chunkName(addressOf(p.minter, owner, nonce)),
      "Registry: entry not burned"
    )
    require(outputsAt(tx, own).isEmpty, "Registry: stray output")

  /** The outputs at the payment credential of `own`, whatever their staking part. */
  def outputsAt(tx: TxInfo, own: Address): List[TxOut] =
    tx.outputs.filter(_.address.credential === own.credential)

  /** The bytes whose hash is the address of `nonce` of `owner` in the family of `minter`:
    * `serialiseData((minter, owner, nonce))`.
    */
  def keyBytes(minter: PolicyId, owner: PubKeyHash, nonce: ByteString): ByteString =
    serialiseData(
      constrData(
        0,
        mkCons(bData(minter), mkCons(bData(owner.hash), mkCons(bData(nonce), mkNilData())))
      )
    )

  /** The address of `nonce` of `owner` in the family of `minter`: the hash of [[keyBytes]],
    * 32 bytes.
    */
  def addressOf(minter: PolicyId, owner: PubKeyHash, nonce: ByteString): ByteString =
    blake2b_256(keyBytes(minter, owner, nonce))
