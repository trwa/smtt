package smtt

import scala.concurrent.ExecutionContext

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.ledger.PolicyId
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.testing.kit.Party.Alice
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import scalus.utils.await
import smtt.TagFixture.{newProvider, seedInput, given}
import smtt.example.RamContract
import smtt.example.onchain.RamParams
import smtt.offchain.{AppAuth, SmttClient}
import smtt.onchain.{Burn, FamilyRules}

/** The code of the README's quick start, run on the emulator: the names it leaves to the reader
  * (`provider`, `seed`, `MyContract`, `MyParams`, `myRedeemer`, `initialDatum`) are bound to the
  * example App of the tests, and the body between the markers is the README's, so a change of the
  * client that breaks the README breaks this test.
  */
class ReadmeTest extends AnyFunSuite:

  test("the quick start of the README compiles and runs: create, add, lookup and burn") {
    val provider = newProvider()
    given ExecutionContext = provider.executionContext
    val seed = seedInput
    val (sponsor, signer) = (Alice.address, Alice.signer)
    val MyContract = RamContract
    def MyParams(policy: PolicyId) = RamParams(policy, PubKeyHash(Alice.addrKeyHash))
    val myRedeemer = ().toData
    val initialDatum = ByteString.fromString("first").toData

    // The README's quick start, from here.
    val client = SmttClient.forNewFamily(
      provider,
      seed,
      FamilyRules(threshold = 32, burn = Burn.Tombstone),
      app = policy => MyContract.applied(MyParams(policy)).script,
      sponsor = sponsor,
      signer = signer
    )
    val auth = AppAuth(redeemer = myRedeemer)
    val roberto = ByteString.fromString("Roberto")
    val run =
      for
        _ <- client.create()
        _ <- client.addKey(roberto, initialDatum, auth)
        chunk <- client.lookup(roberto)
        burned <- client.burn(roberto, auth)
      yield (chunk, burned)
    // To here.

    val (chunk, burned) = run.await()
    assert(chunk.toOption.flatten.exists(_.output.inlineDatum.contains(initialDatum)))
    assert(burned.isRight)
    assert(client.lookup(roberto).await() == Right(None))
  }
