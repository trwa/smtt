package smtt.attack

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{
  Pointer,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart,
  StakeAddress,
  StakePayload
}
import scalus.cardano.ledger.*
import scalus.cardano.txbuilder.{TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.testing.kit.Party
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import smtt.AddTest.*
import smtt.BurnTest.{burnSetup, burnTx, honestBurn}
import smtt.InitTest
import smtt.InitTest.{boundary, foreignPolicy}
import smtt.SplitTest
import smtt.SplitTest.{splitTx, withDatum}
import smtt.TagFixture.{*, given}
import smtt.offchain.SmttOffchain
import smtt.onchain.{
  Burn,
  FamilyRules,
  IndexAction,
  IndexParams,
  IntervalDatum,
  MinterAction,
  Names,
  Pool
}

/** Attacks on Index and Minter: indices that point at the wrong place, outputs shared between two
  * runs, interval outputs in a form the honest builder never writes, lookalikes under another
  * policy, and the transitions mixed.
  */
class MinterAttackTest extends AnyFunSuite:
  import MinterAttackTest.*

  test("Init naming a contract hash of 27 bytes passes, and no add can ever reach that contract") {
    val (provider, o, uncosted) = createSetup()
    val short = ByteString.fromArray(contractOf(o).script.scriptHash.bytes.take(27))
    val init = InitTest
      .honest(uncosted)
      .copy(datum = Some(IntervalDatum(pool(), short, uncosted.policyId).toData))
    submitOk(provider, InitTest.initTx(provider, uncosted, init))
    submitOk(provider, registration(provider, contractOf(o).script))
    val interval = intervalOf(provider, uncosted)
    assert(datumOf(interval).app == short)
    submitFails(
      provider,
      addTx(provider, uncosted, interval, honest(uncosted, interval, addr(5))),
      "Add: tag not sent to app"
    )
  }

  test("two Inits in one transaction cannot share one interval output") {
    val (_, a, _) = createSetup()
    val b =
      offchain(IndexParams.of(Input(genesisHash, 1), FamilyRules(4, Burn.Disabled)), quarterEval)
    val provider = newProvider()
    val alice = utxosOf(provider, Alice)
    def intervalOutput(o: SmttOffchain): TransactionOutput = Output(
      o.intervalAddress(None),
      Value.assets(Map(o.indexId -> InitTest.rootTokens.toMap), Coin.ada(2)),
      IntervalDatum(pool(), InitTest.someContract, o.policyId).toData
    )
    def holderOf(tx: Transaction, o: SmttOffchain): Int =
      tx.body.value.outputs.indexWhere(_.value.value.assets.assets.contains(o.indexId))
    val tx = TxBuilder(env, quarterEval)
      .spend(Utxo(a.seedInput, alice(a.seedInput)))
      .spend(Utxo(b.seedInput, alice(b.seedInput)))
      .mint(
        a.indexScript,
        a.rootTokens,
        (t: Transaction) => IndexAction.Init(holderOf(t, a)).toData
      )
      .mint(
        b.indexScript,
        b.rootTokens,
        (t: Transaction) => IndexAction.Init(holderOf(t, a)).toData
      )
      .output(intervalOutput(a))
      .output(intervalOutput(b))
      .complete(alice, Alice.address)
      .sign(Alice.signer)
      .transaction
    submitFails(provider, tx, "Init: interval not at the index")
  }

  test("an add naming the interval output as its chunk output fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val tx = indexedAdd(provider, uncosted, interval, addr(5)) { (in, intervalOut, _) =>
      MinterAction.Add(addr(5), in, intervalOut, intervalOut)
    }
    submitFails(provider, tx, "Add: tag not sent to app")
  }

  test("an add naming the chunk output as its interval output fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val tx = indexedAdd(provider, uncosted, interval, addr(5)) { (in, _, chunkOut) =>
      MinterAction.Add(addr(5), in, chunkOut, chunkOut)
    }
    submitFails(provider, tx, "Interval: must hold exactly two boundary tokens")
  }

  test("an add whose indices point past the inputs and outputs fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    Seq[(Int, Int, Int)]((99, 0, 1), (0, 99, 1), (0, 0, 99), (-1, 0, 1)).foreach {
      case (badIn, badInterval, badChunk) =>
        val tx = indexedAdd(provider, uncosted, interval, addr(5)) { (in, intervalOut, chunkOut) =>
          MinterAction.Add(
            addr(5),
            if badIn == 0 then in else BigInt(badIn),
            if badInterval == 0 then intervalOut else BigInt(badInterval),
            if badChunk == 1 then chunkOut else BigInt(badChunk)
          )
        }
        submitFails(provider, tx, "Index out of bounds in List.at")
    }
  }

  test("an add authorized by Bob's own registered contract instead of App fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val bobV = bobContract(o)
    val bobStake = StakeAddress(env.network, StakePayload.Script(bobV.scriptHash))
    submitOk(provider, registration(provider, bobV))
    val interval = intervalOf(provider, uncosted)
    val shape = honest(uncosted, interval, addr(5)).copy(withdraw = false)
    val tx = addTxWith(provider, uncosted, interval, shape, Bob) { b =>
      b.withdrawRewards(
        bobStake,
        Coin.zero,
        TwoArgumentPlutusScriptWitness.attached(bobV, ().toData)
      )
    }
    submitFails(provider, tx, "Add: app did not authorize")
  }

  test("an add writing the interval back with a datum hash fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val shape = honest(uncosted, interval, addr(5))
    val hashed = TransactionOutput.Shelley(
      shape.intervalAddress,
      shape.intervalValue,
      Some(DatumOption.Inline(shape.intervalDatum).dataHash)
    )
    val tx = indexedAdd(provider, uncosted, interval, addr(5), intervalOutput = Some(hashed)) {
      (in, intervalOut, chunkOut) => MinterAction.Add(addr(5), in, intervalOut, chunkOut)
    }
    submitFails(provider, tx, "Interval: datum not inline")
  }

  test("an add writing the interval back with a reference script fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val shape = honest(uncosted, interval, addr(5))
    val heavy = TransactionOutput.Babbage(
      shape.intervalAddress,
      withLovelace(shape.intervalValue, Coin.ada(20)),
      Some(DatumOption.Inline(shape.intervalDatum)),
      Some(ScriptRef(contractOf(o).script))
    )
    val tx = indexedAdd(provider, uncosted, interval, addr(5), intervalOutput = Some(heavy)) {
      (in, intervalOut, chunkOut) => MinterAction.Add(addr(5), in, intervalOut, chunkOut)
    }
    submitFails(provider, tx, "Interval: reference script not allowed")
  }

  test("an add putting a boundary-shaped token of another policy into the interval fails") {
    val (_, o, uncosted) = createSetup()
    val provider = newProvider(Map(lookalikeInput -> foreignBoundaryAtAlice))
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val shape = honest(uncosted, interval, addr(5))
    val bad = shape.copy(intervalValue =
      shape.intervalValue + Value.asset(foreignPolicy, boundary(BigInt(5)), 1L)
    )
    submitFails(
      provider,
      addTx(provider, uncosted, interval, bad),
      "Interval: must hold exactly two boundary tokens"
    )
  }

  test("adds of the names 0 and 2^256 - 1 mint tags under Minter and leave Index's roots alone") {
    val (provider, o, _) = createSetup()
    val _ = created(provider, o)
    val top = Names.encode(Names.MaxAddress)
    submitOk(provider, honestAdd(provider, o, addr(0)))
    submitOk(provider, honestAdd(provider, o, top))
    val interval = intervalOf(provider, o)
    assert(interval.output.value.assets.assets == Map(o.indexId -> InitTest.rootTokens.toMap))
    assert(datumOf(interval).names == Pool.insert(top, pool(0)))
    val atV = utxosAt(provider, contractAddress(contractOf(o).script)).values
    val names = atV.flatMap(_.value.assets.assets(o.policyId).keys).toSet
    assert(names == Set(chunk(addr(0)), chunk(top)))
    assert(names == InitTest.rootTokens.map(_._1).toSet)
    assert(atV.forall(_.value.assets.assets.keySet == Set(o.policyId)))
  }

  test("finding: the sponsor of an add chooses the staking part of the chunk at App") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val v = contractOf(o).script
    val bobStaked = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Script(v.scriptHash),
      ShelleyDelegationPart.Key(StakeKeyHash.fromByteString(Bob.addrKeyHash))
    )
    val shape = honest(uncosted, interval, addr(5)).copy(chunkAddress = bobStaked)
    submitOk(provider, addTx(provider, uncosted, interval, shape))
    assert(utxosAt(provider, bobStaked).size == 1)
  }

  test("a chunk sent to App's payment credential behind a pointer staking part is accepted") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val pointed = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Script(contractOf(o).script.scriptHash),
      ShelleyDelegationPart.Pointer(Pointer(Slot(1), 2L, 3L))
    )
    val shape = honest(uncosted, interval, addr(5)).copy(chunkAddress = pointed)
    submitOk(provider, addTx(provider, uncosted, interval, shape))
    assert(utxosAt(provider, pointed).size == 1)
  }

  test("a split whose halves swap their pools fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(SplitTest.full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = SplitTest.honest(uncosted, interval)
    val (l, r) = (
      shape.left.inlineDatum.get.to[IntervalDatum],
      shape.right.inlineDatum.get.to[IntervalDatum]
    )
    val swapped = shape.copy(left = withDatum(shape.left, r), right = withDatum(shape.right, l))
    submitFails(
      provider,
      splitTx(provider, uncosted, interval, swapped),
      "Split: pool not partitioned"
    )
  }

  test("a split whose redeemer names the halves in reverse order fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(SplitTest.full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = SplitTest.honest(uncosted, interval).copy(indices = (1, 0))
    submitFails(provider, splitTx(provider, uncosted, interval, shape), "Split: outputs malformed")
  }

  test("a split naming the sponsor's change output as its left half fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(SplitTest.full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = SplitTest.honest(uncosted, interval).copy(indices = (2, 1))
    submitFails(
      provider,
      splitTx(provider, uncosted, interval, shape),
      "Interval: must hold exactly two boundary tokens"
    )
  }

  test(
    "a burn of a boundary of a full interval under Index fails: Index mints only the split's two"
  ) {
    val (provider, _, o) = fakedSetup(Seq(SplitTest.full))
    val interval = intervalWithLower(provider, o, BigInt(100))
    val lo = InitTest.boundary(BigInt(100))
    val remainder = Output(
      interval.output.address,
      Value.asset(o.indexId, InitTest.boundary(BigInt(200)), 1L, interval.output.value.coin),
      interval.output.inlineDatum.get
    )
    def redeemer(tx: Transaction): Data =
      IndexAction
        .Split(BigInt(tx.body.value.inputs.toSeq.indexOf(interval.input)), 0, 0)
        .toData
    val tx = TxBuilder(env, quarterEval)
      .spend(interval, (_: Transaction) => ().toData, o.indexScript)
      .mint(o.indexScript, Map(lo -> -1L), redeemer)
      .output(remainder)
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitFails(provider, tx, "Split: wrong tokens minted")
  }

  test("a burn with a k of 31 or 33 bytes fails on its length") {
    val (provider, o) = burnSetup(5)
    Seq(31, 33).foreach { n =>
      val k = ByteString.fromArray(Array.fill[Byte](n - 1)(0) :+ 5.toByte)
      val shape = honestBurn(provider, o, 5).copy(k = k)
      submitFails(provider, burnTx(provider, o, shape), "Name: wrong length")
    }
  }

object MinterAttackTest:
  /** Bob registers the stake credential of `script` without running it, as the ledger allows. */
  def registration(provider: scalus.cardano.node.Emulator, script: Script.PlutusV3): Transaction =
    TxBuilder(env, noEval)
      .registerStake(StakeAddress(env.network, StakePayload.Script(script.scriptHash)))
      .complete(utxosOf(provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction

  /** A genesis input for the UTxOs these attacks plant: past the faked intervals of the fixtures.
    */
  val lookalikeInput: TransactionInput = Input(genesisHash, 30)

  /** A boundary-shaped token of the foreign policy, in Alice's wallet from the genesis. */
  val foreignBoundaryAtAlice: TransactionOutput =
    Output(Alice.address, Value.asset(foreignPolicy, boundary(BigInt(5)), 1L, Coin.ada(5)))

  /** The honest add of `k` into `interval` with the redeemer `action` makes of the transaction
    * and the honest indices (interval input, interval output, chunk output); `intervalOutput`
    * replaces the honest interval output.
    */
  def indexedAdd(
      provider: scalus.cardano.node.Emulator,
      o: SmttOffchain,
      interval: Utxo,
      k: ByteString,
      intervalOutput: Option[TransactionOutput] = None
  )(action: (BigInt, BigInt, BigInt) => MinterAction): Transaction =
    val s = honest(o, interval, k)
    val v = contractOf(o).script
    val written =
      intervalOutput.getOrElse(Output(s.intervalAddress, s.intervalValue, s.intervalDatum))
    def redeemer(tx: Transaction): Data =
      val outputs = tx.body.value.outputs.map(_.value)
      val in = tx.body.value.inputs.toSeq.indexOf(interval.input)
      val intervalOut = outputs.indexWhere(out =>
        out.address == s.intervalAddress && out.value.assets.assets.contains(o.indexId)
      )
      val chunkOut =
        outputs.indexWhere(_.value.assets.assets.get(o.policyId).exists(_.contains(chunk(k))))
      action(BigInt(in), BigInt(intervalOut), BigInt(chunkOut)).toData
    TxBuilder(env, quarterEval)
      .spend(interval, (_: Transaction) => ().toData, o.indexScript)
      .mint(o.minterScript, s.minted, redeemer)
      .output(written)
      .output(Output(s.chunkAddress, s.chunkValue, ByteString.fromString("chunk").toData))
      .withdrawRewards(
        StakeAddress(env.network, StakePayload.Script(v.scriptHash)),
        Coin.zero,
        TwoArgumentPlutusScriptWitness.attached(v, ().toData)
      )
      .requireSignature(AddrKeyHash.fromByteString(Alice.addrKeyHash))
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction

  /** The add of `shape` as [[smtt.AddTest.addTx]] builds it, with the steps `more` before
    * balancing; `cosigner` signs too.
    */
  def addTxWith(
      provider: scalus.cardano.node.Emulator,
      o: SmttOffchain,
      interval: Utxo,
      s: AddShape,
      cosigner: Party
  )(more: TxBuilder => TxBuilder): Transaction =
    def redeemer(tx: Transaction): Data =
      val outputs = tx.body.value.outputs.map(_.value)
      MinterAction
        .Add(
          s.k,
          BigInt(tx.body.value.inputs.toSeq.indexOf(interval.input)),
          BigInt(
            outputs.indexWhere(out =>
              out.address == s.intervalAddress && out.value.assets.assets.contains(o.indexId)
            )
          ),
          BigInt(
            outputs.indexWhere(_.value.assets.assets.get(o.policyId).exists(_.contains(chunk(s.k))))
          )
        )
        .toData
    val built = TxBuilder(env, quarterEval)
      .spend(interval, (_: Transaction) => ().toData, o.indexScript)
      .mint(o.minterScript, s.minted, redeemer)
      .output(Output(s.intervalAddress, s.intervalValue, s.intervalDatum))
      .output(Output(s.chunkAddress, s.chunkValue, ByteString.fromString("chunk").toData))
    more(built)
      .requireSignature(AddrKeyHash.fromByteString(Alice.addrKeyHash))
      .requireSignature(AddrKeyHash.fromByteString(cosigner.addrKeyHash))
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .sign(cosigner.signer)
      .transaction
