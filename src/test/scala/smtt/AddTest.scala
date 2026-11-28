package smtt

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{Address, StakeAddress, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{
  NativeScriptWitness,
  TransactionSigner,
  TwoArgumentPlutusScriptWitness,
  TxBuilder
}
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import smtt.TagFixture.{*, given}
import smtt.example.RamContract
import smtt.example.onchain.RamParams
import smtt.offchain.SmttOffchain
import smtt.onchain.{IntervalDatum, MinterAction, Names, Pool}

class AddTest extends AnyFunSuite:
  import AddTest.*

  test("add mints the chunk tag to App and records k in the pool of the root interval") {
    val (provider, o, _) = createSetup()
    val _ = created(provider, o)
    val v = contractOf(o).script
    submitOk(provider, honestAdd(provider, o, addr(5)))
    val after = intervalOf(provider, o)
    assert(datumOf(after) == IntervalDatum(pool(5), v.scriptHash, o.policyId))
    assert(after.output.value.assets.assets(o.indexId) == InitTest.rootTokens.toMap)
    val atV = utxosAt(provider, contractAddress(v))
    assert(atV.size == 1)
    assert(atV.head._2.value.assets.assets(o.policyId) == Map(chunk(addr(5)) -> 1L))
  }

  test("adds into one interval until its pool reaches the threshold are all accepted") {
    val (provider, o, _) = createSetup(threshold = BigInt(4))
    val _ = created(provider, o)
    Seq(9, 2, 7, 4).foreach(n => submitOk(provider, honestAdd(provider, o, addr(n))))
    assert(datumOf(intervalOf(provider, o)).names == pool(2, 4, 7, 9))
  }

  test("the honest add built by hand passes, so each negative differs in one change") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    submitOk(provider, addTx(provider, uncosted, interval, honest(uncosted, interval, addr(5))))
  }

  test("an add that keeps more lovelace in the interval passes") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val shape = honest(uncosted, interval, addr(5))
    val richer = shape.copy(intervalValue = withLovelace(shape.intervalValue, Coin.ada(10)))
    submitOk(provider, addTx(provider, uncosted, interval, richer))
    assert(intervalOf(provider, o).output.value.coin == Coin.ada(10))
  }

  test("an add of an address outside the interval fails") {
    val (provider, _, uncosted) = splitSetup(Seq(BigInt(100) -> BigInt(200)))
    val inner = intervalWithLower(provider, uncosted, BigInt(100))
    submitOk(provider, addTx(provider, uncosted, inner, honest(uncosted, inner, addr(150))))
    val again = intervalWithLower(provider, uncosted, BigInt(100))
    submitFails(
      provider,
      addTx(provider, uncosted, again, honest(uncosted, again, addr(5))),
      "Add: address outside interval"
    )
  }

  test("adds of both edges of an interval pass, and the address just above it fails") {
    val (provider, _, uncosted) = splitSetup(Seq(BigInt(100) -> BigInt(200)))
    Seq(100, 200).foreach { n =>
      val inner = intervalWithLower(provider, uncosted, BigInt(100))
      submitOk(provider, addTx(provider, uncosted, inner, honest(uncosted, inner, addr(n))))
    }
    val inner = intervalWithLower(provider, uncosted, BigInt(100))
    assert(datumOf(inner).names == pool(100, 200))
    submitFails(
      provider,
      addTx(provider, uncosted, inner, honest(uncosted, inner, addr(201))),
      "Add: address outside interval"
    )
  }

  test("an add of an address already in the pool fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    submitOk(provider, honestAdd(provider, o, addr(5)))
    val interval = intervalOf(provider, uncosted)
    submitFails(
      provider,
      addTx(provider, uncosted, interval, honest(uncosted, interval, addr(5))),
      "Add: address already minted"
    )
  }

  test("an add into a full pool fails") {
    val (provider, o, uncosted) = createSetup(threshold = BigInt(4))
    val _ = created(provider, o)
    Seq(1, 2, 3, 4).foreach(n => submitOk(provider, honestAdd(provider, o, addr(n))))
    val interval = intervalOf(provider, uncosted)
    submitFails(
      provider,
      addTx(provider, uncosted, interval, honest(uncosted, interval, addr(5))),
      "Add: pool full"
    )
  }

  test("an add minting a second token under the policy fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val shape = honest(uncosted, interval, addr(5))
    val extra = chunk(addr(6))
    val bad = shape.copy(
      minted = shape.minted + (extra -> 1L),
      extraOutputs = Seq(Output(Alice.address, Value.asset(uncosted.policyId, extra, 1L)))
    )
    submitFails(provider, addTx(provider, uncosted, interval, bad), "Add: wrong tokens minted")
  }

  test("an add minting the chunk tag twice fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val shape = honest(uncosted, interval, addr(5))
    val bad = shape.copy(
      minted = Map(chunk(addr(5)) -> 2L),
      chunkValue = Value.asset(uncosted.policyId, chunk(addr(5)), 2L)
    )
    submitFails(provider, addTx(provider, uncosted, interval, bad), "Add: wrong tokens minted")
  }

  test("an add resetting the pool to empty fails (hole A of the prototype)") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    submitOk(provider, honestAdd(provider, o, addr(5)))
    val interval = intervalOf(provider, uncosted)
    val h = contractOf(o).script.scriptHash
    val bad = honest(uncosted, interval, addr(6)).copy(
      intervalDatum = IntervalDatum(OnchainList.Nil, h, uncosted.policyId).toData
    )
    submitFails(provider, addTx(provider, uncosted, interval, bad), "Add: pool not updated")
  }

  test("an add recording another address in the pool fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val h = contractOf(o).script.scriptHash
    val bad = honest(uncosted, interval, addr(5)).copy(
      intervalDatum = IntervalDatum(pool(6), h, uncosted.policyId).toData
    )
    submitFails(provider, addTx(provider, uncosted, interval, bad), "Add: pool not updated")
  }

  test("an add into an interval whose datum names another tag policy fails, though it mints") {
    val (provider, _, uncosted) =
      fakedSetup(Seq(Faked(BigInt(100), BigInt(200), minter = Some(InitTest.foreignPolicy))))
    val inner = intervalWithLower(provider, uncosted, BigInt(100))
    val bad = honest(uncosted, inner, addr(150)).copy(extra = foreignMint)
    submitFails(provider, addTx(provider, uncosted, inner, bad), "Add: interval of another family")
  }

  test("Index refuses to let an interval go beside a mint only under another policy") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val tx = TxBuilder(env, quarterEval)
      .spend(interval, (_: Transaction) => ().toData, uncosted.indexScript)
      .output(interval.output)
      .pipe(foreignMint)
      .payTo(Alice.address, Value.asset(InitTest.foreignPolicy, junk, 1L))
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitFails(provider, tx, "Index: no transition")
  }

  test("an add taking lovelace out of the interval fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val first = intervalOf(provider, uncosted)
    val shape = honest(uncosted, first, addr(5))
    val richer = shape.copy(intervalValue = withLovelace(shape.intervalValue, Coin.ada(10)))
    submitOk(provider, addTx(provider, uncosted, first, richer))
    val interval = intervalOf(provider, uncosted)
    val next = honest(uncosted, interval, addr(6))
    val bad = next.copy(intervalValue = withLovelace(next.intervalValue, Coin.ada(9)))
    submitFails(provider, addTx(provider, uncosted, interval, bad), "Add: lovelace decreased")
  }

  test("an add sending the chunk tag outside App fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val bad = honest(uncosted, interval, addr(5)).copy(chunkAddress = Alice.address)
    submitFails(provider, addTx(provider, uncosted, interval, bad), "Add: tag not sent to app")
  }

  test("an add without the withdrawal of App fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val bad = honest(uncosted, interval, addr(5)).copy(withdraw = false)
    submitFails(
      provider,
      addTx(provider, uncosted, interval, bad),
      "Add: app did not authorize"
    )
  }

  test("App refusing the add fails the transaction: Bob cannot add into Alice's family") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val shape = honest(uncosted, interval, addr(5))
    submitFails(
      provider,
      addTx(provider, uncosted, interval, shape, Bob),
      "Ram: admin did not sign"
    )
  }

  test("add takes App's signers apart from the sponsor: Bob, App's admin, authorizes Alice's add") {
    val (provider, o, _) = createSetup()
    val bobV = bobContract(o)
    submitOk(
      provider,
      o.create(utxosOf(provider, Alice), bobV, None, Alice.address, Alice.signer)
    )
    val both = new TransactionSigner(Set(Alice.account.paymentKeyPair, Bob.account.paymentKeyPair))
    def addOf(n: Int, signers: Set[AddrKeyHash], evaluator: SmttOffchain) = evaluator.add(
      utxosOf(provider, Alice),
      intervalOf(provider, o),
      addr(n),
      bobV,
      ByteString.fromString("chunk").toData,
      ().toData,
      Alice.address,
      both,
      signers
    )
    val uncosted = offchain(o.params, quarterEval)
    submitFails(provider, addOf(5, Set.empty, uncosted), "Ram: admin did not sign")
    submitOk(provider, addOf(5, Set(AddrKeyHash.fromByteString(Bob.addrKeyHash)), o))
    assert(datumOf(intervalOf(provider, o)).names == pool(5))
  }

  test("an add of a 31 byte k fails: 0x00...05 of 31 bytes is not the name of 5") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val short = ByteString.fromHex("00" * 30 + "05")
    submitFails(
      provider,
      addTx(provider, uncosted, interval, honest(uncosted, interval, short)),
      "Name: wrong length"
    )
    submitOk(provider, addTx(provider, uncosted, interval, honest(uncosted, interval, addr(5))))
  }

  test("add refuses a short k before building") {
    val (provider, o, _) = createSetup()
    val _ = created(provider, o)
    val e = intercept[IllegalArgumentException](honestAdd(provider, o, ByteString.fromHex("05")))
    assert(e.getMessage.contains("Name: wrong length"))
  }

  Seq("Minter" -> false, "Index" -> true).foreach { (name, bounds) =>
    val message = if bounds then "Index: purpose not supported" else "Minter: purpose not supported"

    test(s"a stake registration of $name's credential fails") {
      val (provider, o, uncosted) = createSetup()
      val _ = created(provider, o)
      val register = TxBuilder(env, noEval)
        .registerStake(
          stakeOf(uncosted, bounds),
          TwoArgumentPlutusScriptWitness.attached(scriptOf(o, bounds), ().toData)
        )
        .complete(utxosOf(provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction
      submitFails(provider, register, message)
    }

    test(s"a zero withdrawal from $name's credential fails") {
      val (provider, o, uncosted) = createSetup()
      val _ = created(provider, o)
      val register = TxBuilder(env, noEval)
        .registerStake(stakeOf(uncosted, bounds))
        .complete(utxosOf(provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction
      submitOk(provider, register)
      val withdraw = TxBuilder(env, noEval)
        .withdrawRewards(
          stakeOf(uncosted, bounds),
          Coin.zero,
          TwoArgumentPlutusScriptWitness.attached(scriptOf(o, bounds), ().toData)
        )
        .complete(utxosOf(provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction
      submitFails(provider, withdraw, message)
    }
  }

  test("spending a UTxO at Minter's script address fails: Minter has no address") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val tAddress = contractAddress(uncosted.minterScript)
    val lock = TxBuilder(env, noEval)
      .payTo(tAddress, Value.ada(5), ())
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(provider, lock)
    val spend = TxBuilder(env, noEval)
      .spend(Utxo(utxosAt(provider, tAddress).head), (), o.minterScript)
      .payTo(Alice.address, Value.ada(5))
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitFails(provider, spend, "Minter: purpose not supported")
  }

object AddTest:
  /** The 32 byte name `n`. */
  def addr(n: Int): ByteString = Names.encode(BigInt(n))

  /** The tag name of `k`, built without the length check so a short `k` can be named. */
  def chunk(k: ByteString): AssetName = AssetName(k)

  /** The junk token the foreign policy mints. */
  val junk: AssetName = AssetName(ByteString.fromString("junk"))

  /** Mints one [[junk]] under the foreign policy, which only Alice's signature guards. */
  val foreignMint: TxBuilder => TxBuilder = _.mint(
    InitTest.foreignPolicy,
    Map(junk -> 1L),
    NativeScriptWitness.attached(InitTest.aliceScript)
  )

  extension (b: TxBuilder)
    /** `f` applied to `b`, so a step function reads in a chain. */
    def pipe(f: TxBuilder => TxBuilder): TxBuilder = f(b)

  /** The pool of the addresses `ns`, in the order given. */
  def pool(ns: Int*): OnchainList[ByteString] =
    ns.foldRight(OnchainList.Nil: OnchainList[ByteString])((n, tail) =>
      OnchainList.Cons(addr(n), tail)
    )

  /** The address App receives chunk tags at: payment and no staking part. */
  def contractAddress(v: Script.PlutusV3): Address =
    scalus.cardano.address.ShelleyAddress(
      env.network,
      scalus.cardano.address.ShelleyPaymentPart.Script(v.scriptHash),
      scalus.cardano.address.ShelleyDelegationPart.Null
    )

  /** The example App of the family of `o` with Bob as its admin. */
  def bobContract(o: SmttOffchain): Script.PlutusV3 =
    RamContract.applied(RamParams(o.policyId, PubKeyHash(Bob.addrKeyHash))).withErrorTraces.script

  /** The stake address of Index's credential when `bounds`, of Minter's otherwise. */
  def stakeOf(o: SmttOffchain, bounds: Boolean): StakeAddress =
    StakeAddress(env.network, StakePayload.Script(if bounds then o.indexId else o.policyId))

  /** Index when `bounds`, Minter otherwise. */
  def scriptOf(o: SmttOffchain, bounds: Boolean): Script.PlutusV3 =
    if bounds then o.indexScript else o.minterScript

  /** The only UTxO of the family that holds both root boundaries. */
  def intervalOf(provider: Emulator, o: SmttOffchain): Utxo =
    Utxo(utxosAt(provider, o.intervalAddress(None)).find { case (_, out) =>
      InitTest.rootTokens.forall { case (name, _) =>
        out.value.assets.assets.get(o.indexId).exists(_.contains(name))
      }
    }.get)

  /** The interval of the family whose lower boundary is `lo`, at the staking part `stake`. */
  def intervalWithLower(
      provider: Emulator,
      o: SmttOffchain,
      lo: BigInt,
      stake: Option[StakePayload] = None
  ): Utxo =
    Utxo(utxosAt(provider, o.intervalAddress(stake)).find { case (_, out) =>
      out.value.assets.assets.get(o.indexId).exists(_.contains(InitTest.boundary(lo)))
    }.get)

  /** The datum of an interval UTxO. */
  def datumOf(interval: Utxo): IntervalDatum = interval.output.inlineDatum.get.to[IntervalDatum]

  /** `value` with its lovelace replaced by `coin`. */
  def withLovelace(value: Value, coin: Coin): Value = Value(coin, value.assets)

  /** An honest add by the off-chain API, Alice signing as App's admin. */
  def honestAdd(provider: Emulator, o: SmttOffchain, k: ByteString): Transaction =
    o.add(
      utxosOf(provider, Alice),
      intervalOf(provider, o),
      k,
      contractOf(o).script,
      ByteString.fromString("chunk").toData,
      ().toData,
      Alice.address,
      Alice.signer
    )

  /** An interval faked into the genesis UTxOs: only a split could mint its boundaries. */
  case class Faked(
      lo: BigInt,
      hi: BigInt,
      pool: OnchainList[ByteString] = OnchainList.Nil,
      lovelace: Coin = Coin.ada(2),
      stake: Option[StakePayload] = None,
      minter: Option[PolicyId] = None
  )

  /** The genesis UTxOs at Index's address of `o` that hold the faked intervals, datum contract `h`
    * and Minter (or the faked one), from genesis index 10 on.
    */
  def fakedUtxos(o: SmttOffchain, h: ByteString, intervals: Seq[Faked]): Utxos =
    intervals.zipWithIndex.map { case (f, i) =>
      val tokens = Map(InitTest.boundary(f.lo) -> 1L, InitTest.boundary(f.hi) -> 1L)
      Input(genesisHash, 10 + i) -> Output(
        o.intervalAddress(f.stake),
        Value.assets(Map(o.indexId -> tokens), f.lovelace),
        IntervalDatum(f.pool, h, f.minter.getOrElse(o.policyId)).toData
      )
    }.toMap

  /** A created family plus intervals `[lo, hi]` with an empty pool faked into the emulator at the
    * tag address, the state a run of splits leaves.
    */
  def splitSetup(bounds: Seq[(BigInt, BigInt)]): (Emulator, SmttOffchain, SmttOffchain) =
    fakedSetup(bounds.map((lo, hi) => Faked(lo, hi)))

  /** A created family of threshold 4 plus the faked intervals. */
  def fakedSetup(intervals: Seq[Faked]): (Emulator, SmttOffchain, SmttOffchain) =
    val (_, o, uncosted) = createSetup()
    val provider = newProvider(fakedUtxos(o, contractOf(o).script.scriptHash, intervals))
    val _ = created(provider, o)
    (provider, o, uncosted)

  /** One add transaction, honest or with one change, built without running the scripts. */
  case class AddShape(
      k: ByteString,
      minted: Map[AssetName, Long],
      intervalAddress: Address,
      intervalValue: Value,
      intervalDatum: Data,
      chunkAddress: Address,
      chunkValue: Value,
      withdraw: Boolean = true,
      extraOutputs: Seq[TransactionOutput] = Seq.empty,
      alongside: Seq[Utxo] = Seq.empty,
      extra: TxBuilder => TxBuilder = identity
  )

  /** The honest add of `k` into `interval`: the same address and value, `k` inserted in the pool,
    * the chunk tag minted to App.
    */
  def honest(o: SmttOffchain, interval: Utxo, k: ByteString): AddShape =
    val old = datumOf(interval)
    val v = contractOf(o).script
    AddShape(
      k = k,
      minted = Map(chunk(k) -> 1L),
      intervalAddress = interval.output.address,
      intervalValue = interval.output.value,
      intervalDatum = IntervalDatum(Pool.insert(k, old.names), old.app, old.minter).toData,
      chunkAddress = contractAddress(v),
      chunkValue = Value.asset(o.policyId, chunk(k), 1L)
    )

  def addTx(
      provider: Emulator,
      o: SmttOffchain,
      interval: Utxo,
      s: AddShape,
      signer: scalus.testing.kit.Party = Alice
  ): Transaction =
    val v = contractOf(o).script
    def redeemer(tx: Transaction): Data =
      val outputs = tx.body.value.outputs.map(_.value)
      val inputIndex = tx.body.value.inputs.toSeq.indexOf(interval.input)
      val intervalIndex = outputs.indexWhere { out =>
        out.address == s.intervalAddress && out.value.assets.assets.contains(o.indexId)
      }
      val chunkIndex = outputs.indexWhere(
        _.value.assets.assets.get(o.policyId).exists(_.contains(chunk(s.k)))
      )
      MinterAction.Add(s.k, BigInt(inputIndex), BigInt(intervalIndex), BigInt(chunkIndex)).toData
    val base = TxBuilder(env, quarterEval)
      .spend(interval, (_: Transaction) => ().toData, o.indexScript)
      .mint(o.minterScript, s.minted, redeemer)
      .output(Output(s.intervalAddress, s.intervalValue, s.intervalDatum))
      .output(Output(s.chunkAddress, s.chunkValue, ByteString.fromString("chunk").toData))
    val withAlongside =
      s.alongside.foldLeft(s.extra(base))((b, u) =>
        b.spend(u, (_: Transaction) => ().toData, o.indexScript)
      )
    val withdrawn =
      if s.withdraw then
        withAlongside.withdrawRewards(
          StakeAddress(env.network, StakePayload.Script(v.scriptHash)),
          Coin.zero,
          TwoArgumentPlutusScriptWitness.attached(v, ().toData)
        )
      else withAlongside
    s.extraOutputs
      .foldLeft(withdrawn)(_.output(_))
      .requireSignature(AddrKeyHash.fromByteString(signer.addrKeyHash))
      .complete(utxosOf(provider, signer), signer.address)
      .sign(signer.signer)
      .transaction
