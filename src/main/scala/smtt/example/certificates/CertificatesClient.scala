package smtt.example.certificates

import scala.concurrent.{ExecutionContext, Future}

import scalus.cardano.address.{
  Address,
  Network,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart
}
import scalus.cardano.ledger.utils.MinCoinSizedTransactionOutput
import scalus.cardano.ledger.{Certificate as _, *}
import scalus.cardano.node.BlockchainProvider
import scalus.cardano.onchain.plutus.prelude.Option as OnchainOption
import scalus.cardano.onchain.plutus.v3 as plutus
import scalus.cardano.onchain.plutus.v3.{Credential, PubKeyHash, StakingCredential}
import scalus.cardano.txbuilder.{TransactionSigner, TxBuilder}
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import smtt.example.certificates.onchain.*
import smtt.offchain.{AppAuth, SmttClient, SmttError}
import smtt.onchain.{Burn, FamilyRules}

/** The off-chain side of the issuing contract: issue a certificate, deliver it to its subject,
  * verify it wherever it is. A certificate is found by its name, which commits to its whole
  * content, so whoever holds the certificate's content can ask for it.
  *
  * @param issuer
  *   the key that signs every issue: the signer of `client` must hold it
  */
class CertificatesClient(
    /** The client of the tag family whose App is the issuing contract: the contract is its
      * [[smtt.offchain.SmttClient.app]], the chain its provider, the network and the family
      * its off-chain API; it sends every issue and every delivery, and its sponsor pays for them.
      */
    val client: SmttClient,
    issuer: PubKeyHash
):
  private val env: CardanoInfo = client.offchain.env

  private val minter: PolicyId = client.offchain.policyId

  private val contract: Script.PlutusV3 = client.app

  private given ExecutionContext = client.provider.executionContext

  /** The enterprise address of the issuing contract, where every certificate is born. */
  val contractAddress: Address = CertificatesClient.contractAddress(env.network, contract)

  /** Issues `certificate`: adds its name, which mints its tag to the contract with `certificate`
    * as its datum, signed by the issuer.
    *
    * @return
    *   the hash of the issue, [[smtt.offchain.SmttError.AddressTaken]] when the same certificate
    *   was issued already, or another [[smtt.offchain.SmttError]]: as with
    *   [[smtt.offchain.SmttClient]], the future always completes successfully
    */
  def issue(certificate: Certificate): Future[Either[SmttError, TransactionHash]] =
    val auth = AppAuth(().toData, signers = Set(AddrKeyHash.fromByteString(issuer.hash)))
    client.addRaw(nameOf(certificate), certificate.toData, auth)

  /** Delivers `certificate`: spends its chunk from the contract and pays its value, the tag
    * included, to the subject's address with the certificate as its inline datum, its lovelace
    * raised to the min-ADA of that output when needed. Anyone may deliver; the sponsor pays.
    *
    * @return
    *   the hash of the delivery, [[smtt.offchain.SmttError.Absent]] when the certificate was never
    *   issued, [[smtt.offchain.SmttError.Refused]] when it was delivered already, when the UTxO at
    *   the contract holds another datum (a tag paid back by its holder) or when the subject's
    *   staking part is a pointer, or another [[smtt.offchain.SmttError]], as with
    *   [[smtt.offchain.SmttClient.updateRaw]]: a delivery that loses the chunk to another one reads
    *   it again and finds it delivered
    */
  def deliver(certificate: Certificate): Future[Either[SmttError, TransactionHash]] =
    client.updateRaw(nameOf(certificate), AppAuth(().toData), deliveryOf(_, certificate))

  /** The UTxO that holds the tag of `certificate` now, wherever it is: at the contract before its
    * delivery, at the subject's address or further on after it. The name is recomputed from the
    * certificate and looked up under the family's policy, and the UTxO must hold that tag once. A
    * UTxO found proves that the issuer issued exactly this certificate, whatever its datum says
    * now; a certificate with any other subject or claim has another name.
    *
    * @return
    *   the holder, `None` when the certificate was never issued, or an
    *   [[smtt.offchain.SmttError]]: [[smtt.offchain.SmttError.Inconsistent]] when the provider
    *   answers with a UTxO that does not hold the tag
    */
  def verify(certificate: Certificate): Future[Either[SmttError, Option[Utxo]]] =
    val k = nameOf(certificate)
    client.lookupRaw(k).map {
      case Right(Some(u))
          if u.output.value.assets.assets.get(minter).flatMap(_.get(AssetName(k))) !=
            Some(1L) =>
        Left(SmttError.Inconsistent(s"${u.input} does not hold the tag of the certificate"))
      case other => other
    }

  /** The name of `certificate` in this family, for this issuer. */
  def nameOf(certificate: Certificate): ByteString =
    CertificatesValidator.nameOf(minter, issuer, certificate)

  /** The steps that deliver `chunk`, the chunk of `certificate` as read now, to the subject's
    * address with the certificate as its inline datum, its lovelace raised to the min-ADA of that
    * output when needed; or why it cannot be delivered.
    */
  private def deliveryOf(
      chunk: Utxo,
      certificate: Certificate
  ): Either[SmttError, TxBuilder => TxBuilder] =
    val datum = certificate.toData
    if chunk.output.address != contractAddress then
      Left(SmttError.Refused("the certificate was delivered already"))
    else if !chunk.output.inlineDatum.contains(datum) then
      Left(SmttError.Refused("the tag at the contract holds another datum"))
    else
      CertificatesClient.ledgerAddress(env.network, certificate.subject) match
        case None          => Left(SmttError.Refused("the subject's staking part is a pointer"))
        case Some(subject) =>
          val value = chunk.output.value
          val bare = TransactionOutput(subject, value, datum)
          val minAda = MinCoinSizedTransactionOutput.computeMinAda(Sized(bare), env.protocolParams)
          val coin = if minAda > value.coin then minAda else value.coin
          Right(_.output(TransactionOutput(subject, Value(coin, value.assets), datum)))

/** The addresses of the certificates, and the client of a new issuing contract. */
object CertificatesClient:
  /** The certificates client of a new `Disabled` family whose App is the issuing contract of
    * `issuer`: the contract is applied to the family's policy id by
    * [[smtt.offchain.SmttClient.forNewFamily]], which takes the other parameters. It acts only
    * once `client.create()` has created the family, which also verifies it; any other user of
    * the family takes [[attach]].
    */
  def forNewFamily(
      provider: BlockchainProvider,
      seed: TransactionInput,
      threshold: BigInt,
      issuer: PubKeyHash,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): CertificatesClient =
    CertificatesClient(
      SmttClient.forNewFamily(
        provider,
        seed,
        FamilyRules(threshold, Burn.Disabled),
        policy => CertificatesContract.applied(CertificatesParams(policy, issuer)).script,
        sponsor,
        signer,
        confirmation,
        scriptRefs
      ),
      issuer
    )

  /** The certificates client of the existing `Disabled` family of `seed` whose App is the issuing
    * contract of `issuer`, once [[smtt.offchain.SmttClient.attach]] has verified it: for a
    * subject, a verifier or a deliverer who did not create the family.
    *
    * @return
    *   the client, [[smtt.offchain.SmttError.Unverified]] when the family on the chain is not the
    *   one these parameters describe, or another [[smtt.offchain.SmttError]]
    */
  def attach(
      provider: BlockchainProvider,
      seed: TransactionInput,
      threshold: BigInt,
      issuer: PubKeyHash,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): Future[Either[SmttError, CertificatesClient]] =
    SmttClient
      .attach(
        provider,
        seed,
        FamilyRules(threshold, Burn.Disabled),
        policy => CertificatesContract.applied(CertificatesParams(policy, issuer)).script,
        sponsor,
        signer,
        confirmation,
        scriptRefs
      )
      .map(_.map(CertificatesClient(_, issuer)))(using provider.executionContext)

  /** The enterprise address of `contract` on `network`. */
  def contractAddress(network: Network, contract: Script.PlutusV3): Address =
    ShelleyAddress(
      network,
      ShelleyPaymentPart.Script(contract.scriptHash),
      ShelleyDelegationPart.Null
    )

  /** `address` as the contract reads it, for the subject of a
    * [[smtt.example.certificates.onchain.Certificate]].
    */
  def plutusAddress(address: Address): plutus.Address =
    LedgerToPlutusTranslation.getAddress(address)

  /** The Shelley address on `network` the contract reads as `address`; `None` when its staking
    * part is a pointer, which a delivery does not write.
    */
  def ledgerAddress(network: Network, address: plutus.Address): Option[Address] =
    val payment = address.credential match
      case Credential.PubKeyCredential(h) =>
        ShelleyPaymentPart.Key(AddrKeyHash.fromByteString(h.hash))
      case Credential.ScriptCredential(h) => ShelleyPaymentPart.Script(ScriptHash.fromByteString(h))
    val delegation = address.stakingCredential match
      case OnchainOption.None => Some(ShelleyDelegationPart.Null)
      case OnchainOption.Some(StakingCredential.StakingHash(Credential.PubKeyCredential(h))) =>
        Some(ShelleyDelegationPart.Key(StakeKeyHash.fromByteString(h.hash)))
      case OnchainOption.Some(StakingCredential.StakingHash(Credential.ScriptCredential(h))) =>
        Some(ShelleyDelegationPart.Script(ScriptHash.fromByteString(h)))
      case OnchainOption.Some(_) => None
    delegation.map(ShelleyAddress(network, payment, _))
