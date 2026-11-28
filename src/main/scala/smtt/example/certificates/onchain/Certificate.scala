package smtt.example.certificates.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

/** A certificate the issuer gives to a subject: the inline datum of its chunk at the issuing
  * contract, and what its name commits to, with the family and the issuer.
  *
  * @param subject
  *   the full address the certificate is delivered to, and the only one
  * @param claim
  *   what the issuer certifies about the subject, in the application's own encoding; a serial
  *   number in it tells apart two certificates with the same words
  */
case class Certificate(subject: Address, claim: ByteString) derives FromData, ToData, Eq

/** The parameters of the issuing contract.
  *
  * @param minter
  *   the tag family (Minter's policy id), of burn mode `Disabled`, whose tags are the certificates
  * @param issuer
  *   the key that signs every issue
  */
case class CertificatesParams(minter: PolicyId, issuer: PubKeyHash) derives FromData, ToData, Eq
