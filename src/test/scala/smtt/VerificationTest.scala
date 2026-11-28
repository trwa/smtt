package smtt

import scala.concurrent.Future

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.ledger.*
import scalus.cardano.node.{Emulator, UtxoQuery, UtxoQueryError, UtxoSource}
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.TxBuilder
import scalus.testing.kit.Party.Alice
import scalus.uplc.builtin.Data.toData
import scalus.utils.await
import smtt.ClientTest.{Interposed, auth, chunkDatum, key, ok}
import smtt.TagFixture.{*, given}
import smtt.example.RamContract
import smtt.example.onchain.RamParams
import smtt.offchain.{IntervalTree, SmttClient, SmttError, SmttOffchain, Verification}
import smtt.onchain.{Burn, FamilyRules, IntervalDatum}

/** The trust boundary: a client uses a family only once its root interval names Minter applied to
  * Index and the expected App, with the parameters in range.
  */
class VerificationTest extends AnyFunSuite:
  import VerificationTest.*

  test("create verifies the new family, and attach accepts it and adds through it") {
    val provider = newProvider()
    assert(fresh(provider).create().await().isRight)
    val attached = ok(attach(provider).await())
    assert(attached.offchain.policyId == release.policyId)
    assert(attached.addKey(key("alice"), chunkDatum, auth).await().isRight)
    assert(ok(attached.lookup(key("alice")).await()).isDefined)
  }

  test("attach refuses a family whose Init wrote another tag policy than Minter applied to Index") {
    val provider = newProvider()
    val datum = IntervalDatum(OnchainList.Nil, v(release).scriptHash, InitTest.foreignPolicy)
    submitOk(provider, handInit(provider, datum))
    assert(unverified(attach(provider)).exists(_.contains("is not Minter applied to Index")))
  }

  test("attach refuses a family whose Init named another contract than App") {
    val provider = newProvider()
    val datum = IntervalDatum(OnchainList.Nil, InitTest.someContract, release.policyId)
    submitOk(provider, handInit(provider, datum))
    assert(unverified(attach(provider)).exists(_.contains("is not App")))
  }

  test("the honest Init built by hand verifies, so each refusal differs in one change") {
    val provider = newProvider()
    submitOk(provider, handInit(provider, honestDatum))
    assert(attach(provider).await().isRight)
  }

  test("attach refuses a family that was never created") {
    assert(unverified(attach(newProvider())).exists(_.contains("never created")))
  }

  test("attach with another burn mode or threshold than the family's finds no family") {
    val provider = newProvider()
    submitOk(provider, handInit(provider, honestDatum))
    assert(unverified(attach(provider, burn = Burn.Recycle)).exists(_.contains("never created")))
    assert(unverified(attach(provider, threshold = 8)).exists(_.contains("never created")))
  }

  test("attach refuses a threshold out of range") {
    Seq(BigInt(3), SmttOffchain.maxThreshold + 1).foreach { t =>
      assert(
        unverified(attach(newProvider(), threshold = t)).exists(_.contains(s"threshold $t outside"))
      )
    }
  }

  test("create reports Unverified when the root interval cannot be read back") {
    val provider = newProvider()
    val created = fresh(hiding(provider)).create().await()
    assert(
      created.left.toOption
        .collect { case SmttError.Unverified(r) => r }
        .exists(
          _.contains("never created")
        ),
      created
    )
  }

  test("a client refuses addKey, addRaw, burn, burnRaw, update and updateRaw until it verified") {
    val provider = newProvider()
    val client = fresh(provider)
    val k = IntervalTree.addressOf(key("alice"))
    val never: Utxo => Either[SmttError, TxBuilder => TxBuilder] = _ => Right(identity)
    val refused = Seq(
      client.addKey(key("alice"), chunkDatum, auth),
      client.addRaw(k, chunkDatum, auth),
      client.burn(key("alice"), auth),
      client.burnRaw(k, auth),
      client.update(key("alice"), auth, never),
      client.updateRaw(k, auth, never)
    ).map(_.await())
    assert(refused.forall(_ == Left(SmttError.Unverified(SmttClient.NotVerified))), refused)
    assert(client.create().await().isRight)
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
  }

  test("a client over an existing family adds once verify succeeds, never before") {
    val provider = newProvider()
    assert(fresh(provider).create().await().isRight)
    val client = fresh(provider)
    val before = client.addKey(key("alice"), chunkDatum, auth).await()
    assert(before == Left(SmttError.Unverified(SmttClient.NotVerified)))
    assert(client.verify().await() == Right(()))
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
  }

  test("a client whose create did not verify keeps refusing to add") {
    val provider = newProvider()
    val hidden = hiding(provider)
    val client = fresh(hidden)
    client.create().await() match
      case Left(SmttError.Unverified(_)) => ()
      case other                         => fail(s"expected Unverified, got $other")
    val result = client.addKey(key("alice"), chunkDatum, auth).await()
    assert(result == Left(SmttError.Unverified(SmttClient.NotVerified)))
  }

  test(
    "check refuses a root interval away from Index, without two boundaries, or without a datum"
  ) {
    val provider = newProvider()
    submitOk(provider, handInit(provider, honestDatum))
    val root = Utxo(utxosAt(provider, release.intervalAddress(None)).head)
    val contract = v(release)
    assert(Verification.check(release, contract, Some(root)) == Right(()))
    def moved(out: TransactionOutput) = Some(Utxo(root.input, out))
    val out = root.output
    val atAlice = Output(Alice.address, out.value, out.inlineDatum.get)
    assert(
      Verification.check(release, contract, moved(atAlice)).left.exists(_.contains("not at Index"))
    )
    val one = Value.asset(release.indexId, InitTest.rootTokens.head._1, 1L, out.value.coin)
    val single = Output(out.address, one, out.inlineDatum.get)
    assert(
      Verification.check(release, contract, moved(single)).left.exists(_.contains("two boundaries"))
    )
    val bare = Output(out.address, out.value)
    assert(
      Verification
        .check(release, contract, moved(bare))
        .left
        .exists(_.contains("no interval datum"))
    )
  }

object VerificationTest:
  /** The release scripts of the test family: Tombstone, threshold 4, seeded by Alice. */
  val release: SmttOffchain = SmttOffchain(env, noEval, params(Burn.Tombstone))

  /** The admin of App. */
  val admin: PubKeyHash = PubKeyHash(Alice.addrKeyHash)

  /** The release App of the family of `o`. */
  def v(o: SmttOffchain): Script.PlutusV3 = RamContract.applied(RamParams(o.policyId, admin)).script

  /** The datum of an honest Init of [[release]]. */
  val honestDatum: IntervalDatum =
    IntervalDatum(OnchainList.Nil, v(release).scriptHash, release.policyId)

  /** The client of the family [[release]] describes, before its Init. */
  def fresh(provider: scalus.cardano.node.BlockchainProvider): SmttClient =
    SmttClient.forNewFamily(
      provider,
      seedInput,
      FamilyRules(4, Burn.Tombstone),
      policy => RamContract.applied(RamParams(policy, admin)).script,
      Alice.address,
      Alice.signer
    )

  /** Attaches to the family of `burn` and `threshold` seeded by Alice. */
  def attach(
      provider: Emulator,
      burn: Burn = Burn.Tombstone,
      threshold: BigInt = 4
  ): Future[Either[SmttError, SmttClient]] =
    SmttClient.attach(
      provider,
      seedInput,
      FamilyRules(threshold, burn),
      policy => RamContract.applied(RamParams(policy, admin)).script,
      Alice.address,
      Alice.signer
    )

  /** The reason of the [[SmttError.Unverified]] `result` ends in, or none. */
  def unverified(result: Future[Either[SmttError, SmttClient]]): Option[String] =
    result.await().left.toOption.collect { case SmttError.Unverified(reason) => reason }

  /** `provider`, but answering every query for an asset of Index with nothing. */
  def hiding(provider: Emulator): Interposed = Interposed(
    provider,
    _ => (),
    query = {
      case UtxoQuery.Simple(source @ UtxoSource.FromAsset(policy, _), _, _, _, _)
          if policy == release.indexId =>
        Some(Future.successful(Left(UtxoQueryError.NotFound(source))))
      case _ => None
    }
  )

  /** An Init of [[release]] under Index, built by hand with the interval datum `datum`. */
  def handInit(provider: Emulator, datum: IntervalDatum): Transaction =
    val shape = InitTest.honest(release).copy(datum = Some(datum.toData))
    InitTest.initTx(provider, release, shape)
