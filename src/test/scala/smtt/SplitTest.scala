package smtt

import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks
import scalus.cardano.address.{StakeAddress, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.cardano.txbuilder.{TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.testing.kit.Party
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import scalus.utils.await
import smtt.AddTest.{Faked, addr, datumOf, fakedSetup, fakedUtxos, intervalOf}
import smtt.AddTest.{intervalWithLower, pool}
import smtt.InitTest.{boundary, someContract}
import smtt.TagFixture.{*, given}
import smtt.offchain.SmttOffchain
import smtt.onchain.{IndexAction, IntervalDatum, Names, Pool}

class SplitTest extends AnyFunSuite, ScalaCheckPropertyChecks:
  import SplitTest.*

  test("a split of a full root, then an add into each half, all pass") {
    val (provider, o, _) = createSetup()
    val _ = created(provider, o)
    Seq(addr(1), addr(2), addr(3), Names.encode(Names.MaxAddress)).foreach { k =>
      submitOk(provider, addInto(provider, o, intervalOf(provider, o), k))
    }
    submitOk(
      provider,
      o.split(utxosOf(provider, Alice), intervalOf(provider, o), Alice.address, Alice.signer)
    )
    val h = contractOf(o).script.scriptHash
    val left = intervalWithLower(provider, o, BigInt(0))
    val right = intervalWithLower(provider, o, RootMid + 1)
    assert(boundsOf(o, left) == (BigInt(0), RootMid))
    assert(boundsOf(o, right) == (RootMid + 1, Names.MaxAddress))
    assert(datumOf(left) == IntervalDatum(pool(1, 2, 3), h, o.policyId))
    assert(datumOf(right) == IntervalDatum(encoded(Names.MaxAddress), h, o.policyId))
    assert(left.output.address == o.intervalAddress(None))
    assert(right.output.address == o.intervalAddress(None))
    submitOk(provider, addInto(provider, o, left, addr(10)))
    submitOk(provider, addInto(provider, o, right, Names.encode(Names.MaxAddress - 1)))
    assert(datumOf(intervalWithLower(provider, o, BigInt(0))).names == pool(1, 2, 3, 10))
    assert(
      datumOf(intervalWithLower(provider, o, RootMid + 1)).names ==
        encoded(Names.MaxAddress - 1, Names.MaxAddress)
    )
  }

  test("the off-chain split of a faked full interval keeps the lovelace and partitions the pool") {
    val (provider, o, _) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, o, BigInt(100))
    submitOk(provider, o.split(utxosOf(provider, Alice), interval, Alice.address, Alice.signer))
    val left = intervalWithLower(provider, o, BigInt(100))
    val right = intervalWithLower(provider, o, BigInt(151))
    assert(boundsOf(o, left) == (BigInt(100), BigInt(150)))
    assert(boundsOf(o, right) == (BigInt(151), BigInt(200)))
    assert(datumOf(left).names == pool(100, 150))
    assert(datumOf(right).names == pool(151, 200))
    assert(left.output.value.coin.value + right.output.value.coin.value >= Coin.ada(20).value)
  }

  test("anyone can split a full interval: Bob splits Alice's family") {
    val (provider, o, _) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, o, BigInt(100))
    submitOk(provider, o.split(utxosOf(provider, Bob), interval, Bob.address, Bob.signer))
    assert(datumOf(intervalWithLower(provider, o, BigInt(151))).names == pool(151, 200))
  }

  test("the honest split built by hand passes, so each negative differs in one change") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    submitOk(provider, splitTx(provider, uncosted, interval, honest(uncosted, interval)))
  }

  test("a split moving lovelace between the halves passes when the sum is kept") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val moved = shape.copy(
      left = withCoin(shape.left, Coin.ada(18)),
      right = withCoin(shape.right, Coin.ada(2))
    )
    submitOk(provider, splitTx(provider, uncosted, interval, moved))
  }

  test("a split before the pool is full fails (hole C of the prototype)") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    Seq(1, 2, 3).foreach(n =>
      submitOk(provider, addInto(provider, o, intervalOf(provider, o), addr(n)))
    )
    val interval = intervalOf(provider, uncosted)
    submitFails(
      provider,
      splitTx(provider, uncosted, interval, honest(uncosted, interval)),
      "Split: pool not full"
    )
  }

  test("split refuses an interval whose pool is not full before building") {
    val (provider, o, _) = createSetup()
    val _ = created(provider, o)
    val e = intercept[IllegalArgumentException](
      o.split(utxosOf(provider, Alice), intervalOf(provider, o), Alice.address, Alice.signer)
    )
    assert(e.getMessage.contains("Split: pool not full"))
  }

  test("a split of an interval too small to hold two new boundaries fails") {
    Seq(BigInt(100) -> BigInt(102), BigInt(100) -> BigInt(101)).foreach { (lo, hi) =>
      val (provider, _, uncosted) = fakedSetup(Seq(Faked(lo, hi, pool(1, 2, 3, 4))))
      val interval = intervalWithLower(provider, uncosted, lo)
      submitFails(
        provider,
        splitTx(provider, uncosted, interval, honest(uncosted, interval)),
        "Split: interval too small"
      )
    }
  }

  test("a split minting a third token under Index beside the two boundaries fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val extra = boundary(BigInt(120))
    val bad = shape.copy(
      minted = shape.minted + (extra -> 1L),
      extraOutputs = Seq(Output(Alice.address, Value.asset(uncosted.indexId, extra, 1L)))
    )
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: wrong tokens minted")
  }

  test("a split away from the midpoint fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val bad = shapeAt(uncosted, interval, BigInt(149))
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: wrong tokens minted")
  }

  test("a split paying the left half to another address fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val bad = shape.copy(left = withAddress(shape.left, Alice.address))
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: outputs malformed")
  }

  test("a split changing the staking part of the right half fails") {
    val (provider, o, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val stake = Some(StakePayload.Script(contractOf(o).script.scriptHash))
    val bad = shape.copy(right = withAddress(shape.right, uncosted.intervalAddress(stake)))
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: outputs malformed")
  }

  test("a split swapping the new boundaries between the halves fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val bad = shape.copy(
      left = withValue(shape.left, bounds(uncosted, BigInt(100), BigInt(151), Coin.ada(10))),
      right = withValue(shape.right, bounds(uncosted, BigInt(150), BigInt(200), Coin.ada(10)))
    )
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: outputs malformed")
  }

  test("a split changing the contract of the left half fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val t = uncosted.policyId
    val bad =
      shape.copy(left = withDatum(shape.left, IntervalDatum(pool(100, 150), someContract, t)))
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: outputs malformed")
  }

  test("a split changing Minter of the right half fails") {
    val (provider, o, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val h = contractOf(o).script.scriptHash
    val other = IntervalDatum(pool(151, 200), h, InitTest.foreignPolicy)
    val bad = shape.copy(right = withDatum(shape.right, other))
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: outputs malformed")
  }

  test("a split naming one output as both halves fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val bad = honest(uncosted, interval).copy(indices = (0, 0))
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: outputs malformed")
  }

  test("a split keeping the whole pool in the left half fails") {
    val (provider, o, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val h = contractOf(o).script.scriptHash
    val bad = shape.copy(
      left = withDatum(shape.left, IntervalDatum(pool(100, 150, 151, 200), h, uncosted.policyId)),
      right = withDatum(shape.right, IntervalDatum(OnchainList.Nil, h, uncosted.policyId))
    )
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: pool not partitioned")
  }

  test("a split appending a field to the datum of the right half fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val longer = datumData(shape.right) match
      case Data.Constr(tag, fields) => Data.Constr(tag, fields :+ Data.I(7))
      case other                    => other
    val bad = shape.copy(right = Output(shape.right.address, shape.right.value, longer))
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: pool not partitioned")
  }

  test("a split taking lovelace out of the interval fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val bad = shape.copy(
      left = withCoin(shape.left, Coin.ada(10)),
      right = withCoin(shape.right, Coin(Coin.ada(10).value - 1))
    )
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Split: lovelace decreased")
  }

  test("a split with a reference script on the left half fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val left = shape.left
    val bad = shape.copy(left =
      Output(left.address, left.value, left.datumOption, Some(ScriptRef(uncosted.indexScript)))
    )
    submitFails(
      provider,
      splitTx(provider, uncosted, interval, bad),
      "Interval: reference script not allowed"
    )
  }

  test("a split with no inline datum on the right half fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val bad = shape.copy(right = Output(shape.right.address, shape.right.value))
    submitFails(provider, splitTx(provider, uncosted, interval, bad), "Interval: datum not inline")
  }

  test("a split putting three boundaries in the left half fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val shape = honest(uncosted, interval)
    val three = Map(
      boundary(BigInt(100)) -> 1L,
      boundary(BigInt(150)) -> 1L,
      boundary(BigInt(151)) -> 1L
    )
    val bad = shape.copy(
      left = withValue(shape.left, Value.assets(Map(uncosted.indexId -> three), Coin.ada(10))),
      right = withValue(
        shape.right,
        Value.asset(uncosted.indexId, boundary(BigInt(200)), 1L, Coin.ada(10))
      )
    )
    submitFails(
      provider,
      splitTx(provider, uncosted, interval, bad),
      "Interval: must hold exactly two boundary tokens"
    )
  }

  test("a split spending a second interval alongside fails") {
    val (provider, _, uncosted) = fakedSetup(Seq(full, Faked(BigInt(300), BigInt(400))))
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val other = intervalWithLower(provider, uncosted, BigInt(300))
    val bad = honest(uncosted, interval).copy(alongside = Seq(other))
    submitFails(
      provider,
      splitTx(provider, uncosted, interval, bad),
      "Interval: other boundary tokens in transaction"
    )
  }

  test("a split boundary is a 32 byte name and never an existing boundary (hole D)") {
    forAll(genChoices, minSuccessful(50)) { choices =>
      val minted = choices.foldLeft(Model.root)(_.splitAt(_))
      assert(minted.covers)
    }
  }

  test("the measured split limit: a full root of 387 fits, one of 388 exceeds the tx size") {
    val (fits, o) = fullRoot(SplitLimit)
    val interval = intervalWithLower(fits, o, BigInt(0))
    submitOk(fits, o.split(utxosOf(fits, Alice), interval, Alice.address, Alice.signer))
    val (provider, over) = fullRoot(SplitLimit + 1)
    val tooBig = intervalWithLower(provider, over, BigInt(0))
    val tx = over.split(utxosOf(provider, Alice), tooBig, Alice.address, Alice.signer)
    provider.submit(tx).await() match
      case Left(e) =>
        assert(e.toString.contains("maximum allowed size 16384"), s"not a size refusal: $e")
      case Right(_) => fail(s"a split of a full root of ${SplitLimit + 1} was accepted")
  }

  test("at threshold maxThreshold an add with the example App fills the root and a split follows") {
    val o = SmttOffchain(env, costing, params(threshold = SmttOffchain.maxThreshold))
    val v = contractOf(o).script
    val missing = Names.encode(BigInt(1))
    val (provider, _) = fullRoot(SmttOffchain.maxThreshold, Some(missing), v.scriptHash)
    val register = TxBuilder(env, costing)
      .registerStake(
        StakeAddress(env.network, StakePayload.Script(v.scriptHash)),
        TwoArgumentPlutusScriptWitness.attached(v, ().toData)
      )
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(provider, register)
    val root = intervalWithLower(provider, o, BigInt(0))
    submitOk(provider, addInto(provider, o, root, missing))
    val filled = intervalWithLower(provider, o, BigInt(0))
    assert(datumOf(filled).names.length == SmttOffchain.maxThreshold)
    submitOk(provider, o.split(utxosOf(provider, Alice), filled, Alice.address, Alice.signer))
  }

  test("split refuses a UTxO that is not an interval before building") {
    val (provider, o, _) = createSetup()
    val _ = created(provider, o)
    val junk = Utxo(
      Input(genesisHash, 99),
      Output(
        o.intervalAddress(None),
        Value.ada(5),
        IntervalDatum(pool(1, 2, 3, 4), someContract, someContract).toData
      )
    )
    val e = intercept[IllegalArgumentException](
      o.split(utxosOf(provider, Alice), junk, Alice.address, Alice.signer)
    )
    assert(e.getMessage.contains("not an interval"))
  }

  test("a split of an interval whose address has a staking part keeps it in both halves") {
    val stake = Some(StakePayload.Script(InitTest.foreignPolicy))
    val (provider, o, _) = fakedSetup(Seq(full.copy(stake = stake)))
    val interval = intervalWithLower(provider, o, BigInt(100), stake)
    submitOk(provider, o.split(utxosOf(provider, Alice), interval, Alice.address, Alice.signer))
    assert(datumOf(intervalWithLower(provider, o, BigInt(100), stake)).names == pool(100, 150))
    assert(datumOf(intervalWithLower(provider, o, BigInt(151), stake)).names == pool(151, 200))
  }

  test("create refuses a threshold above maxThreshold before building") {
    val (provider, o, _) = createSetup(threshold = SmttOffchain.maxThreshold + 1)
    val e = intercept[IllegalArgumentException](
      o.create(utxosOf(provider, Alice), contractOf(o).script, None, Alice.address, Alice.signer)
    )
    assert(e.getMessage.contains("Init: threshold above maxThreshold"))
  }

object SplitTest:
  /** The midpoint of the root interval, `(2^256 - 1) / 2 = 2^255 - 1`. */
  val RootMid: BigInt = Names.MaxAddress / 2

  /** A full interval `[100, 200]` of a threshold 4 family, 20 ADA, with `m = 150` in its pool. */
  val full: Faked = Faked(BigInt(100), BigInt(200), pool(100, 150, 151, 200), Coin.ada(20))

  /** The on-chain pool of the addresses `ns`, in the order given. */
  def encoded(ns: BigInt*): OnchainList[ByteString] = OnchainList.from(ns.map(Names.encode))

  /** The two boundaries of an interval UTxO, lower first. */
  def boundsOf(o: SmttOffchain, interval: Utxo): (BigInt, BigInt) =
    val ns = interval.output.value.assets
      .assets(o.indexId)
      .keys
      .toSeq
      .map(n => BigInt(1, n.bytes.bytes))
      .sorted
    (ns.head, ns(1))

  /** The value of an interval `[lo, hi]` of `o` with `coin`. */
  def bounds(o: SmttOffchain, lo: BigInt, hi: BigInt, coin: Coin): Value =
    Value.assets(Map(o.indexId -> Map(boundary(lo) -> 1L, boundary(hi) -> 1L)), coin)

  /** An honest add of `k` into `interval` by the off-chain API, Alice signing as App's admin. */
  def addInto(provider: Emulator, o: SmttOffchain, interval: Utxo, k: ByteString): Transaction =
    o.add(
      utxosOf(provider, Alice),
      interval,
      k,
      contractOf(o).script,
      ByteString.fromString("chunk").toData,
      ().toData,
      Alice.address,
      Alice.signer
    )

  /** A family of `threshold` over the release script with a costing evaluator, and an emulator
    * holding its full root interval, contract `h`, faked into the genesis UTxOs: the state
    * `threshold` adds leave, the addresses spread over the whole space. Without `missing`, which
    * leaves the pool one short of full.
    */
  def fullRoot(
      threshold: BigInt,
      missing: Option[ByteString] = None,
      h: ByteString = someContract
  ): (Emulator, SmttOffchain) =
    val o = SmttOffchain(env, costing, params(threshold = threshold))
    val step = Names.MaxAddress / threshold
    val addresses = (BigInt(0) until threshold).map(i => i * step + 1).map(Names.encode)
    val kept = addresses.filterNot(k => missing.contains(k))
    val root = Faked(BigInt(0), Names.MaxAddress, OnchainList.from(kept), Coin.ada(100))
    (newProvider(fakedUtxos(o, h, Seq(root))), o)

  /** The largest threshold whose full-root split fits the transaction size, measured on the
    * release scripts with Scalus 1.5.0's mainnet parameters: 387 is 16356 bytes, 388 is 16390.
    */
  val SplitLimit: BigInt = BigInt(387)

  /** One split transaction, honest or with one change, built without running the scripts.
    * `indices` are the output positions the redeemer names as the two halves.
    */
  case class SplitShape(
      minted: Map[AssetName, Long],
      left: TransactionOutput,
      right: TransactionOutput,
      indices: (Int, Int) = (0, 1),
      extraOutputs: Seq[TransactionOutput] = Seq.empty,
      alongside: Seq[Utxo] = Seq.empty
  )

  /** The honest split of `interval` at its midpoint. */
  def honest(o: SmttOffchain, interval: Utxo): SplitShape =
    val (lo, hi) = boundsOf(o, interval)
    shapeAt(o, interval, (lo + hi) / 2)

  /** The split of `interval` at `m`, each half with the whole lovelace of the input. */
  def shapeAt(o: SmttOffchain, interval: Utxo, m: BigInt): SplitShape =
    val (lo, hi) = boundsOf(o, interval)
    val old = datumOf(interval)
    val (l, r) = Pool.partition(Names.encode(m), old.names)
    val address = interval.output.address
    val coin = interval.output.value.coin
    val t = old.minter
    SplitShape(
      minted = Map(boundary(m) -> 1L, boundary(m + 1) -> 1L),
      left = Output(address, bounds(o, lo, m, coin), IntervalDatum(l, old.app, t).toData),
      right = Output(address, bounds(o, m + 1, hi, coin), IntervalDatum(r, old.app, t).toData)
    )

  def withCoin(out: TransactionOutput, coin: Coin): TransactionOutput =
    Output(out.address, Value(coin, out.value.assets), datumData(out))

  def withAddress(
      out: TransactionOutput,
      address: scalus.cardano.address.Address
  ): TransactionOutput = Output(address, out.value, datumData(out))

  def withValue(out: TransactionOutput, value: Value): TransactionOutput =
    Output(out.address, value, datumData(out))

  def withDatum(out: TransactionOutput, datum: IntervalDatum): TransactionOutput =
    Output(out.address, out.value, datum.toData)

  def datumData(out: TransactionOutput): Data = out.datumOption match
    case Some(DatumOption.Inline(d)) => d
    case _                           => throw IllegalArgumentException("no inline datum")

  def splitTx(
      provider: Emulator,
      o: SmttOffchain,
      interval: Utxo,
      s: SplitShape,
      party: Party = Alice
  ): Transaction =
    def redeemer(tx: Transaction): Data =
      val inputIndex = tx.body.value.inputs.toSeq.indexOf(interval.input)
      IndexAction.Split(BigInt(inputIndex), BigInt(s.indices._1), BigInt(s.indices._2)).toData
    val base = TxBuilder(env, quarterEval)
      .spend(interval, (_: Transaction) => ().toData, o.indexScript)
      .mint(o.indexScript, s.minted, redeemer)
      .output(s.left)
      .output(s.right)
    val withAlongside =
      s.alongside.foldLeft(base)((b, u) => b.spend(u, (_: Transaction) => ().toData, o.indexScript))
    s.extraOutputs
      .foldLeft(withAlongside)(_.output(_))
      .complete(utxosOf(provider, party), party.address)
      .sign(party.signer)
      .transaction

  /** Split choices: mostly 0, the narrowest divisible interval, so a sequence reaches the
    * smallest intervals; sometimes another one.
    */
  val genChoices: Gen[List[Int]] =
    Gen
      .choose(0, 600)
      .flatMap(n => Gen.listOfN(n, Gen.frequency(4 -> Gen.const(0), 1 -> Gen.choose(0, 1_000_000))))

  /** The live intervals and every boundary minted so far, split by the on-chain rule. */
  case class Model(intervals: Vector[(BigInt, BigInt)], names: Set[ByteString]):

    /** Splits the divisible interval at position `choice` (modulo their number), narrowest
      * first, checking the new names against every name minted so far.
      */
    def splitAt(choice: Int): Model =
      val (divisible, stuck) = intervals.partition((lo, hi) => Model.midpoint(lo, hi).isDefined)
      stuck.foreach((lo, hi) => assert(hi - lo + 1 < 4, s"[$lo, $hi] holds a full pool"))
      if divisible.isEmpty then this
      else
        val byWidth = divisible.sortBy((lo, hi) => hi - lo)
        val (lo, hi) = byWidth(choice % byWidth.size)
        val m = Model.midpoint(lo, hi).get
        val fresh = Seq(Names.boundaryName(m), Names.boundaryName(m + 1))
        fresh.foreach { name =>
          assert(Names.isName(name))
          assert(!names.contains(name), s"$name minted twice")
        }
        Model(
          intervals.filterNot(_ == (lo, hi)) ++ Seq((lo, m), (m + 1, hi)),
          names ++ fresh
        )

    /** The intervals are disjoint and cover the whole space. */
    def covers: Boolean =
      val sorted = intervals.sortBy(_._1)
      sorted.head._1 == 0 && sorted.last._2 == Names.MaxAddress &&
      sorted.zip(sorted.tail).forall((a, b) => a._2 + 1 == b._1) &&
      sorted.forall((lo, hi) => lo < hi)

  object Model:
    /** The root interval and its two boundaries. */
    val root: Model = Model(
      Vector((BigInt(0), Names.MaxAddress)),
      Set(Names.boundaryName(BigInt(0)), Names.boundaryName(Names.MaxAddress))
    )

    /** The midpoint of `[lo, hi]` when the on-chain rule allows the split: `lo < m` and
      * `m + 1 < hi`.
      */
    def midpoint(lo: BigInt, hi: BigInt): Option[BigInt] =
      val m = (lo + hi) / 2
      Option.when(lo < m && m + 1 < hi)(m)
