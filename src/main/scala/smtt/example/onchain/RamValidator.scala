package smtt.example.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*
import smtt.onchain.{AppMessages, HoldsOnlyChunks, SmttApp, TagsStayAtApp}

/** The parameters of the example App.
  *
  * @param minter
  *   the policy of the tag NFTs: a spend keeps the chunk tag of its input at App, unless the same
  *   transaction burns it
  * @param admin
  *   the key that decides every add and every burn
  */
case class RamParams(minter: PolicyId, admin: PubKeyHash) derives FromData, ToData

/** The example App: an admin key decides.
  *
  * It is written on [[smtt.onchain.SmttApp]], which finds the tag added or burned, refuses foreign
  * tokens at App's payment credential, keeps a chunk in place unless its tag is burned and accepts
  * only the registration of App's own stake credential. This object gives the one rule of the
  * example, the admin's signature, and the words of each refusal. It is an example for the tests
  * and the docs, not a product.
  */
@Compile
object RamValidator
    extends SmttApp[RamParams],
      TagsStayAtApp[RamParams],
      HoldsOnlyChunks[RamParams]:

  /** Reads the parameters of App. */
  inline def decode(params: Data): RamParams = params.to[RamParams]

  /** The family whose chunks App holds. */
  inline def minter(p: RamParams): PolicyId = p.minter

  /** App's own words for the refusals [[smtt.onchain.SmttApp]] makes. */
  inline def messages: AppMessages = AppMessages(
    certificate = "Ram: certificate refused",
    mint = "Ram: wrong tag minted",
    chunkOutput = "Ram: wrong chunk output",
    chunkInput = "Ram: wrong chunk input",
    foreignToken = "Ram: foreign token at App",
    refused = "Ram: refused",
    chunkNotKept = "Ram: chunk tag not kept",
    chunkTags = "Ram: chunk holds several tags"
  )

  /** An add: the admin signed the transaction. The amount withdrawn is not read: the ledger wants
    * the account's whole reward balance withdrawn, which anyone can make more than zero.
    */
  inline def mayCreate(
      p: RamParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    require(tx.isSignedBy(p.admin), "Ram: admin did not sign")
    true

  /** A burn: the admin signed the transaction. */
  inline def mayBurn(
      p: RamParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    require(tx.isSignedBy(p.admin), "Ram: admin did not sign")
    true

  /** A chunk that stays: the admin signed the transaction. */
  inline def mayUpdate(
      p: RamParams,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    require(tx.isSignedBy(p.admin), "Ram: admin did not sign")
    true
