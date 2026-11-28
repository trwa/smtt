package smtt.example.registry

import scala.concurrent.{ExecutionContext, Future}

import scalus.cardano.address.{
  Address,
  Network,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart
}
import scalus.cardano.ledger.*
import scalus.cardano.node.BlockchainProvider
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.TransactionSigner
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import smtt.example.registry.onchain.*
import smtt.offchain.{AppAuth, SmttClient, SmttError}
import smtt.onchain.{Burn, FamilyRules, IntervalDatum}

/** The off-chain side of the anti-replay registry for one owner: use a nonce, release its entry,
  * ask whether a nonce of any owner is used.
  *
  * @param client
  *   the client of the tag family whose App is the registry: the registry script is its
  *   [[smtt.offchain.SmttClient.app]], and its sponsor pays the fees and the entry's min-ADA
  * @param owner
  *   the key whose nonces this client uses; the client's signer must hold it
  */
class RegistryClient(val client: SmttClient, val owner: PubKeyHash):
  private given ExecutionContext = client.provider.executionContext

  private val minter: PolicyId = client.offchain.policyId

  private val ownerKey: AddrKeyHash = AddrKeyHash.fromByteString(owner.hash)

  /** The enterprise address of the registry, where its entries sit. */
  val registryAddress: Address =
    RegistryClient.registryAddress(client.offchain.env.network, client.app)

  /** Uses `nonce`: adds its address, which mints its entry to the registry with the datum
    * `Entry(owner, nonce)`, signed by the owner.
    *
    * @return
    *   the hash of the use, [[smtt.offchain.SmttError.AddressTaken]] when the nonce is already
    *   used, or another [[smtt.offchain.SmttError]]; the future always completes successfully
    */
  def use(nonce: ByteString): Future[Either[SmttError, TransactionHash]] =
    val auth = AppAuth(RegistryRedeemer.Use(owner, nonce).toData, signers = Set(ownerKey))
    client.addRaw(addressOf(owner, nonce), Entry(owner, nonce).toData, auth)

  /** Releases the entry of the used `nonce`: burns its chunk tag, and its min-ADA goes to the
    * sponsor. The address stays in its pool, so the nonce stays used.
    *
    * @return
    *   the hash of the release, [[smtt.offchain.SmttError.Absent]] when the nonce has no entry, or
    *   another [[smtt.offchain.SmttError]]; the future always completes successfully
    */
  def release(nonce: ByteString): Future[Either[SmttError, TransactionHash]] =
    val auth =
      AppAuth(RegistryRedeemer.Release(owner, nonce).toData, signers = Set(ownerKey))
    client.burnRaw(addressOf(owner, nonce), auth)

  /** Whether `nonce` of `who` is used: its address is in the pool of its interval, which stays
    * true after its entry is released.
    *
    * @return
    *   the answer, or an [[smtt.offchain.SmttError]]; the future always completes successfully
    */
  def isUsed(who: PubKeyHash, nonce: ByteString): Future[Either[SmttError, Boolean]] =
    val k = addressOf(who, nonce)
    client
      .intervalOf(k)
      .map(_.flatMap { interval =>
        interval.output.inlineDatum match
          case Some(datum) => Right(datum.to[IntervalDatum].names.asScala.contains(k))
          case None => Left(SmttError.Inconsistent(s"${interval.input} has no interval datum"))
      })

  /** The address of `nonce` of `who` in this family. */
  def addressOf(who: PubKeyHash, nonce: ByteString): ByteString =
    RegistryClient.addressOf(minter, who, nonce)

/** The addresses of the nonces, and the client of a new registry. */
object RegistryClient:
  /** The registry client of `owner` over a new `Tombstone` family whose App is the registry: the
    * registry is applied to the family's policy id by [[smtt.offchain.SmttClient.forNewFamily]],
    * which takes the other parameters.
    */
  def forNewFamily(
      provider: BlockchainProvider,
      seed: TransactionInput,
      threshold: BigInt,
      owner: PubKeyHash,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): RegistryClient =
    RegistryClient(
      SmttClient.forNewFamily(
        provider,
        seed,
        FamilyRules(threshold, Burn.Tombstone),
        contractOf,
        sponsor,
        signer,
        confirmation,
        scriptRefs
      ),
      owner
    )

  /** The registry client of `owner` over an existing family, verified first by
    * [[smtt.offchain.SmttClient.attach]]: the family of `seed` and `threshold`, `Tombstone`, whose
    * App is the registry applied to its policy id.
    *
    * @return
    *   the client, or [[smtt.offchain.SmttError.Unverified]] when the chain holds no such family,
    *   or another [[smtt.offchain.SmttError]]; the future always completes successfully
    */
  def attach(
      provider: BlockchainProvider,
      seed: TransactionInput,
      threshold: BigInt,
      owner: PubKeyHash,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): Future[Either[SmttError, RegistryClient]] =
    given ExecutionContext = provider.executionContext
    SmttClient
      .attach(
        provider,
        seed,
        FamilyRules(threshold, Burn.Tombstone),
        contractOf,
        sponsor,
        signer,
        confirmation,
        scriptRefs
      )
      .map(_.map(RegistryClient(_, owner)))

  /** The registry of the family of `minter`. */
  def contractOf(minter: PolicyId): Script.PlutusV3 =
    RegistryContract.applied(RegistryParams(minter)).script

  /** The address of `nonce` of `owner` in the family of `minter`: the hash of
    * `serialiseData((minter, owner, nonce))` (blake2b-256, 32 bytes), as the registry computes it.
    */
  def addressOf(minter: PolicyId, owner: PubKeyHash, nonce: ByteString): ByteString =
    RegistryValidator.addressOf(minter, owner, nonce)

  /** The enterprise address of `registry` on `network`. */
  def registryAddress(network: Network, registry: Script.PlutusV3): Address =
    ShelleyAddress(
      network,
      ShelleyPaymentPart.Script(registry.scriptHash),
      ShelleyDelegationPart.Null
    )
