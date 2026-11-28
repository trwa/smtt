package smtt.example.names

import java.nio.charset.StandardCharsets
import java.time.Instant

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try
import scala.util.control.NonFatal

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
import scalus.cardano.txbuilder.{TransactionSigner, TxBuilder}
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import smtt.example.names.onchain.*
import smtt.offchain.{AppAuth, SmttClient, SmttError}
import smtt.onchain.{Burn, FamilyRules, Names}

/** The off-chain side of the name registry: register, renew, transfer, release and resolve
  * names.
  *
  * A name is at most [[NamesClient.Width]] bytes of UTF-8, without a zero byte; its address in the
  * family is those bytes padded with zeros to the width ([[NamesClient.keyOf]]). Every operation
  * reads the time of the chain's current slot first, and each transaction is valid for at most
  * `windowMs` from then, never past the expiry it must respect.
  *
  * @param client
  *   the client of the `Recycle` family whose App is the registry, verified: from
  *   [[NamesClient.forNewFamily]] after its `create`, or from [[NamesClient.attach]] for a family
  *   that exists (an unverified client refuses every write). It adds, burns and updates the
  *   chunks, and its sponsor pays for every operation; its signer must hold the owner's key for a
  *   register, a renewal or a transfer
  * @param windowMs
  *   the longest validity of a transaction, in milliseconds
  */
class NamesClient(
    /** The client of the family: adds, burns and lookups. */
    val client: SmttClient,
    windowMs: Long = NamesClient.WindowMs
):
  private val provider: BlockchainProvider = client.provider

  private val env: CardanoInfo = client.offchain.env

  private val registry: Script.PlutusV3 = client.app

  private given ExecutionContext = provider.executionContext

  /** The enterprise address of the registry, where the chunks of the names sit. */
  val registryAddress: Address = NamesClient.registryAddress(env.network, registry)

  /** Registers `name` for `owner` until `expiry`: adds its address with the record, signed by
    * `owner`, whose key the signer of `client` must hold. A name that was released may be
    * registered again, by anyone.
    *
    * @return
    *   the hash of the add, [[smtt.offchain.SmttError.Refused]] when the name is not valid or the
    *   expiry is not in the future, [[smtt.offchain.SmttError.AddressTaken]] when the name is
    *   registered (expired or not, until someone releases it), or another
    *   [[smtt.offchain.SmttError]]; the future always completes successfully
    */
  def register(
      name: String,
      owner: PubKeyHash,
      expiry: Instant
  ): Future[Either[SmttError, TransactionHash]] =
    withKey(name) { k =>
      now.flatMap { t =>
        val until = expiry.toEpochMilli
        if until <= t then refused("the expiry is not in the future")
        else
          val auth = AppAuth(
            NamesRedeemer.Register(k).toData,
            Set(NamesClient.keyHash(owner)),
            _.validTo(validTo(t, until))
          )
          client.addRaw(k, NameRecord(owner, BigInt(until)).toData, auth)
      }
    }

  /** Moves the expiry of `name` to the later `expiry`: the owner spends its chunk and writes it
    * back with the new record, before the old expiry.
    *
    * @return
    *   the hash of the renewal, [[smtt.offchain.SmttError.Absent]] when the name is not
    *   registered, [[smtt.offchain.SmttError.Refused]] when it has expired or `expiry` is not
    *   later than its expiry, or another [[smtt.offchain.SmttError]]
    */
  def renew(name: String, expiry: Instant): Future[Either[SmttError, TransactionHash]] =
    val until = BigInt(expiry.toEpochMilli)
    rewrite(name, NamesRedeemer.Renew(until)) { record =>
      if until <= record.expiry then Left(SmttError.Refused("the new expiry is not later"))
      else Right(record.copy(expiry = until))
    }

  /** Hands `name` to `owner`: the owner spends its chunk and writes it back with the new owner and
    * the same expiry, before the expiry.
    *
    * @return
    *   the hash of the transfer, [[smtt.offchain.SmttError.Absent]] when the name is not
    *   registered, [[smtt.offchain.SmttError.Refused]] when it has expired, or another
    *   [[smtt.offchain.SmttError]]
    */
  def transfer(name: String, owner: PubKeyHash): Future[Either[SmttError, TransactionHash]] =
    rewrite(name, NamesRedeemer.Transfer(owner))(record => Right(record.copy(owner = owner)))

  /** Releases the expired `name`: anyone burns its chunk tag, the name returns to its pool, and its
    * lovelace goes to `payee`, or to the sponsor of `client`.
    *
    * @return
    *   the hash of the burn, [[smtt.offchain.SmttError.Absent]] when the name is not registered,
    *   [[smtt.offchain.SmttError.Refused]] when it has not expired yet, or another
    *   [[smtt.offchain.SmttError]]
    */
  def release(
      name: String,
      payee: Option[Address] = None
  ): Future[Either[SmttError, TransactionHash]] =
    withRecord(name) { (k, _, record) =>
      now.flatMap { t =>
        if t < record.expiry then refused("the name has not expired")
        else
          val auth = AppAuth(
            NamesRedeemer.Release(k).toData,
            extra = _.validFrom(Instant.ofEpochMilli(t))
          )
          client.burnRaw(k, auth, payee)
      }
    }

  /** The record of `name`, `None` when it is not registered. An expired name keeps its record
    * until someone releases it: compare its expiry with the time.
    *
    * @return
    *   the record, [[smtt.offchain.SmttError.Refused]] when the name is not valid, or another
    *   [[smtt.offchain.SmttError]]
    */
  def resolve(name: String): Future[Either[SmttError, Option[NameRecord]]] =
    withKey(name) { k =>
      client.lookupRaw(k).map(_.flatMap(_.fold(Right(None))(chunk => recordOf(chunk).map(Some(_)))))
    }

  /** The renewal or transfer of `name` with `redeemer`, through
    * [[smtt.offchain.SmttClient.updateRaw]]: `change` gives the new record from the one read, or
    * refuses. The owner read first signs; a retry that finds another owner or an expired name
    * stops.
    */
  private def rewrite(name: String, redeemer: NamesRedeemer)(
      change: NameRecord => Either[SmttError, NameRecord]
  ): Future[Either[SmttError, TransactionHash]] =
    withRecord(name) { (k, _, first) =>
      now.flatMap { t =>
        val auth = AppAuth(redeemer.toData, Set(NamesClient.keyHash(first.owner)))
        client.updateRaw(
          k,
          auth,
          chunk =>
            for
              record <- recordOf(chunk)
              _ <-
                if record.owner != first.owner then Left(SmttError.Refused("the owner changed"))
                else if t >= record.expiry then Left(SmttError.Refused("the name has expired"))
                else Right(())
              next <- change(record)
            yield (b: TxBuilder) =>
              b.payTo(chunk.output.address, chunk.output.value, next.toData)
                .validTo(validTo(t, record.expiry.toLong))
        )
      }
    }

  /** `run` with the chunk of `name` and its record, [[smtt.offchain.SmttError.Absent]] without one.
    */
  private def withRecord[A](name: String)(
      run: (ByteString, Utxo, NameRecord) => Future[Either[SmttError, A]]
  ): Future[Either[SmttError, A]] =
    withKey(name) { k =>
      client.lookupRaw(k).flatMap {
        case Left(e)            => Future.successful(Left(e))
        case Right(None)        => Future.successful(Left(SmttError.Absent(k)))
        case Right(Some(chunk)) =>
          recordOf(chunk) match
            case Left(e)       => Future.successful(Left(e))
            case Right(record) => run(k, chunk, record)
      }
    }

  /** `run` with the address of `name`, settled into an error value. */
  private def withKey[A](name: String)(
      run: ByteString => Future[Either[SmttError, A]]
  ): Future[Either[SmttError, A]] =
    NamesClient.keyOf(name) match
      case Left(e)  => Future.successful(Left(e))
      case Right(k) =>
        Future.delegate(run(k)).recover { case NonFatal(e) => Left(SmttError.Provider(e)) }

  /** The record of `chunk`, or [[smtt.offchain.SmttError.Inconsistent]]. */
  private def recordOf(chunk: Utxo): Either[SmttError, NameRecord] =
    chunk.output.inlineDatum.flatMap(d => Try(d.to[NameRecord]).toOption) match
      case Some(record) => Right(record)
      case None         => Left(SmttError.Inconsistent(s"${chunk.input} holds no name record"))

  /** The time of the chain's current slot, in POSIX milliseconds. */
  private def now: Future[Long] =
    provider.currentSlot.map(slot => env.slotConfig.slotToTime(slot))

  /** The upper bound of a transaction built at `t` that must end by `limit`. */
  private def validTo(t: Long, limit: Long): Instant =
    Instant.ofEpochMilli(math.min(limit, t + windowMs))

  /** A refusal before building. */
  private def refused[A](reason: String): Future[Either[SmttError, A]] =
    Future.successful(Left(SmttError.Refused(reason)))

/** The name encoding, and the client of a new registry. */
object NamesClient:
  /** The width of an address of the family in bytes: a name is at most this long. */
  val Width: Int = Names.Width.toInt

  /** The default longest validity of a transaction: ten minutes. */
  val WindowMs: Long = 10L * 60L * 1000L

  /** The address of `name`: its UTF-8 bytes padded with zeros to [[Width]]. A name that is empty,
    * longer than [[Width]] bytes or holds a zero byte (two names would share an address) is
    * refused.
    */
  def keyOf(name: String): Either[SmttError, ByteString] =
    val bytes = name.getBytes(StandardCharsets.UTF_8)
    if bytes.isEmpty || bytes.length > Width || bytes.contains(0.toByte) then
      Left(SmttError.Refused(s"a name is 1 to $Width bytes of UTF-8 without a zero byte"))
    else Right(ByteString.fromArray(bytes.padTo(Width, 0.toByte)))

  /** The client of a new `Recycle` family whose App is the registry, applied to the family's policy
    * id by [[smtt.offchain.SmttClient.forNewFamily]]; `sponsor` and `signer` serve every
    * operation. Call `client.create()` first: it creates the family and verifies it, and the
    * client writes nothing before. A second user of the family calls [[attach]] instead.
    */
  def forNewFamily(
      provider: BlockchainProvider,
      seed: TransactionInput,
      threshold: BigInt,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): NamesClient =
    val client = SmttClient.forNewFamily(
      provider,
      seed,
      FamilyRules(threshold, Burn.Recycle),
      registryOf,
      sponsor,
      signer,
      confirmation,
      scriptRefs
    )
    NamesClient(client)

  /** The client of an existing registry family, after [[smtt.offchain.SmttClient.attach]] has
    * verified that the family of `seed`, `threshold` and `Recycle` exists and names the registry
    * of its policy id.
    *
    * @return
    *   the client, or [[smtt.offchain.SmttError.Unverified]] when the chain holds no such family
    */
  def attach(
      provider: BlockchainProvider,
      seed: TransactionInput,
      threshold: BigInt,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): Future[Either[SmttError, NamesClient]] =
    given ExecutionContext = provider.executionContext
    SmttClient
      .attach(
        provider,
        seed,
        FamilyRules(threshold, Burn.Recycle),
        registryOf,
        sponsor,
        signer,
        confirmation,
        scriptRefs
      )
      .map(_.map(NamesClient(_)))

  /** The registry of the family whose policy id is `policy`. */
  def registryOf(policy: PolicyId): Script.PlutusV3 =
    NamesContract.applied(NamesParams(policy)).script

  /** The enterprise address of `registry` on `network`. */
  def registryAddress(network: Network, registry: Script.PlutusV3): Address =
    ShelleyAddress(
      network,
      ShelleyPaymentPart.Script(registry.scriptHash),
      ShelleyDelegationPart.Null
    )

  /** The ledger form of the key hash `key`. */
  def keyHash(key: PubKeyHash): AddrKeyHash = AddrKeyHash.fromByteString(key.hash)
