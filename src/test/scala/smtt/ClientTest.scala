package smtt

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.annotation.tailrec
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.StakeAddress
import scalus.cardano.ledger.*
import scalus.cardano.node.{
  BlockchainProvider,
  Emulator,
  NodeSubmitError,
  SubmitError,
  TransactionStatus,
  UtxoQuery,
  UtxoQueryError,
  UtxoSource
}
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.TransactionSigner
import scalus.testing.kit.Party.{Alice, Bob, Charles}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import scalus.utils.await
import smtt.AddTest.{addr, bobContract, chunk, contractAddress, datumOf, intervalOf}
import smtt.BurnTest.{holds, lovelaceOf}
import smtt.TagFixture.{*, given}
import smtt.example.RamContract
import smtt.example.onchain.RamParams
import smtt.offchain.emulator.EmulatorAccounts
import smtt.offchain.{AppAuth, IntervalTree, SmttClient, SmttError, SmttOffchain, StakeAccounts}
import smtt.onchain.{Burn, FamilyRules, IndexParams, Names}

class ClientTest extends AnyFunSuite:
  import ClientTest.*

  test("forNewFamily builds App from the family's policy id: create, add, lookup and burn") {
    val provider = newProvider()
    val admin = PubKeyHash(Alice.addrKeyHash)
    val client = SmttClient.forNewFamily(
      provider,
      seedInput,
      rules = FamilyRules(4, Burn.Tombstone),
      app = policy => RamContract.applied(RamParams(policy, admin)).script,
      sponsor = Alice.address,
      signer = Alice.signer
    )
    assert(client.offchain.params == IndexParams.of(seedInput, FamilyRules(4, Burn.Tombstone)))
    assert(
      client.app == RamContract.applied(RamParams(client.offchain.policyId, admin)).script
    )
    assert(client.create().await().isRight)
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val chunkUtxo = ok(client.lookup(key("alice")).await()).get
    assert(chunkUtxo.output.inlineDatum.contains(chunkDatum))
    assert(client.burn(key("alice"), auth).await().isRight)
    assert(client.lookup(key("alice")).await() == Right(None))
  }

  test("addKey then lookup finds the chunk at App with its datum") {
    val (provider, o, client) = clientSetup()
    val k = IntervalTree.addressOf(key("alice"))
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val found = ok(client.lookup(key("alice")).await()).get
    assert(found.output.address == contractAddress(contractOf(o).script))
    assert(found.output.inlineDatum.contains(chunkDatum))
    assert(holds(found.output, o, chunk(k)))
    assert(datumOf(intervalOf(provider, o)).names.asScala == Seq(k))
  }

  test("lookup of a key never added is None, also in a tree three levels deep") {
    val (provider, o, client) = clientSetup()
    val added = addUntilDeep(client, provider, o, depth = 3)
    assert(depthOf(provider, o) >= 3)
    added.foreach(key => assert(ok(client.lookup(key).await()).isDefined))
    (0 until 20).map(i => key(s"absent-$i")).foreach { key =>
      assert(client.lookup(key).await() == Right(None))
      val k = IntervalTree.addressOf(key)
      val interval = ok(client.intervalOf(k).await())
      val (lo, hi) = IntervalTree
        .boundsOf(o.indexId, interval)
        .getOrElse(
          fail(s"${interval.input} is not an interval")
        )
      assert(lo <= IntervalTree.numberOf(k) && IntervalTree.numberOf(k) <= hi)
    }
  }

  test("addKey of a key already added returns AddressTaken, not a script failure") {
    val (_, _, client) = clientSetup()
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val again = client.addKey(key("alice"), chunkDatum, auth).await()
    assert(again == Left(SmttError.AddressTaken(IntervalTree.addressOf(key("alice")))))
  }

  test("two adds built from one interval snapshot: the ledger refuses the second as spent") {
    val (provider, o, _) = clientSetup()
    val snapshot = intervalOf(provider, o)
    val utxos = utxosOf(provider, Alice)
    def addOf(n: Int) = o.add(
      utxos,
      snapshot,
      addr(n),
      contractOf(o).script,
      chunkDatum,
      ().toData,
      Alice.address,
      Alice.signer
    )
    val (first, second) = (addOf(5), addOf(9))
    submitOk(provider, first)
    provider.submit(second).await() match
      case Left(e: NodeSubmitError.UtxoNotAvailable) => assert(e.rule == "UtxoNotAvailable")
      case other => fail(s"expected the second add refused as spent, got $other")
  }

  test("addKey that loses the race for the interval reads it again and retries") {
    val (provider, o, _) = clientSetup()
    val racing = Interposed(
      provider,
      n => if n == 1 then submitOk(provider, AddTest.honestAdd(provider, o, addr(7)))
    )
    val client = clientOf(racing, o)
    val result = client.addKey(key("alice"), chunkDatum, auth).await()
    assert(result.isRight, result)
    assert(racing.submits.get == 2)
    val pool = datumOf(intervalOf(provider, o)).names.asScala
    assert(pool.toSet == Set(addr(7), IntervalTree.addressOf(key("alice"))))
  }

  test("addKey that loses every race gives up with Conflict after three attempts") {
    val (provider, o, _) = clientSetup()
    val racing = Interposed(
      provider,
      n => submitOk(provider, AddTest.honestAdd(provider, o, addr(100 + n)))
    )
    val result = clientOf(racing, o).addKey(key("alice"), chunkDatum, auth).await()
    assert(result == Left(SmttError.Conflict(SmttClient.MaxAttempts)))
    assert(racing.submits.get == SmttClient.MaxAttempts)
    assert(datumOf(intervalOf(provider, o)).names.size == SmttClient.MaxAttempts)
  }

  test(
    "the bound of the attempts is the caller's: with two, a client that loses gives up at two"
  ) {
    val (provider, o, _) = clientSetup()
    val racing = Interposed(
      provider,
      n => submitOk(provider, AddTest.honestAdd(provider, o, addr(100 + n)))
    )
    val client =
      SmttClient(
        racing,
        o,
        contractOf(o).script,
        Alice.address,
        Alice.signer,
        maxAttempts = 2,
        verified = true
      )
    val result = client.addKey(key("alice"), chunkDatum, auth).await()
    assert(result == Left(SmttError.Conflict(2)))
    assert(racing.submits.get == 2)
  }

  test("a refusal for another reason than a spent input is returned at once, not retried") {
    val (provider, o, _) = clientSetup()
    val refusing = Interposed(
      provider,
      _ => (),
      _ => Some(NodeSubmitError.ValueNotConserved("refused for the test"))
    )
    val result = clientOf(refusing, o).addKey(key("alice"), chunkDatum, auth).await()
    assert(result == Left(SmttError.Submit("refused for the test")))
    assert(refusing.submits.get == 1)
  }

  test("an add into a full interval splits it, again while the half of k is still full") {
    val (provider, o, client) = clientSetup()
    val step = BigInt(2).pow(251)
    (1 to 4).foreach(i => assert(client.addRaw(at(step * i), chunkDatum, auth).await().isRight))
    val before = intervalsOf(provider, o).size
    assert(client.addRaw(at(step * 5), chunkDatum, auth).await().isRight)
    assert(intervalsOf(provider, o).size == before + 3)
    val home = ok(client.intervalOf(at(step * 5)).await())
    assert(IntervalTree.boundsOf(o.indexId, home).contains((step * 4, step * 8 - 1)))
    assert(datumOf(home).names.asScala == Seq(at(step * 4), at(step * 5)))
  }

  test("burn releases the chunk, after which the key is absent and still taken") {
    val (provider, o, client) = clientSetup()
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val held = ok(client.lookup(key("alice")).await()).get
    val before = lovelaceOf(utxosOf(provider, Bob))
    assert(client.burn(key("alice"), auth, payee = Some(Bob.address)).await().isRight)
    assert(lovelaceOf(utxosOf(provider, Bob)) == before + held.output.value.coin.value)
    assert(client.lookup(key("alice")).await() == Right(None))
    val k = IntervalTree.addressOf(key("alice"))
    assert(client.burn(key("alice"), auth).await() == Left(SmttError.Absent(k)))
    assert(client.addKey(key("alice"), chunkDatum, auth).await() == Left(SmttError.AddressTaken(k)))
    assert(provider.utxos.values.forall(!holds(_, o, chunk(k))))
  }

  test("in a Recycle family the client burns a key, finding its interval, and adds it again") {
    val (provider, o, client) = clientSetup(burn = Burn.Recycle)
    val k = IntervalTree.addressOf(key("alice"))
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    assert(client.burn(key("alice"), auth).await().isRight)
    assert(client.lookup(key("alice")).await() == Right(None))
    assert(provider.utxos.values.forall(!holds(_, o, chunk(k))))
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    assert(ok(client.lookup(key("alice")).await()).isDefined)
  }

  test("App's signers come apart from the sponsor: Bob, App's admin, authorizes Alice's adds") {
    val (provider, o, _) = createSetup(burn = Burn.Tombstone)
    val bobV = bobContract(o)
    submitOk(provider, o.create(utxosOf(provider, Alice), bobV, None, Alice.address, Alice.signer))
    val both = new TransactionSigner(
      Set(Alice.account.paymentKeyPair, Bob.account.paymentKeyPair)
    )
    val client = SmttClient(provider, o, bobV, Alice.address, both, verified = true)
    client.addKey(key("alice"), chunkDatum, auth).await() match
      case Left(SmttError.Build(cause)) =>
        assert(cause.getMessage.contains("Ram: admin did not sign"))
      case other => fail(s"expected App to refuse while the add is built, got $other")
    val bob = AppAuth(().toData, Set(AddrKeyHash.fromByteString(Bob.addrKeyHash)))
    assert(client.addKey(key("alice"), chunkDatum, bob).await().isRight)
    assert(ok(client.lookup(key("alice")).await()).isDefined)
  }

  test("the extra steps of a AppAuth go into the add and the burn: each pays Bob 7 ADA") {
    val (provider, _, client) = clientSetup()
    val tip = AppAuth(().toData, extra = _.payTo(Bob.address, Value.ada(7)))
    val before = lovelaceOf(utxosOf(provider, Bob))
    assert(client.addKey(key("alice"), chunkDatum, tip).await().isRight)
    assert(lovelaceOf(utxosOf(provider, Bob)) == before + 7_000_000L)
    assert(client.burn(key("alice"), tip).await().isRight)
    assert(lovelaceOf(utxosOf(provider, Bob)) == before + 14_000_000L)
  }

  test("the client creates the family and registers App, and an add follows") {
    val (provider, o, _) = createSetup()
    val client = clientOf(provider, o)
    assert(client.create(None).await().isRight)
    val account = o.appAccount(contractOf(o).script)
    assert(StakeAccounts(provider).rewardsOf(account).await() == Right(Some(Coin.zero)))
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    client.create(None).await() match
      case Left(SmttError.Build(_)) => ()
      case other => fail(s"expected the spent seed to stop a second create, got $other")
  }

  test("over a provider that cannot read stake accounts, the client registers App and adds") {
    val (provider, o, _) = createSetup(burn = Burn.Tombstone)
    val opaque = clientOf(StakeAccountsTest.Opaque(provider), o)
    assert(opaque.create(None).await().isRight)
    val account = o.appAccount(contractOf(o).script)
    assert(StakeAccounts(provider).rewardsOf(account).await() == Right(Some(Coin.zero)))
    assert(opaque.addKey(key("alice"), chunkDatum, auth).await().isRight)
    assert(opaque.burn(key("alice"), auth).await().isRight)
  }

  test("the client confirms with Scalus's 60 polls of 1 s, or with the bounds its caller sets") {
    val (provider, o, _) = clientSetup()
    val plain = Interposed(provider, _ => ())
    assert(clientOf(plain, o).addKey(key("alice"), chunkDatum, auth).await().isRight)
    assert(plain.polls.asScala.toSeq == Seq((60, 1000L)))
    val patient = Interposed(provider, _ => ())
    val client = SmttClient(
      patient,
      o,
      contractOf(o).script,
      Alice.address,
      Alice.signer,
      SmttClient.Confirmation(attempts = 300, delayMs = 2000L),
      verified = true
    )
    assert(client.addKey(key("bob"), chunkDatum, auth).await().isRight)
    assert(patient.polls.asScala.toSeq == Seq((300, 2000L)))
  }

  test("the client never spends a sponsor UTxO that carries a reference script, not even short") {
    def withSponsorCoin(lovelace: Long) =
      val o = offchain(params(burn = Burn.Tombstone), costing)
      val coin = Input(genesisHash, 4) -> Output(Charles.address, Value.lovelace(lovelace))
      val deployed = Input(genesisHash, 5) ->
        Output(Charles.address, Value.ada(100), None, Some(ScriptRef(bobContract(o))))
      val ready = newProvider(Map(coin, deployed))
      val _ = created(ready, o)
      val both = new TransactionSigner(
        Set(Charles.account.paymentKeyPair, Alice.account.paymentKeyPair)
      )
      val client =
        SmttClient(ready, o, contractOf(o).script, Charles.address, both, verified = true)
      val admin = AppAuth(().toData, Set(AddrKeyHash.fromByteString(Alice.addrKeyHash)))
      (client.addKey(key("charles"), chunkDatum, admin).await(), ready, deployed._1)
    def untouched(provider: Emulator, deployed: TransactionInput): Unit =
      assert(provider.utxos.contains(deployed))
      provider.appliedTxLog.map(_.tx.body.value).foreach { body =>
        assert(!body.inputs.toSet.contains(deployed))
        assert(!body.collateralInputs.toSet.contains(deployed))
      }
    val (paid, rich, richRef) = withSponsorCoin(20_000_000L)
    assert(paid.isRight, paid)
    untouched(rich, richRef)
    val (short, poor, poorRef) = withSponsorCoin(1_000_000L)
    short match
      case Left(SmttError.Build(_)) => ()
      case other => fail(s"expected the short sponsor to be a Build error: $other")
    untouched(poor, poorRef)
  }

  test("a raw name that is not 32 bytes is InvalidAddress, before any query") {
    val (provider, o, _) = clientSetup()
    val counting = Interposed(provider, _ => ())
    val client = clientOf(counting, o)
    val short = ByteString.fromHex("05" * 31)
    val invalid = Left(SmttError.InvalidAddress(short))
    assert(client.addRaw(short, chunkDatum, auth).await() == invalid)
    assert(client.lookupRaw(short).await() == invalid)
    assert(client.burnRaw(short, auth).await() == invalid)
    assert(client.intervalOf(short).await() == invalid)
    assert(counting.queries.get == 0)
  }

  test("a query the provider answers with an error is Query, with that error") {
    val (provider, o, _) = clientSetup()
    val down = UtxoQueryError.NetworkError("down for the test")
    val byAsset = Interposed(
      provider,
      _ => (),
      query = {
        case UtxoQuery.Simple(_: UtxoSource.FromAsset, _, _, _, _) =>
          Some(Future.successful(Left(down)))
        case _ => None
      }
    )
    val client = clientOf(byAsset, o)
    assert(client.lookup(key("alice")).await() == Left(SmttError.Query(down)))
    assert(client.addKey(key("alice"), chunkDatum, auth).await() == Left(SmttError.Query(down)))
    assert(client.burn(key("alice"), auth).await() == Left(SmttError.Query(down)))
    val bySponsor = Interposed(
      provider,
      _ => (),
      query = {
        case UtxoQuery.Simple(_: UtxoSource.FromAddress, _, _, _, _) =>
          Some(Future.successful(Left(down)))
        case _ => None
      }
    )
    val result = clientOf(bySponsor, o).addKey(key("alice"), chunkDatum, auth).await()
    assert(result == Left(SmttError.Query(down)))
    assert(bySponsor.submits.get == 0)
  }

  test("a provider future that fails is Provider, with the original exception") {
    val (provider, o, _) = clientSetup()
    val boom = RuntimeException("boom for the test")
    val failing = Interposed(provider, _ => (), query = _ => Some(Future.failed(boom)))
    val client = clientOf(failing, o)
    client.lookup(key("alice")).await() match
      case Left(SmttError.Provider(cause)) => assert(cause eq boom)
      case other                           => fail(s"expected Provider(boom), got $other")
    client.addKey(key("alice"), chunkDatum, auth).await() match
      case Left(SmttError.Provider(cause)) => assert(cause eq boom)
      case other                           => fail(s"expected Provider(boom), got $other")
  }

  test("UTxOs that form no tree are Inconsistent: a name held twice, no root, no datum") {
    val (provider, o, client) = clientSetup()
    assert(client.addKey(key("alice"), chunkDatum, auth).await().isRight)
    val held = ok(client.lookup(key("alice")).await()).get
    val twice = Interposed(
      provider,
      _ => (),
      query = {
        case UtxoQuery.Simple(_: UtxoSource.FromAsset, _, _, _, _) =>
          val copy = Input(held.input.transactionId, held.input.index + 1) -> held.output
          Some(Future.successful(Right(Map(held.input -> held.output, copy))))
        case _ => None
      }
    )
    clientOf(twice, o).lookup(key("alice")).await() match
      case Left(SmttError.Inconsistent(message)) => assert(message.contains("2 UTxOs hold"))
      case other                                 => fail(s"expected Inconsistent, got $other")
    val noRoot = Interposed(
      provider,
      _ => (),
      query = {
        case UtxoQuery.Simple(_: UtxoSource.FromAsset, _, _, _, _) =>
          Some(Future.successful(Right(Map.empty)))
        case _ => None
      }
    )
    clientOf(noRoot, o).addKey(key("bob"), chunkDatum, auth).await() match
      case Left(SmttError.Inconsistent(message)) =>
        assert(message.contains("no interval has the lower boundary 0"))
      case other => fail(s"expected Inconsistent, got $other")
    val root = intervalOf(provider, o)
    val bare = Output(root.output.address, root.output.value)
    val noDatum = Interposed(
      provider,
      _ => (),
      query = {
        case UtxoQuery.Simple(_: UtxoSource.FromAsset, _, _, _, _) =>
          Some(Future.successful(Right(Map(root.input -> bare))))
        case _ => None
      }
    )
    clientOf(noDatum, o).addKey(key("bob"), chunkDatum, auth).await() match
      case Left(SmttError.Inconsistent(message)) => assert(message.contains("no interval datum"))
      case other                                 => fail(s"expected Inconsistent, got $other")
  }

object ClientTest:
  /** The datum of every chunk in these tests. */
  val chunkDatum: Data = ByteString.fromString("chunk").toData

  /** The authorization of the example App: Alice, its admin, is the sponsor. */
  val auth: AppAuth = AppAuth(().toData)

  /** The key named `s`. */
  def key(s: String): ByteString = ByteString.fromString(s)

  /** The value of `result`, failing the test on an error. */
  def ok[A](result: Either[SmttError, A]): A =
    result.fold(e => org.scalatest.Assertions.fail(s"expected a value: $e"), identity)

  /** The raw address `n`. */
  def at(n: BigInt): ByteString = Names.encode(n)

  /** A created family of mode `burn` with the threshold given, and the client of Alice over it. */
  def clientSetup(
      threshold: BigInt = BigInt(4),
      burn: Burn = Burn.Tombstone
  ): (Emulator, SmttOffchain, SmttClient) =
    val (provider, o, _) = createSetup(burn = burn, threshold = threshold)
    val _ = created(provider, o)
    (provider, o, clientOf(provider, o))

  /** Alice's client of the family of `o` over `provider`, with the example App. */
  def clientOf(provider: BlockchainProvider, o: SmttOffchain): SmttClient =
    SmttClient(provider, o, contractOf(o).script, Alice.address, Alice.signer, verified = true)

  /** The live intervals of the family of `o`, by their boundaries. */
  def intervalsOf(provider: Emulator, o: SmttOffchain): Seq[(BigInt, BigInt)] =
    provider.utxos.toSeq.flatMap((i, out) => IntervalTree.boundsOf(o.indexId, Utxo(i, out)))

  /** The depth of the deepest live interval: the number of splits from the root to it. */
  def depthOf(provider: Emulator, o: SmttOffchain): Int =
    intervalsOf(provider, o)
      .map((lo, hi) => Names.Width.toInt * 8 - (hi - lo + 1).bitLength + 1)
      .max

  /** Adds the keys `key-0`, `key-1` and on until the tree is `depth` levels deep; the keys added.
    */
  def addUntilDeep(
      client: SmttClient,
      provider: Emulator,
      o: SmttOffchain,
      depth: Int
  ): Seq[ByteString] =
    @tailrec
    def loop(i: Int, added: Vector[ByteString]): Vector[ByteString] =
      if depthOf(provider, o) >= depth then added
      else
        assert(i < 100, s"the tree is not $depth levels deep after $i keys")
        val k = key(s"key-$i")
        assert(client.addKey(k, chunkDatum, auth).await().isRight)
        loop(i + 1, added :+ k)
    loop(0, Vector.empty)

  /** The emulator behind a provider that runs `before(n)` ahead of its `n`-th submission, so a
    * competing transaction lands between the client's read and its submission, and answers it
    * with `answer(n)` instead of the emulator when that is defined; it answers a query with
    * `query` instead of the emulator when that is defined.
    */
  class Interposed(
      inner: Emulator,
      before: Int => Unit,
      answer: Int => Option[SubmitError] = _ => None,
      query: UtxoQuery => Option[Future[Either[UtxoQueryError, Utxos]]] = _ => None
  ) extends BlockchainProvider,
        StakeAccounts:
    /** The submissions so far. */
    val submits: AtomicInteger = AtomicInteger(0)

    /** The queries so far. */
    val queries: AtomicInteger = AtomicInteger(0)

    /** The bounds of every confirmation poll so far: attempts and the pause between them. */
    val polls: ConcurrentLinkedQueue[(Int, Long)] = ConcurrentLinkedQueue()

    def executionContext: ExecutionContext = inner.executionContext
    def cardanoInfo: CardanoInfo = inner.cardanoInfo
    def fetchLatestParams: Future[ProtocolParams] = inner.fetchLatestParams
    def findUtxos(q: UtxoQuery): Future[Either[UtxoQueryError, Utxos]] =
      val _ = queries.incrementAndGet()
      query(q).getOrElse(inner.findUtxos(q))
    def currentSlot: Future[SlotNo] = inner.currentSlot
    def getDatum(datumHash: DataHash): Future[Option[Data]] = inner.getDatum(datumHash)
    override def checkTransaction(txHash: TransactionHash): Future[TransactionStatus] =
      inner.checkTransaction(txHash)
    override def pollForConfirmation(
        txHash: TransactionHash,
        maxAttempts: Int,
        delayMs: Long
    ): Future[TransactionStatus] =
      val _ = polls.add((maxAttempts, delayMs))
      inner.pollForConfirmation(txHash, maxAttempts, delayMs)
    def rewardsOf(account: StakeAddress): Future[Either[SmttError, Option[Coin]]] =
      EmulatorAccounts(inner).rewardsOf(account)
    def submit(transaction: Transaction): Future[Either[SubmitError, TransactionHash]] =
      val n = submits.incrementAndGet()
      before(n)
      answer(n).fold(inner.submit(transaction))(e => Future.successful(Left(e)))
