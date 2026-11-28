package smtt.example.certificates.onchain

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
import smtt.onchain.{AppMessages, HoldsOnlyChunks, SmttApp}

/** The issuing contract: the App of a `Disabled` tag family whose tags are
  * certificates. The family must be `Disabled`, so a certificate, once issued, is never burned and
  * its name never minted again.
  *
  * The name of a certificate commits to its whole content: blake2b-256 of
  * `serialiseData((minter, issuer, subject, claim))`. An issue is Minter's `Add` of
  * that name, signed by the issuer, with the certificate as the chunk's datum. The chunk then
  * leaves App once, on purpose: anyone may deliver it, but only to the subject's address, with the
  * same datum. From there the tag is a plain NFT the subject holds. Whoever knows the certificate
  * recomputes its name and finds the tag under the family's policy, wherever it is: the name
  * proves the claim, whatever datum a later holder writes. App never sees the tag again, unless its
  * holder pays it back to App's address, which is the holder's own choice; two tags paid back in
  * one output are locked there for good (see [[smtt.onchain.SmttApp]]).
  *
  * It is written on [[smtt.onchain.SmttApp]], which finds the tag added, refuses foreign tokens at
  * App's payment credential, sends every spend of a chunk to [[mayLeave]] or [[mayUpdate]] and
  * accepts only App's own registration. It holds nothing but chunks
  * ([[smtt.onchain.HoldsOnlyChunks]]), and it is the one application whose tags leave App:
  * [[mayLeave]] allows the delivery.
  */
@Compile
object CertificatesValidator
    extends SmttApp[CertificatesParams],
      HoldsOnlyChunks[CertificatesParams]:

  /** Reads the parameters of the contract. */
  inline def decode(params: Data): CertificatesParams = params.to[CertificatesParams]

  /** The family whose tags are the certificates. */
  inline def minter(p: CertificatesParams): PolicyId = p.minter

  /** The contract's words for the refusals [[smtt.onchain.SmttApp]] makes. */
  inline def messages: AppMessages = AppMessages(
    certificate = "Certificates: stake certificate refused",
    mint = "Certificates: name is not the certificate's hash",
    chunkOutput = "Certificates: wrong certificate output",
    chunkInput = "Certificates: never burned",
    foreignToken = "Certificates: wrong certificate output",
    refused = "Certificates: not a certificate",
    chunkNotKept = "Certificates: not delivered to the subject",
    chunkTags = "Certificates: certificate holds several tags"
  )

  /** An add is an issue: see [[issues]]. Neither the redeemer nor the amount withdrawn is read:
    * the ledger wants the account's whole reward balance withdrawn, which anyone can make more
    * than zero.
    */
  inline def mayCreate(
      p: CertificatesParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    issues(p, Address(self, Option.None), name, chunk, tx)
    true

  /** Never: the family is `Disabled`, and its tag policy refuses every burn too. */
  inline def mayBurn(
      p: CertificatesParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = fail("Certificates: never burned")

  /** Never: a certificate at App only leaves it, to its subject, who is never App. */
  inline def mayUpdate(
      p: CertificatesParams,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = false

  /** The delivery: `after`, the one output that holds the tag, is at the subject's full address
    * the certificate in `before`'s datum records, with the same inline datum. The redeemer is not
    * read, and anyone may deliver.
    */
  inline def mayLeave(
      p: CertificatesParams,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    val certificate = before.datum.inlineOrFail[Certificate]("Certificates: not a certificate")
    require(after.address === certificate.subject, "Certificates: not delivered to the subject")
    require(after.hasInlineDatum(certificate), "Certificates: delivered without its datum")
    true

  /** The name of the certificate `c` of `issuer` in the family of `minter`: blake2b-256 of
    * `serialiseData((minter, issuer, subject, claim))`, 32 bytes.
    */
  def nameOf(minter: PolicyId, issuer: PubKeyHash, c: Certificate): ByteString =
    // The tuple as Data, `Constr 0 [policy, issuer, subject, claim]`, written with builtins: the
    // compiler cannot lower the derived ToData of a tuple whose element has a derived instance.
    val fields = mkCons(
      bData(minter),
      mkCons(bData(issuer.hash), mkCons(c.subject.toData, mkCons(bData(c.claim), mkNilData())))
    )
    blake2b_256(serialiseData(constrData(0, fields)))

  /** The issue of the tag `name`, whose one output is `chunk` (SmttApp found both): the issuer
    * signed; the only output at App's payment credential is `chunk`, at App's enterprise address
    * `own` with no reference script and a certificate datum whose subject is not App; `name` is
    * that certificate's name; the chunk holds lovelace and its tag only. A helper, not private: an
    * inline hook cannot reach a private member once compiled.
    *
    * The only output at App: SmttApp refuses a foreign token there, and this also refuses a second
    * output of lovelace or of the family. The subject is not App: delivered to App's payment
    * credential, the tag would never leave App, and could be delivered again and again.
    */
  def issues(
      p: CertificatesParams,
      own: Address,
      name: ByteString,
      chunk: TxOut,
      tx: TxInfo
  ): Unit =
    require(tx.isSignedBy(p.issuer), "Certificates: issuer did not sign")
    val atV = tx.outputs
      .filter(_.address.credential === own.credential)
      .singleOrFail("Certificates: one output at the contract only")
    require(
      atV.address === own && chunk.address === own && chunk.referenceScript.isEmpty,
      "Certificates: wrong certificate output"
    )
    val certificate =
      chunk.datum.inlineOrFail[Certificate]("Certificates: wrong certificate output")
    require(
      certificate.subject.credential !== own.credential,
      "Certificates: subject is the contract"
    )
    require(
      name === nameOf(p.minter, p.issuer, certificate),
      "Certificates: name is not the certificate's hash"
    )
    require(
      chunk.value.withoutLovelace === Value(p.minter, name, BigInt(1)),
      "Certificates: wrong certificate output"
    )
