package smtt.example.names

import java.time.Instant

import scala.concurrent.Future

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.Address
import scalus.cardano.node.{Emulator, UtxoQuery, UtxoQueryError, UtxoSource}
import scalus.cardano.txbuilder.TransactionSigner
import scalus.testing.kit.Party.{Alice, Bob, Charles, Dave, Eve}
import scalus.uplc.builtin.ByteString
import scalus.utils.await
import smtt.AddTest.{chunk, datumOf}
import smtt.BurnTest.holds
import smtt.ClientTest.{Interposed, ok}
import smtt.TagFixture.{*, given}
import smtt.example.names.onchain.*
import smtt.offchain.{SmttClient, SmttError}

class NamesClientTest extends AnyFunSuite:
  import NameRegistryTest.{Expiry, Later, SlotMs, dave, k, owner}
  import NamesClientTest.*

  test("a name is its UTF-8 bytes padded with zeros to the width, 1 to Width bytes, no zero byte") {
    assert(NamesClient.Width == 32)
    assert(NamesClient.keyOf("ab") == Right(ByteString.fromHex("6162" + "00" * 30)))
    assert(NamesClient.keyOf("a" * 32).map(_.size) == Right(32))
    assert(NamesClient.keyOf("è" * 16).map(_.size) == Right(32))
    Seq("", "a" * 33, "è" * 17, "a\u0000b").foreach { bad =>
      assert(NamesClient.keyOf(bad).isLeft, bad)
    }
  }

  test("register writes the record at the registry, and resolve reads it") {
    val c = ClientSetup()
    val result = c.names.register("roberto", owner, expiry).await()
    assert(result.isRight, result)
    val held = ok(c.client.lookupRaw(k).await()).get
    assert(held.output.address == c.names.registryAddress)
    assert(holds(held.output, c.client.offchain, chunk(k)))
    assert(c.names.resolve("roberto").await() == Right(Some(NameRecord(owner, BigInt(Expiry)))))
    assert(c.names.resolve("nobody").await() == Right(None))
  }

  test("an invalid name is refused before anything is read or sent") {
    val c = ClientSetup()
    val refused = Left(SmttError.Refused("a name is 1 to 32 bytes of UTF-8 without a zero byte"))
    assert(c.names.register("", owner, expiry).await() == refused)
    assert(c.names.renew("a" * 33, expiry).await() == refused)
    assert(c.names.transfer("a\u0000", dave).await() == refused)
    assert(c.names.release("a" * 40).await() == refused)
    assert(c.names.resolve("").await() == refused)
  }

  test("a register whose expiry is not in the future is refused") {
    val c = ClientSetup()
    val now = Instant.ofEpochMilli(env.slotConfig.slotToTime(0))
    val result = c.names.register("roberto", owner, now).await()
    assert(result == Left(SmttError.Refused("the expiry is not in the future")))
  }

  test("a register of a registered name is AddressTaken, even once it has expired") {
    val c = ClientSetup().registered
    assert(c.names.register("roberto", dave, later).await() == Left(SmttError.AddressTaken(k)))
    c.provider.setSlot(env.slotConfig.timeToSlot(Expiry))
    val again = c.names.register("roberto", dave, later).await()
    assert(again == Left(SmttError.AddressTaken(k)))
  }

  test("a register with an expiry between two slots passes") {
    val c = ClientSetup()
    val result = c.names.register("roberto", owner, Instant.ofEpochMilli(Expiry + 1)).await()
    assert(result.isRight, result)
  }

  test("renew moves the expiry later; an expiry not later is refused") {
    val c = ClientSetup().registered
    assert(
      c.names.renew("roberto", expiry).await() == Left(
        SmttError.Refused("the new expiry is not later")
      )
    )
    val result = c.names.renew("roberto", later).await()
    assert(result.isRight, result)
    assert(c.names.resolve("roberto").await() == Right(Some(NameRecord(owner, BigInt(Later)))))
  }

  test("transfer hands the name over, and the new owner renews it") {
    val c = ClientSetup().registered
    assert(c.names.transfer("roberto", dave).await().isRight)
    assert(c.names.resolve("roberto").await() == Right(Some(NameRecord(dave, BigInt(Expiry)))))
    assert(c.names.renew("roberto", later).await().isRight)
    assert(c.names.resolve("roberto").await() == Right(Some(NameRecord(dave, BigInt(Later)))))
  }

  test("renew, transfer and release of a name never registered are Absent") {
    val c = ClientSetup()
    assert(c.names.renew("roberto", later).await() == Left(SmttError.Absent(k)))
    assert(c.names.transfer("roberto", dave).await() == Left(SmttError.Absent(k)))
    assert(c.names.release("roberto").await() == Left(SmttError.Absent(k)))
  }

  test("a release before the expiry is refused by the client, and by the registry") {
    val c = ClientSetup().registered
    val result = c.names.release("roberto").await()
    assert(result == Left(SmttError.Refused("the name has not expired")))
    c.provider.setSlot(env.slotConfig.timeToSlot(Expiry) - 1)
    val tx = c.chain.releaseTx(
      NameRegistryTest.honestRelease.copy(validFrom = Some(Instant.ofEpochMilli(Expiry - SlotMs)))
    )
    submitFails(c.provider, tx, "Names: not expired")
  }

  test("after the expiry renew and transfer are refused, and anyone releases the name") {
    val c = ClientSetup().registered
    c.provider.setSlot(env.slotConfig.timeToSlot(Expiry))
    val expired = Left(SmttError.Refused("the name has expired"))
    assert(c.names.renew("roberto", later).await() == expired)
    assert(c.names.transfer("roberto", dave).await() == expired)
    val result = c.byAlice.release("roberto").await()
    assert(result.isRight, result)
    assert(c.names.resolve("roberto").await() == Right(None))
    assert(!datumOf(ok(c.client.intervalOf(k).await())).names.asScala.contains(k))
  }

  test("a released name is registered again by another key") {
    val c = ClientSetup().registered
    c.provider.setSlot(env.slotConfig.timeToSlot(Expiry))
    assert(c.byAlice.release("roberto").await().isRight)
    val result = c.byAlice.register("roberto", dave, later).await()
    assert(result.isRight, result)
    assert(c.names.resolve("roberto").await() == Right(Some(NameRecord(dave, BigInt(Later)))))
  }

  test("a release pays the chunk's lovelace to the payee it names") {
    val c = ClientSetup().registered
    val coin = ok(c.client.lookupRaw(k).await()).get.output.value.coin
    c.provider.setSlot(env.slotConfig.timeToSlot(Expiry))
    assert(c.byAlice.release("roberto", Some(Eve.address)).await().isRight)
    assert(utxosAt(c.provider, Eve.address).values.exists(_.value.coin == coin))
  }

  test("a transaction is valid for at most the window from the current slot") {
    val c = ClientSetup()
    val short = NamesClient(c.client, windowMs = SlotMs * 10)
    val slot = c.provider.currentSlotSync
    val hash = ok(short.register("roberto", owner, expiry).await())
    val tx = c.provider.getTransaction(hash).get
    assert(tx.body.value.ttl.contains(slot + 10L))
  }

  test("a renewal the sponsor cannot pay for is a Build error, sent nowhere") {
    val c = ClientSetup().registered
    val broke = NamesClient(c.clientOf(Eve.address, c.signer))
    broke.renew("roberto", later).await() match
      case Left(SmttError.Build(_)) => ()
      case other                    => fail(s"expected Build, got $other")
  }

  test("a renewal the signer cannot sign for the owner is a Submit error") {
    val c = ClientSetup().registered
    val bobOnly = NamesClient(c.clientOf(Bob.address, Bob.signer))
    bobOnly.renew("roberto", later).await() match
      case Left(SmttError.Submit(_)) => ()
      case other                     => fail(s"expected Submit, got $other")
  }

  test("a renewal whose sponsor the provider cannot read is a Query error") {
    val c = ClientSetup().registered
    val down = UtxoQueryError.NetworkError("down for the test")
    val failing = Interposed(
      c.provider,
      _ => (),
      query = {
        case UtxoQuery.Simple(_: UtxoSource.FromAddress, _, _, _, _) =>
          Some(Future.successful(Left(down)))
        case _ => None
      }
    )
    val client =
      verified(SmttClient(failing, c.client.offchain, c.client.app, Bob.address, c.signer))
    NamesClient(client).renew("roberto", later).await() match
      case Left(SmttError.Query(error)) => assert(error == down)
      case other                        => fail(s"expected Query, got $other")
  }

  test("a transfer that loses its chunk to a renewal reads it again and goes through") {
    val c = ClientSetup().registered
    val racing = Interposed(
      c.provider,
      n => if n == 1 then submitOk(c.provider, c.chain.rewriteTx(NameRegistryTest.honestRenew))
    )
    val client =
      verified(SmttClient(racing, c.client.offchain, c.client.app, Bob.address, c.signer))
    val result = NamesClient(client).transfer("roberto", dave).await()
    assert(result.isRight, result)
    assert(racing.submits.get == 2)
    assert(c.names.resolve("roberto").await() == Right(Some(NameRecord(dave, BigInt(Later)))))
  }

  test("a renewal whose retry finds the name transferred stops, sending nothing more") {
    val c = ClientSetup().registered
    val racing = Interposed(
      c.provider,
      n => if n == 1 then submitOk(c.provider, c.chain.rewriteTx(NameRegistryTest.honestTransfer))
    )
    val client =
      verified(SmttClient(racing, c.client.offchain, c.client.app, Bob.address, c.signer))
    val result = NamesClient(client).renew("roberto", later).await()
    assert(result == Left(SmttError.Refused("the owner changed")))
    assert(racing.submits.get == 1)
  }

  test("a provider that throws is an error value, never thrown") {
    val c = ClientSetup()
    val boom = RuntimeException("boom for the test")
    val failing = Interposed(c.provider, _ => (), query = _ => Some(Future.failed(boom)))
    val client = SmttClient(failing, c.client.offchain, c.client.app, Bob.address, c.signer)
    NamesClient(client).resolve("roberto").await() match
      case Left(SmttError.Provider(cause)) => assert(cause eq boom)
      case other                           => fail(s"expected Provider, got $other")
  }

  test("a chunk without an inline record, which only a forged ledger has, is Inconsistent") {
    val f = NameRegistryTest.Forged()
    val o = offchain(params(burn = smtt.onchain.Burn.Recycle), costing)
    val script = NamesContract.applied(NamesParams(o.policyId)).withErrorTraces.script
    val names = NamesClient(SmttClient(f.provider, o, script, Bob.address, Bob.signer))
    names.resolve("roberto").await() match
      case Left(SmttError.Inconsistent(_)) => ()
      case other                           => fail(s"expected Inconsistent, got $other")
    names.release("roberto").await() match
      case Left(SmttError.Inconsistent(_)) => ()
      case other                           => fail(s"expected Inconsistent, got $other")
  }

  test("forNewFamily: the registry of the family's policy id, end to end") {
    val provider = newProvider()
    val names =
      NamesClient.forNewFamily(provider, seedInput, BigInt(4), Alice.address, aliceAndCharles)
    val o = names.client.offchain
    assert(o.params.rules == smtt.onchain.FamilyRules(BigInt(4), smtt.onchain.Burn.Recycle))
    assert(names.client.app == NamesContract.applied(NamesParams(o.policyId)).script)
    assert(names.client.create().await().isRight)
    val result = names.register("roberto", owner, expiry).await()
    assert(result.isRight, result)
    assert(names.resolve("roberto").await() == Right(Some(NameRecord(owner, BigInt(Expiry)))))
  }

  test("attach: a verified family is usable; another threshold is not the family") {
    val provider = newProvider()
    val created =
      NamesClient.forNewFamily(provider, seedInput, BigInt(4), Alice.address, aliceAndCharles)
    assert(created.client.create().await().isRight)
    val attached = ok(
      NamesClient.attach(provider, seedInput, BigInt(4), Alice.address, aliceAndCharles).await()
    )
    assert(attached.register("roberto", owner, expiry).await().isRight)
    assert(created.resolve("roberto").await() == Right(Some(NameRecord(owner, BigInt(Expiry)))))
    NamesClient.attach(provider, seedInput, BigInt(5), Alice.address, aliceAndCharles).await() match
      case Left(SmttError.Unverified(_)) => ()
      case other                         => fail(s"expected Unverified, got $other")
  }

object NamesClientTest:
  /** [[NameRegistryTest.Expiry]] as an instant. */
  val expiry: Instant = Instant.ofEpochMilli(NameRegistryTest.Expiry)

  /** [[NameRegistryTest.Later]] as an instant. */
  val later: Instant = Instant.ofEpochMilli(NameRegistryTest.Later)

  /** The keys of Alice and Charles. */
  val aliceAndCharles: TransactionSigner =
    new TransactionSigner(Set(Alice.account.paymentKeyPair, Charles.account.paymentKeyPair))

  /** `client` once it has verified its family on the chain, as [[smtt.offchain.SmttClient.attach]]
    * does; the tests build the family with the traced scripts, so they verify the client they
    * built over them.
    */
  def verified(client: SmttClient): SmttClient =
    ok(client.verify().await())
    client

  /** The family of [[NameRegistryTest.Setup]], with Bob's names client (his signer holds the keys
    * of Charles and Dave) and Alice's, who holds no owner's key.
    */
  case class ClientSetup():
    /** The family. */
    val chain: NameRegistryTest.Setup = NameRegistryTest.Setup()

    /** The emulator. */
    val provider: Emulator = chain.provider

    /** The keys of Bob, Charles and Dave. */
    val signer: TransactionSigner = chain.signer

    /** Bob's client of the family, verified on the chain. */
    val client: SmttClient = verified(chain.client)

    /** Bob's names client. */
    val names: NamesClient = NamesClient(client)

    /** Alice's names client, whose signer holds her key and Dave's. */
    val byAlice: NamesClient =
      val keys = new TransactionSigner(
        Set(Alice.account.paymentKeyPair, Dave.account.paymentKeyPair)
      )
      NamesClient(clientOf(Alice.address, keys))

    /** A client of the family sponsored by `sponsor`, signed by `keys`. */
    def clientOf(sponsor: Address, keys: TransactionSigner): SmttClient =
      verified(SmttClient(provider, client.offchain, client.app, sponsor, keys))

    /** This setup after Bob registers "roberto" for Charles until [[NameRegistryTest.Expiry]]. */
    def registered: ClientSetup =
      val result = names.register("roberto", NameRegistryTest.owner, expiry).await()
      assert(result.isRight, result)
      this
