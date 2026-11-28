package smtt

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.cardano.txbuilder.TxBuilder
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import scalus.utils.await
import smtt.ClientTest.{Interposed, auth, chunkDatum, clientOf, clientSetup, key, ok}
import smtt.TagFixture.{*, given}
import smtt.offchain.{ChunkUpdate, IntervalTree, SmttClient, SmttError, SmttOffchain}

class UpdateTest extends AnyFunSuite:
  import UpdateTest.*

  test("an update writes the chunk back at App with a new datum, and touches no interval") {
    val (provider, o, client) = clientSetup()
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val before = ok(client.lookup(key("alice")).await()).get
    val intervals = ClientTest.intervalsOf(provider, o)
    val result =
      client.update(key("alice"), auth, chunk => Right(writeBack(chunk, written))).await()
    assert(result.isRight, result)
    val after = ok(client.lookup(key("alice")).await()).get
    assert(after.input != before.input)
    assert(after.output.address == before.output.address)
    assert(after.output.value.assets == before.output.value.assets)
    // The builder raises the lovelace to the min-ADA of the longer datum.
    assert(after.output.value.coin.value >= before.output.value.coin.value)
    assert(after.output.inlineDatum.contains(written))
    assert(ClientTest.intervalsOf(provider, o) == intervals)
  }

  test("updateRaw rewrites the chunk of a raw name; update hashes the key first") {
    val (_, _, client) = clientSetup()
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val k = IntervalTree.addressOf(key("alice"))
    assert(client.updateRaw(k, auth, chunk => Right(writeBack(chunk, written))).await().isRight)
    assert(ok(client.lookup(key("alice")).await()).get.output.inlineDatum.contains(written))
  }

  test("an update that loses the race for the chunk reads it again and retries") {
    val (provider, o, _) = clientSetup()
    val setup = clientOf(provider, o)
    assert(setup.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val racing = Interposed(
      provider,
      n => if n == 1 then submitOk(provider, competing(provider, o, setup))
    )
    val seen = scala.collection.mutable.ArrayBuffer.empty[Option[Data]]
    val result = clientOf(racing, o)
      .update(
        key("alice"),
        auth,
        chunk =>
          seen += chunk.output.inlineDatum
          Right(writeBack(chunk, written))
      )
      .await()
    assert(result.isRight, result)
    assert(racing.submits.get == 2)
    assert(seen.toSeq == Seq(Some(chunkDatum), Some(theirs)))
    assert(ok(setup.lookup(key("alice")).await()).get.output.inlineDatum.contains(written))
  }

  test("an update that loses every race gives up with Conflict after three attempts") {
    val (provider, o, _) = clientSetup()
    val setup = clientOf(provider, o)
    assert(setup.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val racing = Interposed(provider, _ => submitOk(provider, competing(provider, o, setup)))
    val result = clientOf(racing, o)
      .update(key("alice"), auth, chunk => Right(writeBack(chunk, written)))
      .await()
    assert(result == Left(SmttError.Conflict(SmttClient.MaxAttempts)))
    assert(racing.submits.get == SmttClient.MaxAttempts)
  }

  test("an update the rewrite refuses for the chunk it reads is that error, and sends nothing") {
    val (provider, o, _) = clientSetup()
    val setup = clientOf(provider, o)
    assert(setup.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val counting = Interposed(provider, _ => ())
    val refusal = SmttError.Refused("not for this chunk")
    val result = clientOf(counting, o).update(key("alice"), auth, _ => Left(refusal)).await()
    assert(result == Left(refusal))
    assert(counting.submits.get == 0)
  }

  test("an update that App refuses, moving the tag away from App, is Build with App's message") {
    val (_, _, client) = clientSetup()
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val away = (chunk: Utxo) =>
      Right((b: TxBuilder) => b.output(TransactionOutput(Bob.address, chunk.output.value, written)))
    client.update(key("alice"), auth, away).await() match
      case Left(SmttError.Build(cause)) =>
        assert(cause.getMessage.contains("Ram: chunk tag not kept"))
      case other => fail(s"expected App to refuse while the update is built, got $other")
    assert(ok(client.lookup(key("alice")).await()).get.output.inlineDatum.contains(chunkDatum))
  }

  test("an update of a name never added is Absent, and of a raw name not 32 bytes InvalidAddress") {
    val (_, _, client) = clientSetup()
    val k = IntervalTree.addressOf(key("nobody"))
    val never = client.update(key("nobody"), auth, chunk => Right(writeBack(chunk, written)))
    assert(never.await() == Left(SmttError.Absent(k)))
    val short = ByteString.fromHex("00" * 31)
    val invalid = client.updateRaw(short, auth, chunk => Right(writeBack(chunk, written)))
    assert(invalid.await() == Left(SmttError.InvalidAddress(short)))
  }

object UpdateTest:
  /** The datum the updates under test write. */
  val written: Data = ByteString.fromString("written").toData

  /** The datum a competing update writes. */
  val theirs: Data = ByteString.fromString("theirs").toData

  /** The steps that write `chunk` back at its address with its value and the datum `datum`. */
  def writeBack(chunk: Utxo, datum: Data): TxBuilder => TxBuilder =
    _.output(TransactionOutput(chunk.output.address, chunk.output.value, datum))

  /** An honest update of Alice's chunk to [[theirs]], built from the chain now. */
  def competing(provider: Emulator, o: SmttOffchain, client: SmttClient): Transaction =
    val chunk = ok(client.lookup(key("alice")).await()).get
    ChunkUpdate.transaction(
      o,
      utxosOf(provider, Alice),
      chunk,
      contractOf(o).script,
      auth,
      writeBack(chunk, theirs),
      Alice.address,
      Alice.signer
    )
