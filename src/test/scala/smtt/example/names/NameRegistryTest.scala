package smtt.example.names

import java.time.Instant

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
import scalus.cardano.node.Emulator
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{
  Datum,
  ThreeArgumentPlutusScriptWitness,
  TransactionSigner,
  TwoArgumentPlutusScriptWitness,
  TxBuilder
}
import scalus.testing.kit.Party.{Alice, Bob, Charles, Dave}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import scalus.utils.await
import smtt.AddTest.{Faked, chunk, datumOf, fakedUtxos}
import smtt.BurnTest.registered
import smtt.ClientTest.ok
import smtt.InitTest
import smtt.TagFixture.{*, given}
import smtt.example.names.onchain.*
import smtt.offchain.{ScriptSteps, SmttClient, SmttOffchain}
import smtt.onchain.{Burn, FamilyRules, IndexParams, IntervalDatum, MinterAction, Names, Pool}

/** Every rule of the name registry, each refused by a transaction one change away from an honest
  * one that passes.
  */
class NameRegistryTest extends AnyFunSuite:
  import NameRegistryTest.*

  test("the honest register built by hand passes, so each negative differs in one change") {
    val s = Setup()
    submitOk(s.provider, s.registerTx(honestRegister))
    val held = ok(s.client.lookupRaw(k).await()).get
    assert(held.output.address == s.registryAt)
    assert(held.output.inlineDatum.contains(NameRecord(owner, BigInt(Expiry)).toData))
  }

  test("a register that mints the tag of another name than its redeemer's fails") {
    val s = Setup()
    val shape = honestRegister.copy(redeemer = NamesRedeemer.Register(otherK).toData)
    submitFails(s.provider, s.registerTx(shape), "Names: wrong tag minted")
  }

  test("a register whose chunk holds its record as a datum hash fails") {
    val s = Setup()
    val hashed = (value: Value) =>
      TransactionOutput.Shelley(s.registryAt, value, Some(DatumOption.Inline(record).dataHash))
    submitFails(s.provider, s.handRegisterTx(hashed), "Names: wrong chunk")
  }

  test("a register whose chunk is lovelace, its tag and its record only, built by hand, passes") {
    val s = Setup()
    val plain = (value: Value) => TransactionOutput(s.registryAt, value, record)
    submitOk(s.provider, s.handRegisterTx(plain))
  }

  test("a register whose chunk also holds a token of another policy fails") {
    val s = Setup(junkToken = true)
    val junked = (value: Value) =>
      TransactionOutput(s.registryAt, value + Value.asset(InitTest.foreignPolicy, junk, 1L), record)
    submitFails(s.provider, s.handRegisterTx(junked), "Names: wrong chunk")
  }

  test("a register whose chunk carries a reference script fails") {
    val s = Setup()
    val loaded = (value: Value) =>
      TransactionOutput.Babbage(
        s.registryAt,
        value,
        Some(DatumOption.Inline(record)),
        Some(ScriptRef(s.o.minterScript))
      )
    submitFails(s.provider, s.handRegisterTx(loaded), "Names: wrong chunk")
  }

  test("a register whose chunk sits at the registry with someone else's staking part fails") {
    val s = Setup()
    val staked = (value: Value) => TransactionOutput(s.stakedRegistry, value, record)
    submitFails(s.provider, s.handRegisterTx(staked), "Names: wrong chunk")
  }

  test("a register the owner did not sign fails") {
    val s = Setup()
    submitFails(
      s.provider,
      s.registerTx(honestRegister.copy(signers = Set.empty)),
      "Names: owner did not sign"
    )
  }

  test("a register valid past the expiry of its record fails") {
    val s = Setup()
    val late = honestRegister.copy(validTo = Some(Instant.ofEpochMilli(Expiry + SlotMs)))
    submitFails(s.provider, s.registerTx(late), "Names: expiry not in the future")
  }

  test("a register without an upper validity bound fails") {
    val s = Setup()
    submitFails(
      s.provider,
      s.registerTx(honestRegister.copy(validTo = None)),
      "Names: expiry not in the future"
    )
  }

  test("a register that also pays to the registry fails") {
    val s = Setup()
    val more: TxBuilder => TxBuilder = _.payTo(s.registryAt, Value.ada(2), record)
    submitFails(
      s.provider,
      s.registerTx(honestRegister.copy(more = more)),
      "Names: foreign output at contract"
    )
  }

  test("a parasitic family naming the registry as App cannot add into it beside a register") {
    val s = Setup()
    val parasite =
      SmttOffchain(
        env,
        quarterEval,
        IndexParams.of(secondSeed, FamilyRules(BigInt(4), Burn.Recycle))
      )
    submitOk(
      s.provider,
      parasite.create(
        utxosOf(s.provider, Alice),
        s.script,
        None,
        Alice.address,
        Alice.signer,
        registered = true
      )
    )
    val root = Utxo(utxosAt(s.provider, parasite.intervalAddress(None)).head)
    // The parasite's Index and Minter are read from reference UTxOs of Alice's, so the transaction
    // of both families and the traced registry fits the ledger's size limit.
    val scripts = Seq(parasite.indexScript, parasite.minterScript)
    val deployed = scripts
      .foldLeft(TxBuilder(env))((b, script) =>
        b.output(TransactionOutput(Alice.address, Value.ada(20), None, Some(ScriptRef(script))))
      )
      .complete(utxosOf(s.provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(s.provider, deployed)
    val steps = ScriptSteps(scripts.map { script =>
      val i = deployed.body.value.outputs.indexWhere(_.value.scriptRef.contains(ScriptRef(script)))
      script.scriptHash -> Utxo(
        TransactionInput(deployed.id, i),
        deployed.body.value.outputs(i).value
      )
    }.toMap)
    val name = chunk(otherK)
    val old = datumOf(root)
    val written = TransactionOutput(
      root.output.address,
      Value(root.output.value.coin + Coin.ada(1), root.output.value.assets),
      IntervalDatum(Pool.insert(otherK, old.names), old.app, old.minter).toData
    )
    def addParasite(tx: Transaction): Data =
      val outputs = tx.body.value.outputs.map(_.value)
      MinterAction
        .Add(
          otherK,
          BigInt(tx.body.value.inputs.toSeq.indexOf(root.input)),
          BigInt(outputs.indexWhere(_.address == root.output.address)),
          BigInt(
            outputs.indexWhere(
              _.value.assets.assets.get(parasite.policyId).exists(_.contains(name))
            )
          )
        )
        .toData
    val more: TxBuilder => TxBuilder = b =>
      val referenced = steps.referencing(b, parasite.indexScript, parasite.minterScript)
      val spent =
        steps.spend(referenced, root, (_: Transaction) => ().toData, parasite.indexScript)
      steps
        .mint(spent, parasite.minterScript, Map(name -> 1L), addParasite)
        .output(written)
        .payTo(s.registryAt, Value.asset(parasite.policyId, name, 1L), record)
    submitFails(
      s.provider,
      s.registerTx(honestRegister.copy(more = more), evalFor(6)),
      "Names: foreign output at contract"
    )
    submitOk(s.provider, s.registerTx(honestRegister))
  }

  test("a Renew or Transfer redeemer does not authorize an add") {
    val s = Setup()
    Seq(NamesRedeemer.Renew(BigInt(Expiry)), NamesRedeemer.Transfer(owner)).foreach { r =>
      submitFails(
        s.provider,
        s.registerTx(honestRegister.copy(redeemer = r.toData)),
        "Names: wrong redeemer"
      )
    }
  }

  test("a deregistration certificate of the registry's stake credential is refused") {
    val s = Setup()
    val tx = TxBuilder(env, quarterEval)
      .deregisterStake(
        StakeAddress(env.network, StakePayload.Script(s.script.scriptHash)),
        TwoArgumentPlutusScriptWitness.attached(s.script, ().toData)
      )
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Names: certificate refused")
  }

  test("the honest renew by the owner before the expiry passes") {
    val s = Setup().registered
    submitOk(s.provider, s.rewriteTx(honestRenew))
    val held = ok(s.client.lookupRaw(k).await()).get
    assert(held.output.inlineDatum.contains(NameRecord(owner, BigInt(Later)).toData))
  }

  test("a renew the owner did not sign fails") {
    val s = Setup().registered
    submitFails(
      s.provider,
      s.rewriteTx(honestRenew.copy(signers = Set.empty)),
      "Names: owner did not sign"
    )
  }

  test("a renew valid past the old expiry fails") {
    val s = Setup().registered
    val late = honestRenew.copy(validTo = Some(Instant.ofEpochMilli(Expiry + SlotMs)))
    submitFails(s.provider, s.rewriteTx(late), "Names: expired")
  }

  test("a renew without an upper validity bound fails") {
    val s = Setup().registered
    submitFails(s.provider, s.rewriteTx(honestRenew.copy(validTo = None)), "Names: expired")
  }

  test("a renew to the same expiry fails") {
    val s = Setup().registered
    val same = honestRenew.copy(
      redeemer = NamesRedeemer.Renew(BigInt(Expiry)).toData,
      next = record
    )
    submitFails(s.provider, s.rewriteTx(same), "Names: expiry not extended")
  }

  test("a renew that writes another record than the redeemer says fails") {
    val s = Setup().registered
    val other = honestRenew.copy(next = NameRecord(dave, BigInt(Later)).toData)
    submitFails(s.provider, s.rewriteTx(other), "Names: wrong record")
  }

  test("a renew that sends the chunk to a key address fails") {
    val s = Setup().registered
    submitFails(
      s.provider,
      s.rewriteTx(honestRenew.copy(at = Some(Bob.address))),
      "Names: chunk not kept"
    )
  }

  test("a renew that moves the chunk to someone else's staking part fails") {
    val s = Setup().registered
    submitFails(
      s.provider,
      s.rewriteTx(honestRenew.copy(at = Some(s.stakedRegistry))),
      "Names: chunk not kept"
    )
  }

  test("a renew that adds a token of another policy to the chunk fails") {
    val s = Setup(junkToken = true).registered
    val junked = honestRenew.copy(extra = Value.asset(InitTest.foreignPolicy, junk, 1L))
    submitFails(s.provider, s.rewriteTx(junked), "Names: chunk not kept")
  }

  test("a renew that puts a reference script on the chunk fails") {
    val s = Setup().registered
    submitFails(
      s.provider,
      s.rewriteTx(honestRenew.copy(refScript = true)),
      "Names: chunk not kept"
    )
  }

  test("the honest transfer passes, then the new owner renews and the old one cannot") {
    val s = Setup().registered
    submitOk(s.provider, s.rewriteTx(honestTransfer))
    val held = ok(s.client.lookupRaw(k).await()).get
    assert(held.output.inlineDatum.contains(NameRecord(dave, BigInt(Expiry)).toData))
    val renew = honestRenew.copy(next = NameRecord(dave, BigInt(Later)).toData)
    submitFails(s.provider, s.rewriteTx(renew), "Names: owner did not sign")
    submitOk(s.provider, s.rewriteTx(renew.copy(signers = Set(NamesClient.keyHash(dave)))))
  }

  test("a transfer that also moves the expiry fails") {
    val s = Setup().registered
    val moved = honestTransfer.copy(next = NameRecord(dave, BigInt(Later)).toData)
    submitFails(s.provider, s.rewriteTx(moved), "Names: wrong record")
  }

  test("a transfer valid past the expiry fails") {
    val s = Setup().registered
    val late = honestTransfer.copy(validTo = Some(Instant.ofEpochMilli(Expiry + SlotMs)))
    submitFails(s.provider, s.rewriteTx(late), "Names: expired")
  }

  test("a chunk spent with a Register redeemer fails") {
    val s = Setup().registered
    val shape = honestRenew.copy(redeemer = NamesRedeemer.Register(k).toData)
    submitFails(s.provider, s.rewriteTx(shape), "Names: wrong redeemer")
  }

  test("a UTxO at the registry without a tag is not a chunk: a renew of it fails") {
    val s = Setup()
    submitOk(
      s.provider,
      TxBuilder(env)
        .payTo(s.registryAt, Value.ada(3), record)
        .complete(utxosOf(s.provider, Bob), Bob.address)
        .sign(Bob.signer)
        .transaction
    )
    val loose = Utxo(utxosAt(s.provider, s.registryAt).head)
    val tx = TxBuilder(env, quarterEval)
      .spend(loose, NamesRedeemer.Renew(BigInt(Later)).toData, s.script)
      .payTo(s.registryAt, loose.output.value, NameRecord(owner, BigInt(Later)).toData)
      .requireSignatures(Set(NamesClient.keyHash(owner)))
      .validTo(Instant.ofEpochMilli(Expiry))
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(s.signer)
      .transaction
    submitFails(s.provider, tx, "Names: not a chunk")
  }

  test("the honest release by anyone after the expiry passes, and the name is free again") {
    val s = Setup().registered.expired
    submitOk(s.provider, s.releaseTx(honestRelease))
    assert(s.client.lookupRaw(k).await() == Right(None))
    assert(!datumOf(ok(s.client.intervalOf(k).await())).names.asScala.contains(k))
  }

  test("a release valid from before the expiry fails") {
    val s = Setup().registered.expired
    val early = honestRelease.copy(validFrom = Some(Instant.ofEpochMilli(Expiry - SlotMs)))
    submitFails(s.provider, s.releaseTx(early), "Names: not expired")
  }

  test("a release without a lower validity bound fails") {
    val s = Setup().registered.expired
    submitFails(
      s.provider,
      s.releaseTx(honestRelease.copy(validFrom = None)),
      "Names: not expired"
    )
  }

  test("a release whose redeemer names another name fails") {
    val s = Setup().registered.expired
    val other = honestRelease.copy(redeemer = NamesRedeemer.Release(otherK).toData)
    submitFails(s.provider, s.releaseTx(other), "Names: tag not burned")
  }

  test("a release that also pays to the registry fails") {
    val s = Setup().registered.expired
    val more: TxBuilder => TxBuilder = _.payTo(s.registryAt, Value.ada(2), record)
    submitFails(
      s.provider,
      s.releaseTx(honestRelease.copy(more = more)),
      "Names: foreign output at contract"
    )
  }

  test("a chunk spent with a Release redeemer without burning its tag fails") {
    val s = Setup().registered.expired
    val held = ok(s.client.lookupRaw(k).await()).get
    val tx = TxBuilder(env, quarterEval)
      .spend(held, NamesRedeemer.Release(k).toData, s.script)
      .payTo(Bob.address, held.output.value)
      .validFrom(Instant.ofEpochMilli(Expiry))
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Names: tag not burned")
  }

  test("a release of a chunk without an inline record, which only a forged ledger has, fails") {
    val f = Forged()
    submitFails(f.provider, f.releaseTx, "Names: wrong chunk")
  }

  test("a renew of a chunk without an inline record, which only a forged ledger has, fails") {
    val f = Forged()
    submitFails(f.provider, f.renewTx, "Names: not a chunk")
  }

object NameRegistryTest:
  /** The owner of the name of the tests: Charles, whose key the test signer holds. */
  val owner: PubKeyHash = PubKeyHash(Charles.addrKeyHash)

  /** Another key, to which the name is transferred. */
  val dave: PubKeyHash = PubKeyHash(Dave.addrKeyHash)

  /** The address of the name of the tests. */
  val k: ByteString = NamesClient.keyOf("roberto").toOption.get

  /** The address of another name. */
  val otherK: ByteString = NamesClient.keyOf("other").toOption.get

  /** The length of a slot of the test environment. */
  val SlotMs: Long = env.slotConfig.slotLength

  /** The expiry of the name of the tests, in the future of the emulator's first slot. */
  val Expiry: Long = env.slotConfig.slotToTime(1000)

  /** The expiry a renewal moves to. */
  val Later: Long = env.slotConfig.slotToTime(2000)

  /** The honest record of the name of the tests. */
  val record: Data = NameRecord(owner, BigInt(Expiry)).toData

  /** The seed of the second family of a test, Alice's second genesis UTxO. */
  val secondSeed: TransactionInput = Input(genesisHash, 1)

  /** A UTxO of Bob's in the genesis with a token of another policy, for the junk token tests. */
  val junkInput: TransactionInput = Input(genesisHash, 12)

  /** The token of [[junkInput]]. */
  val junk: AssetName = AssetName(ByteString.fromString("junk"))

  /** Budgets the transaction's units evenly over `n` scripts, for a transaction that runs `n`. */
  def evalFor(n: Int): PlutusScriptEvaluator = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / n,
      env.protocolParams.maxTxExecutionUnits.steps / n
    )
  )

  /** A register built by hand: the honest one, or one change of it. */
  case class RegisterShape(
      record: Data,
      redeemer: Data,
      signers: Set[AddrKeyHash],
      validTo: Option[Instant],
      more: TxBuilder => TxBuilder = identity
  )

  /** The honest register of [[k]] for [[owner]] until [[Expiry]]. */
  val honestRegister: RegisterShape = RegisterShape(
    record,
    NamesRedeemer.Register(k).toData,
    Set(NamesClient.keyHash(owner)),
    Some(Instant.ofEpochMilli(Expiry))
  )

  /** A renew or transfer of the chunk of [[k]] built by hand.
    *
    * @param next
    *   the record written back
    * @param at
    *   where the chunk goes, the registry when empty
    * @param extra
    *   tokens added to the chunk out of the sponsor's funds
    * @param refScript
    *   whether the chunk written back carries a reference script
    */
  case class RewriteShape(
      redeemer: Data,
      next: Data,
      signers: Set[AddrKeyHash],
      validTo: Option[Instant],
      at: Option[Address] = None,
      extra: Value = Value.zero,
      refScript: Boolean = false
  )

  /** The honest renewal of [[k]] to [[Later]]. */
  val honestRenew: RewriteShape = RewriteShape(
    NamesRedeemer.Renew(BigInt(Later)).toData,
    NameRecord(owner, BigInt(Later)).toData,
    Set(NamesClient.keyHash(owner)),
    Some(Instant.ofEpochMilli(Expiry))
  )

  /** The honest transfer of [[k]] to [[dave]]. */
  val honestTransfer: RewriteShape = RewriteShape(
    NamesRedeemer.Transfer(dave).toData,
    NameRecord(dave, BigInt(Expiry)).toData,
    Set(NamesClient.keyHash(owner)),
    Some(Instant.ofEpochMilli(Expiry))
  )

  /** A release built by hand. */
  case class ReleaseShape(
      redeemer: Data,
      validFrom: Option[Instant],
      more: TxBuilder => TxBuilder = identity
  )

  /** The honest release of [[k]], by Bob, from [[Expiry]] on. */
  val honestRelease: ReleaseShape =
    ReleaseShape(NamesRedeemer.Release(k).toData, Some(Instant.ofEpochMilli(Expiry)))

  /** A `Recycle` family whose App is the registry, created by Alice; Bob sponsors the rest, and the
    * signer holds the keys of Bob, Charles and Dave.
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

    private val p = params(burn = Burn.Recycle)

    /** The costed off-chain API of the family. */
    val o: SmttOffchain = offchain(p, costing)

    /** The registry, with error traces. */
    val script: Script.PlutusV3 =
      NamesContract.applied(NamesParams(o.policyId)).withErrorTraces.script

    /** The enterprise address of the registry. */
    val registryAt: Address = NamesClient.registryAddress(env.network, script)

    /** The registry's script with a staking part of someone else. */
    val stakedRegistry: Address = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Script(script.scriptHash),
      ShelleyDelegationPart.Script(o.policyId)
    )

    /** The keys of Bob, Charles and Dave. */
    val signer: TransactionSigner = new TransactionSigner(
      Set(Bob.account.paymentKeyPair, Charles.account.paymentKeyPair, Dave.account.paymentKeyPair)
    )

    submitOk(
      provider,
      o.create(utxosOf(provider, Alice) - secondSeed, script, None, Alice.address, Alice.signer)
    )

    /** Bob's client of the family. */
    val client: SmttClient = SmttClient(provider, o, script, Bob.address, signer)

    /** This setup after the honest register of [[k]]. */
    def registered: Setup =
      submitOk(provider, registerTx(honestRegister, costing))
      this

    /** This setup with the emulator at [[Expiry]]. */
    def expired: Setup =
      provider.setSlot(env.slotConfig.timeToSlot(Expiry))
      this

    private def builder(evaluator: PlutusScriptEvaluator): SmttOffchain = offchain(p, evaluator)

    /** The register of `shape`, built by [[SmttOffchain.add]] without running the scripts. */
    def registerTx(
        shape: RegisterShape,
        evaluator: PlutusScriptEvaluator = quarterEval
    ): Transaction =
      builder(evaluator).add(
        utxosOf(provider, Bob),
        ok(client.intervalOf(k).await()),
        k,
        script,
        shape.record,
        shape.redeemer,
        Bob.address,
        signer,
        shape.signers,
        extra = b => shape.more(shape.validTo.fold(b)(b.validTo))
      )

    /** The honest register of [[k]] built step by step, with the chunk `chunkOut` makes of its
      * value (the tag and 2 ADA).
      */
    def handRegisterTx(chunkOut: Value => TransactionOutput): Transaction =
      val interval = ok(client.intervalOf(k).await())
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
      TxBuilder(env, quarterEval)
        .spend(interval, (_: Transaction) => ().toData, o.indexScript)
        .mint(o.minterScript, Map(name -> 1L), mintRedeemer)
        .output(written)
        .output(chunkOut(Value.asset(o.policyId, name, 1L, Coin.ada(2))))
        .withdrawRewards(
          StakeAddress(env.network, StakePayload.Script(script.scriptHash)),
          Coin.zero,
          TwoArgumentPlutusScriptWitness.attached(script, honestRegister.redeemer)
        )
        .requireSignatures(honestRegister.signers)
        .validTo(Instant.ofEpochMilli(Expiry))
        .complete(utxosOf(provider, Bob), Bob.address)
        .sign(signer)
        .transaction

    /** The renew or transfer of `shape`, built without running the scripts. */
    def rewriteTx(shape: RewriteShape): Transaction =
      val held = ok(client.lookupRaw(k).await()).get
      val value = held.output.value + shape.extra
      val at = shape.at.getOrElse(registryAt)
      val out =
        if shape.refScript then
          TransactionOutput.Babbage(
            at,
            value,
            Some(DatumOption.Inline(shape.next)),
            Some(ScriptRef(o.minterScript))
          )
        else TransactionOutput(at, value, shape.next)
      val spent = TxBuilder(env, quarterEval)
        .spend(held, shape.redeemer, script)
        .output(out)
        .requireSignatures(shape.signers)
      shape.validTo
        .fold(spent)(spent.validTo)
        .complete(utxosOf(provider, Bob), Bob.address)
        .sign(signer)
        .transaction

    /** The release of `shape`, built by [[SmttOffchain.burn]] without running the scripts, by
      * Bob alone.
      */
    def releaseTx(shape: ReleaseShape): Transaction =
      builder(quarterEval).burn(
        utxosOf(provider, Bob),
        ok(client.lookupRaw(k).await()).get,
        script,
        shape.redeemer,
        Bob.address,
        Bob.signer,
        extra = b => shape.more(shape.validFrom.fold(b)(b.validFrom)),
        interval = Some(ok(client.intervalOf(k).await()))
      )

  /** A ledger forged in the genesis: the root of the family holds [[k]] in its pool, and the chunk
    * of [[k]] sits at the registry with its record as a datum hash, which no register writes. The
    * emulator stands at [[Expiry]].
    */
  case class Forged():
    private val o: SmttOffchain = offchain(params(burn = Burn.Recycle), quarterEval)

    private val script: Script.PlutusV3 =
      NamesContract.applied(NamesParams(o.policyId)).withErrorTraces.script

    private val chunkInput = Input(genesisHash, 40)

    private val chunkOutput = TransactionOutput.Shelley(
      NamesClient.registryAddress(env.network, script),
      Value.asset(o.policyId, chunk(k), 1L, Coin.ada(2)),
      Some(DatumOption.Inline(record).dataHash)
    )

    private val held = Utxo(chunkInput, chunkOutput)

    private val root = Faked(0, Names.MaxAddress, OnchainList.from(Seq(k)), Coin.ada(5))

    /** The emulator. */
    val provider: Emulator =
      newProvider(fakedUtxos(o, script.scriptHash, Seq(root)) + (chunkInput -> chunkOutput))
    submitOk(provider, registered(provider, script))
    provider.setSlot(env.slotConfig.timeToSlot(Expiry))

    private val interval = Utxo(utxosAt(provider, o.intervalAddress(None)).head)

    private val witness = (redeemer: Data) =>
      ThreeArgumentPlutusScriptWitness.attached(script, redeemer, Datum.DatumValue(record))

    /** The release of the forged chunk, honest but for the datum. */
    def releaseTx: Transaction =
      val redeemer = NamesRedeemer.Release(k).toData
      val old = datumOf(interval)
      val recycled = TransactionOutput(
        interval.output.address,
        interval.output.value,
        IntervalDatum(Pool.remove(k, old.names), old.app, old.minter).toData
      )
      def burn(tx: Transaction): Data =
        val inputs = tx.body.value.inputs.toSeq
        val outputs = tx.body.value.outputs.map(_.value)
        MinterAction
          .Burn(
            k,
            BigInt(inputs.indexOf(chunkInput)),
            BigInt(inputs.indexOf(interval.input)),
            BigInt(outputs.indexWhere(_.address == interval.output.address))
          )
          .toData
      TxBuilder(env, quarterEval)
        .spend(held, witness(redeemer))
        .spend(interval, (_: Transaction) => ().toData, o.indexScript)
        .output(recycled)
        .mint(o.minterScript, Map(chunk(k) -> -1L), burn)
        .withdrawRewards(
          StakeAddress(env.network, StakePayload.Script(script.scriptHash)),
          Coin.zero,
          TwoArgumentPlutusScriptWitness.attached(script, redeemer)
        )
        .validFrom(Instant.ofEpochMilli(Expiry))
        .complete(utxosOf(provider, Bob), Bob.address)
        .sign(Bob.signer)
        .transaction

    /** A renew of the forged chunk by its owner. */
    def renewTx: Transaction =
      TxBuilder(env, quarterEval)
        .spend(held, witness(NamesRedeemer.Renew(BigInt(Later)).toData))
        .payTo(chunkOutput.address, chunkOutput.value, NameRecord(owner, BigInt(Later)).toData)
        .requireSignatures(Set(NamesClient.keyHash(owner)))
        .complete(utxosOf(provider, Bob), Bob.address)
        .sign(
          new TransactionSigner(Set(Bob.account.paymentKeyPair, Charles.account.paymentKeyPair))
        )
        .transaction
