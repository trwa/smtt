package smtt.example.registry

import scala.concurrent.Future

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{
  Address,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart,
  StakeAddress,
  StakePayload
}
import scalus.cardano.ledger.*
import scalus.cardano.node.{Emulator, UtxoQueryError}
import scalus.cardano.onchain.plutus.prelude.List as PList
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.testing.kit.Party
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{Builtins, ByteString, Data}
import scalus.utils.await
import smtt.AddTest.{chunk, datumOf}
import smtt.BurnTest.holds
import smtt.ClientTest.{Interposed, ok}
import smtt.InitTest
import smtt.TagFixture.{*, given}
import smtt.example.registry.onchain.*
import smtt.offchain.{IntervalTree, SmttClient, SmttError, SmttOffchain}
import smtt.onchain.{Burn, FamilyRules, IndexParams, IntervalDatum, MinterAction, Pool}

class RegistryTest extends AnyFunSuite:
  import RegistryTest.*

  test("a nonce used once passes: its entry sits at the registry and the nonce is used") {
    val s = Setup()
    assert(s.registry.isUsed(owner, nonce).await() == Right(false))
    val result = s.registry.use(nonce).await()
    assert(result.isRight, result)
    val entry = ok(s.client.lookupRaw(kOf(owner, nonce)).await()).get
    assert(entry.output.address == s.registryAt)
    assert(entry.output.inlineDatum.contains(Entry(owner, nonce).toData))
    assert(holds(entry.output, s.o, chunk(kOf(owner, nonce))))
    assert(s.registry.isUsed(owner, nonce).await() == Right(true))
  }

  test("the same nonce twice fails: the client sees the address taken, the chain refuses it") {
    val s = Setup()
    assert(s.registry.use(nonce).await().isRight)
    assert(s.registry.use(nonce).await() == Left(SmttError.AddressTaken(kOf(owner, nonce))))
    submitFails(s.provider, s.useTx(honest()), "Add: address already minted")
  }

  test("a released nonce stays used: its entry is gone and a second use is refused") {
    val s = Setup()
    assert(s.registry.use(nonce).await().isRight)
    val result = s.registry.release(nonce).await()
    assert(result.isRight, result)
    assert(s.client.lookupRaw(kOf(owner, nonce)).await() == Right(None))
    assert(s.registry.isUsed(owner, nonce).await() == Right(true))
    assert(s.registry.use(nonce).await() == Left(SmttError.AddressTaken(kOf(owner, nonce))))
  }

  test("another key's nonce of the same bytes is its own, and passes") {
    val s = Setup()
    assert(s.registry.use(nonce).await().isRight)
    val aliceRegistry =
      RegistryClient(
        verified(SmttClient(s.provider, s.o, s.script, Alice.address, Alice.signer)),
        alice
      )
    assert(aliceRegistry.isUsed(alice, nonce).await() == Right(false))
    assert(aliceRegistry.use(nonce).await().isRight)
    assert(aliceRegistry.isUsed(alice, nonce).await() == Right(true))
  }

  test("the honest use built by hand passes, so each negative differs in one change") {
    val s = Setup()
    submitOk(s.provider, s.useTx(honest()))
  }

  test("the honest use with the entry built by hand passes") {
    val s = Setup()
    val plain = (value: Value) => TransactionOutput(s.registryAt, value, Entry(owner, nonce).toData)
    submitOk(s.provider, s.useTx(honest().copy(entry = Some(plain))))
  }

  test("another key cannot use the owner's nonce") {
    val s = Setup()
    submitFails(s.provider, s.useTx(honest().copy(sponsor = Alice)), "Registry: owner did not sign")
  }

  test("a use that mints the tag of another address than the nonce's fails") {
    val s = Setup()
    val other = kOf(owner, ByteString.fromString("other"))
    submitFails(s.provider, s.useTx(honest().copy(k = other)), "Registry: wrong tag minted")
  }

  test("an entry whose datum names another nonce fails") {
    val s = Setup()
    val wrong = Entry(owner, ByteString.fromString("other")).toData
    submitFails(s.provider, s.useTx(honest().copy(datum = wrong)), "Registry: wrong entry")
  }

  test("an entry at the registry's script with a staking part of someone else fails") {
    val s = Setup()
    val staked =
      (value: Value) => TransactionOutput(s.stakedRegistry, value, Entry(owner, nonce).toData)
    submitFails(s.provider, s.useTx(honest().copy(entry = Some(staked))), "Registry: wrong entry")
  }

  test("an entry that also holds a token of another policy fails") {
    val s = Setup(junkToken = true)
    val junked = (value: Value) =>
      TransactionOutput(
        s.registryAt,
        value + Value.asset(InitTest.foreignPolicy, junk, 1L),
        Entry(owner, nonce).toData
      )
    submitFails(s.provider, s.useTx(honest().copy(entry = Some(junked))), "Registry: wrong entry")
  }

  test("an entry that carries a reference script fails") {
    val s = Setup()
    val loaded = (value: Value) =>
      TransactionOutput.Babbage(
        s.registryAt,
        value,
        Some(DatumOption.Inline(Entry(owner, nonce).toData)),
        Some(ScriptRef(s.o.minterScript))
      )
    submitFails(s.provider, s.useTx(honest().copy(entry = Some(loaded))), "Registry: wrong entry")
  }

  test("a use that writes a second output to the registry fails") {
    val s = Setup()
    val stray: TxBuilder => TxBuilder =
      _.payTo(s.registryAt, Value.ada(3), Entry(owner, nonce).toData)
    submitFails(s.provider, s.useTx(honest().copy(more = stray)), "Registry: wrong entry")
  }

  test("a Release redeemer does not authorize an add") {
    val s = Setup()
    val shape = honest().copy(redeemer = Some(RegistryRedeemer.Release(owner, nonce).toData))
    submitFails(s.provider, s.useTx(shape), "Registry: entry not burned")
  }

  test("a parasitic family naming the registry as App cannot add into it beside a use") {
    val s = Setup()
    val parasite = Parasite(s)
    submitFails(
      s.provider,
      s.useTx(honest().copy(more = parasite.addSteps), evalFor(6)),
      "Registry: wrong entry"
    )
    submitOk(s.provider, s.useTx(honest()))
  }

  test("a parasitic family's add alone is refused by the registry") {
    val s = Setup()
    val parasite = Parasite(s)
    val redeemer = RegistryRedeemer.Use(owner, nonce).toData
    val tx = parasite.addSteps
      .andThen(
        _.withdrawRewards(
          s.account,
          Coin.zero,
          TwoArgumentPlutusScriptWitness.attached(s.script, redeemer)
        ).requireSignatures(Set(Bob.addrKeyHash))
      )(
        TxBuilder(env, quarterEval)
      )
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Registry: wrong tag minted")
  }

  test("the honest release built by hand passes") {
    val s = Setup()
    assert(s.registry.use(nonce).await().isRight)
    submitOk(s.provider, s.releaseTx())
  }

  test("another key cannot release the owner's entry") {
    val s = Setup()
    assert(s.registry.use(nonce).await().isRight)
    submitFails(s.provider, s.releaseTx(sponsor = Alice), "Registry: owner did not sign")
  }

  test("a release that writes an output to the registry fails") {
    val s = Setup()
    assert(s.registry.use(nonce).await().isRight)
    val stray: TxBuilder => TxBuilder =
      _.payTo(s.registryAt, Value.ada(3), Entry(owner, nonce).toData)
    submitFails(s.provider, s.releaseTx(extra = stray), "Registry: stray output")
  }

  test("spending an entry without the registry's withdrawal fails") {
    val s = Setup()
    assert(s.registry.use(nonce).await().isRight)
    val entry = ok(s.client.lookupRaw(kOf(owner, nonce)).await()).get
    val tx = TxBuilder(env, quarterEval)
      .spend(entry, RegistryRedeemer.Release(owner, nonce).toData, s.script)
      .payTo(Bob.address, entry.output.value)
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Registry: entries are permanent")
  }

  test("a payment someone sent to the registry is spent inside a use") {
    val s = Setup()
    val stray = s.strayPayment()
    val taken: TxBuilder => TxBuilder =
      _.spend(stray, RegistryRedeemer.Use(owner, nonce).toData, s.script)
    submitOk(s.provider, s.useTx(honest().copy(more = taken)))
  }

  test("a payment someone sent to the registry is not spent without the registry's withdrawal") {
    val s = Setup()
    val stray = s.strayPayment()
    val tx = TxBuilder(env, quarterEval)
      .spend(stray, RegistryRedeemer.Use(owner, nonce).toData, s.script)
      .payTo(Bob.address, stray.output.value)
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Registry: no withdrawal")
  }

  test("spending an entry inside another valid use, without burning it, fails") {
    val s = Setup()
    assert(s.registry.use(nonce).await().isRight)
    val entry = ok(s.client.lookupRaw(kOf(owner, nonce)).await()).get
    val second = ByteString.fromString("n-2")
    val redeemer = RegistryRedeemer.Use(owner, second).toData
    val moved: TxBuilder => TxBuilder =
      _.spend(entry, redeemer, s.script).payTo(Bob.address, entry.output.value)
    val shape = honest(second).copy(more = moved)
    submitFails(s.provider, s.useTx(shape), "Registry: entries are permanent")
  }

  test("a deregistration certificate of the registry's stake credential is refused") {
    val s = Setup()
    val tx = TxBuilder(env, quarterEval)
      .deregisterStake(s.account, TwoArgumentPlutusScriptWitness.attached(s.script, ().toData))
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Registry: certificate refused")
  }

  test("a release of a nonce never used is Absent, and sends nothing") {
    val s = Setup()
    val before = s.provider.utxos
    assert(s.registry.release(nonce).await() == Left(SmttError.Absent(kOf(owner, nonce))))
    assert(s.provider.utxos == before)
  }

  test("isUsed over a provider that answers with an error is that error, never thrown") {
    val s = Setup()
    val down = UtxoQueryError.NetworkError("down for the test")
    val failing = Interposed(s.provider, _ => (), query = _ => Some(Future.successful(Left(down))))
    val registry =
      RegistryClient(SmttClient(failing, s.o, s.script, Bob.address, Bob.signer), owner)
    assert(registry.isUsed(owner, nonce).await() == Left(SmttError.Query(down)))
  }

  test("isUsed of an interval without a datum is Inconsistent") {
    val s = Setup()
    val interval = ok(s.client.intervalOf(kOf(owner, nonce)).await())
    val bare =
      Utxo(interval.input, TransactionOutput(interval.output.address, interval.output.value))
    val stripped = Interposed(
      s.provider,
      _ => (),
      query = _ => Some(Future.successful(Right(Map(bare.input -> bare.output))))
    )
    val registry =
      RegistryClient(SmttClient(stripped, s.o, s.script, Bob.address, Bob.signer), owner)
    registry.isUsed(owner, nonce).await() match
      case Left(_: SmttError.Inconsistent) => ()
      case other                           => fail(s"expected Inconsistent, got $other")
  }

  test("forNewFamily: the registry of the family's policy id, end to end") {
    val provider = newProvider()
    val registry = RegistryClient.forNewFamily(
      provider,
      seedInput,
      threshold = 4,
      owner = alice,
      sponsor = Alice.address,
      signer = Alice.signer
    )
    val policy = registry.client.offchain.policyId
    assert(
      registry.client.offchain.params == IndexParams.of(seedInput, FamilyRules(4, Burn.Tombstone))
    )
    assert(registry.client.app == RegistryContract.applied(RegistryParams(policy)).script)
    assert(
      registry.registryAddress == RegistryClient.registryAddress(
        env.network,
        registry.client.app
      )
    )
    assert(registry.client.create().await().isRight)
    assert(registry.use(nonce).await().isRight)
    val k = RegistryClient.addressOf(policy, alice, nonce)
    assert(registry.addressOf(alice, nonce) == k)
    assert(registry.use(nonce).await() == Left(SmttError.AddressTaken(k)))
    assert(registry.release(nonce).await().isRight)
    assert(registry.isUsed(alice, nonce).await() == Right(true))
    assert(registry.use(nonce).await() == Left(SmttError.AddressTaken(k)))
  }

  test("attach: a second owner joins a verified registry; a wrong threshold is Unverified") {
    val provider = newProvider()
    val created = RegistryClient.forNewFamily(
      provider,
      seedInput,
      threshold = 4,
      owner = alice,
      sponsor = Alice.address,
      signer = Alice.signer
    )
    assert(created.client.create().await().isRight)
    val bobs = ok(
      RegistryClient
        .attach(provider, seedInput, threshold = 4, owner, Bob.address, Bob.signer)
        .await()
    )
    assert(bobs.client.app == created.client.app)
    assert(bobs.use(nonce).await().isRight)
    assert(created.isUsed(owner, nonce).await() == Right(true))
    RegistryClient
      .attach(provider, seedInput, threshold = 5, owner, Bob.address, Bob.signer)
      .await() match
      case Left(_: SmttError.Unverified) => ()
      case other                         => fail(s"expected Unverified, got $other")
  }

  test("the address of a nonce is the hash of its family, its owner and its bytes") {
    val bytes = Builtins.serialiseData(
      Data.Constr(0, PList(Data.B(FirstPolicy), Data.B(owner.hash), Data.B(nonce)))
    )
    assert(RegistryValidator.keyBytes(FirstPolicy, owner, nonce) == bytes)
    assert(RegistryClient.addressOf(FirstPolicy, owner, nonce) == IntervalTree.addressOf(bytes))
    assert(kOf(alice, nonce) != kOf(owner, nonce))
  }

object RegistryTest:
  /** The policy of the family of every test. */
  val FirstPolicy: PolicyId = offchain(params(burn = Burn.Tombstone), costing).policyId

  /** The owner of the tests, Bob, who also sponsors. */
  val owner: PubKeyHash = PubKeyHash(Bob.addrKeyHash)

  /** Another key. */
  val alice: PubKeyHash = PubKeyHash(Alice.addrKeyHash)

  /** The nonce of the tests. */
  val nonce: ByteString = ByteString.fromString("n-1")

  /** `client` once it has verified its family on the chain, as [[SmttClient.attach]] does. */
  def verified(client: SmttClient): SmttClient =
    ok(client.verify().await())
    client

  /** The address of `nonce` of `who`. */
  def kOf(who: PubKeyHash, n: ByteString): ByteString =
    RegistryClient.addressOf(FirstPolicy, who, n)

  /** The seed of the parasitic family, Alice's second genesis UTxO. */
  val secondSeed: TransactionInput = Input(genesisHash, 1)

  /** A UTxO of Bob's in the genesis with a token of another policy, for the junk token test. */
  val junkInput: TransactionInput = Input(genesisHash, 12)

  /** The token of [[junkInput]]. */
  val junk: AssetName = AssetName(ByteString.fromString("junk"))

  /** Budgets the transaction's units evenly over `n` scripts. */
  def evalFor(n: Int): PlutusScriptEvaluator = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / n,
      env.protocolParams.maxTxExecutionUnits.steps / n
    )
  )

  /** A use built by hand: the honest one from [[honest]], or one change of it.
    *
    * @param sponsor
    *   who pays and signs; the owner's signature is there only when the sponsor is Bob
    * @param redeemer
    *   the redeemer of the registry, `Use(owner, nonce)` when empty
    * @param entry
    *   the entry output made of the chunk tag's value (the tag and 2 ADA), in place of the one
    *   [[SmttOffchain.add]] writes
    * @param more
    *   more steps after the add
    */
  case class UseShape(
      nonce: ByteString,
      k: ByteString,
      datum: Data,
      sponsor: Party = Bob,
      redeemer: Option[Data] = None,
      entry: Option[Value => TransactionOutput] = None,
      more: TxBuilder => TxBuilder = identity
  )

  /** The honest use of `n` by the owner. */
  def honest(n: ByteString = nonce): UseShape = UseShape(n, kOf(owner, n), Entry(owner, n).toData)

  /** The emulator of a test and the family on it, the registry its App, and Bob's clients.
    *
    * @param junkToken
    *   whether Bob holds [[junk]] from the genesis
    */
  case class Setup(junkToken: Boolean = false):
    /** The emulator. */
    val provider: Emulator = newProvider(
      if junkToken then
        Map(
          junkInput -> Output(
            Bob.address,
            Value.asset(InitTest.foreignPolicy, junk, 1L, Coin.ada(5))
          )
        )
      else Map.empty
    )

    /** The costed off-chain API of the family. */
    val o: SmttOffchain = offchain(params(burn = Burn.Tombstone), costing)

    /** The uncosted off-chain API, so failing transactions build. */
    val uncosted: SmttOffchain = offchain(params(burn = Burn.Tombstone), quarterEval)

    /** The registry, with error traces. */
    val script: Script.PlutusV3 =
      RegistryContract.applied(RegistryParams(o.policyId)).withErrorTraces.script

    /** The enterprise address of the registry. */
    val registryAt: Address = RegistryClient.registryAddress(env.network, script)

    /** The registry's script with a staking part of someone else. */
    val stakedRegistry: Address = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Script(script.scriptHash),
      ShelleyDelegationPart.Script(o.policyId)
    )

    /** The stake account of the registry. */
    val account: StakeAddress = StakeAddress(env.network, StakePayload.Script(script.scriptHash))

    submitOk(
      provider,
      o.create(utxosOf(provider, Alice) - secondSeed, script, None, Alice.address, Alice.signer)
    )

    /** Bob's client of the family, a second user who verifies it as an attach does. */
    val client: SmttClient = verified(SmttClient(provider, o, script, Bob.address, Bob.signer))

    /** Bob's registry client, Bob the owner. */
    val registry: RegistryClient = RegistryClient(client, owner)

    /** A lovelace payment Alice sends to the registry, with an inline datum: not an entry. */
    def strayPayment(): Utxo =
      val tx = TxBuilder(env)
        .payTo(registryAt, Value.ada(5), Entry(owner, nonce).toData)
        .complete(utxosOf(provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction
      submitOk(provider, tx)
      Utxo(TransactionInput(tx.id, 0), tx.body.value.outputs(0).value)

    /** The use of `shape`, built without running the scripts. */
    def useTx(shape: UseShape, evaluator: PlutusScriptEvaluator = quarterEval): Transaction =
      val interval = ok(client.intervalOf(shape.k).await())
      val redeemer = shape.redeemer.getOrElse(RegistryRedeemer.Use(owner, shape.nonce).toData)
      val party = shape.sponsor
      shape.entry match
        case None =>
          offchain(params(burn = Burn.Tombstone), evaluator).add(
            utxosOf(provider, party),
            interval,
            shape.k,
            script,
            shape.datum,
            redeemer,
            party.address,
            party.signer,
            extra = shape.more
          )
        case Some(entry) =>
          shape
            .more(addSteps(interval, shape.k, redeemer, entry)(TxBuilder(env, evaluator)))
            .complete(utxosOf(provider, party), party.address)
            .sign(party.signer)
            .transaction

    /** The steps of an add of `k` with the entry `entry` makes of the chunk tag's value. */
    private def addSteps(
        interval: Utxo,
        k: ByteString,
        redeemer: Data,
        entry: Value => TransactionOutput
    ): TxBuilder => TxBuilder = b =>
      val name = chunk(k)
      val old = datumOf(interval)
      val written = TransactionOutput(
        interval.output.address,
        Value(interval.output.value.coin + Coin.ada(1), interval.output.value.assets),
        IntervalDatum(Pool.insert(k, old.names), old.app, old.minter).toData
      )
      def mintRedeemer(tx: Transaction): Data =
        val outputs = tx.body.value.outputs.map(_.value)
        MinterAction
          .Add(
            k,
            BigInt(tx.body.value.inputs.toSeq.indexOf(interval.input)),
            BigInt(outputs.indexWhere(_.address == interval.output.address)),
            BigInt(
              outputs.indexWhere(_.value.assets.assets.get(o.policyId).exists(_.contains(name)))
            )
          )
          .toData
      b.spend(interval, (_: Transaction) => ().toData, o.indexScript)
        .mint(o.minterScript, Map(name -> 1L), mintRedeemer)
        .output(written)
        .output(entry(Value.asset(o.policyId, name, 1L, Coin.ada(2))))
        .withdrawRewards(
          account,
          Coin.zero,
          TwoArgumentPlutusScriptWitness.attached(script, redeemer)
        )
        .requireSignatures(Set(Bob.addrKeyHash))

    /** The release of the owner's entry of [[nonce]] sponsored by `sponsor`, built without running
      * the scripts.
      */
    def releaseTx(sponsor: Party = Bob, extra: TxBuilder => TxBuilder = identity): Transaction =
      val entry = ok(client.lookupRaw(kOf(owner, nonce)).await()).get
      uncosted.burn(
        utxosOf(provider, sponsor),
        entry,
        script,
        RegistryRedeemer.Release(owner, nonce).toData,
        sponsor.address,
        sponsor.signer,
        extra = extra
      )

  /** A parasitic `Tombstone` family that names the registry of `s` as its App, created by Alice. */
  class Parasite(s: Setup):
    private val o: SmttOffchain =
      SmttOffchain(env, quarterEval, IndexParams.of(secondSeed, FamilyRules(4, Burn.Tombstone)))

    submitOk(
      s.provider,
      o.create(
        utxosOf(s.provider, Alice),
        s.script,
        None,
        Alice.address,
        Alice.signer,
        registered = true
      )
    )

    private val root: Utxo = Utxo(utxosAt(s.provider, o.intervalAddress(None)).head)

    private val k: ByteString = kOf(owner, ByteString.fromString("parasite"))

    /** The parasite's add of `k`, its chunk paid to the registry. */
    val addSteps: TxBuilder => TxBuilder = b =>
      val name = chunk(k)
      val old = datumOf(root)
      val written = TransactionOutput(
        root.output.address,
        Value(root.output.value.coin + Coin.ada(1), root.output.value.assets),
        IntervalDatum(Pool.insert(k, old.names), old.app, old.minter).toData
      )
      def redeemer(tx: Transaction): Data =
        val outputs = tx.body.value.outputs.map(_.value)
        MinterAction
          .Add(
            k,
            BigInt(tx.body.value.inputs.toSeq.indexOf(root.input)),
            BigInt(outputs.indexWhere(_.address == root.output.address)),
            BigInt(
              outputs.indexWhere(_.value.assets.assets.get(o.policyId).exists(_.contains(name)))
            )
          )
          .toData
      b.spend(root, (_: Transaction) => ().toData, o.indexScript)
        .mint(o.minterScript, Map(name -> 1L), redeemer)
        .output(written)
        .payTo(s.registryAt, Value.asset(o.policyId, name, 1L), Entry(owner, nonce).toData)
