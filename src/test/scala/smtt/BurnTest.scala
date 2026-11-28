package smtt

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{StakeAddress, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.ledger.utils.MinCoinSizedTransactionOutput
import scalus.cardano.node.Emulator
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.testing.kit.Party
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import smtt.AddTest.{
  Faked,
  addTx,
  addr,
  chunk,
  contractAddress,
  datumOf,
  fakedUtxos,
  honest,
  honestAdd,
  intervalOf
}
import smtt.TagFixture.{*, given}
import smtt.example.RamContract
import smtt.example.onchain.RamParams
import smtt.offchain.SmttOffchain
import smtt.onchain.{Burn, IntervalDatum, MinterAction, Names, Pool}

class BurnTest extends AnyFunSuite:
  import BurnTest.*

  test("a Tombstone burn releases the chunk's lovelace, and the name can never be added again") {
    val (provider, o, uncosted) = createSetup(burn = Burn.Tombstone)
    val _ = created(provider, o)
    submitOk(provider, honestAdd(provider, o, addr(5)))
    val held = chunkAt(provider, o)
    val before = lovelaceOf(utxosOf(provider, Alice))
    val tx = o.burn(
      utxosOf(provider, Alice),
      held,
      contractOf(o).script,
      ().toData,
      Alice.address,
      Alice.signer
    )
    submitOk(provider, tx)
    val after = lovelaceOf(utxosOf(provider, Alice))
    assert(after == before + held.output.value.coin.value - tx.body.value.fee.value)
    assert(utxosAt(provider, contractAddress(contractOf(o).script)).isEmpty)
    assert(provider.utxos.values.forall(!holds(_, o, chunk(addr(5)))))
    val interval = intervalOf(provider, uncosted)
    assert(datumOf(interval).names == AddTest.pool(5))
    submitFails(
      provider,
      addTx(provider, uncosted, interval, honest(uncosted, interval, addr(5))),
      "Add: address already minted"
    )
  }

  test("a burn can pay the chunk's lovelace to a payee other than the sponsor") {
    val (provider, o, _) = createSetup(burn = Burn.Tombstone)
    val _ = created(provider, o)
    submitOk(provider, honestAdd(provider, o, addr(5)))
    val held = chunkAt(provider, o)
    val before = lovelaceOf(utxosOf(provider, Bob))
    val tx = o.burn(
      utxosOf(provider, Alice),
      held,
      contractOf(o).script,
      ().toData,
      Alice.address,
      Alice.signer,
      payee = Some(Bob.address)
    )
    submitOk(provider, tx)
    assert(lovelaceOf(utxosOf(provider, Bob)) == before + held.output.value.coin.value)
    assert(provider.utxos.values.forall(!holds(_, o, chunk(addr(5)))))
  }

  test("the honest burn built by hand passes, so each negative differs in one change") {
    val (provider, o) = burnSetup(5)
    submitOk(provider, burnTx(provider, o, honestBurn(provider, o, 5)))
  }

  test("a burn in a Disabled family fails") {
    val (provider, o) = burnSetup(Seq(5), burn = Burn.Disabled)
    submitFails(
      provider,
      burnTx(provider, o, honestBurn(provider, o, 5)),
      "Burn: disabled for this family"
    )
  }

  test("burning two chunk tags at once fails") {
    val (provider, o) = burnSetup(5, 9)
    val shape = honestBurn(provider, o, 5)
    val second = chunkOf(provider, o, 9)
    val both = shape.copy(
      spent = shape.spent :+ (second -> Some(contractOf(o).script)),
      burned = shape.burned + (chunk(addr(9)) -> -1L)
    )
    submitFails(provider, burnTx(provider, o, both), "Burn: wrong tokens burned")
  }

  test("a UTxO at App with two tags of the family is locked: burning one or both fails") {
    val (_, o, _) = createSetup(burn = Burn.Tombstone)
    val v = contractOf(o).script
    val both = Input(genesisHash, 20) -> Output(
      contractAddress(v),
      Value.asset(o.policyId, chunk(addr(5)), 1L, Coin.ada(2)) +
        Value.asset(o.policyId, chunk(addr(9)), 1L),
      DatumOption.Inline(().toData)
    )
    val provider = newProvider(Map(both))
    val _ = created(provider, o)
    val one = BurnShape(
      k = addr(5),
      spent = Seq(Utxo(both) -> Some(v)),
      burned = Map(chunk(addr(5)) -> -1L),
      withdraw = Some(v)
    )
    submitFails(provider, burnTx(provider, o, one), "Ram: chunk tag not kept")
    // Minter refuses this burn too ("burning two chunk tags at once fails"); App refuses it first.
    val two = one.copy(burned = one.burned + (chunk(addr(9)) -> -1L))
    submitFails(provider, burnTx(provider, o, two), "Ram: chunk tag not kept")
  }

  test("a burn that also mints a token under the policy fails") {
    val (provider, o) = burnSetup(5)
    val shape = honestBurn(provider, o, 5)
    val extra = shape.copy(burned = shape.burned + (chunk(addr(9)) -> 1L))
    submitFails(provider, burnTx(provider, o, extra), "Burn: wrong tokens burned")
  }

  test("a burn naming another address than the tag it burns fails") {
    val (provider, o) = burnSetup(5)
    val shape = honestBurn(provider, o, 5)
    submitFails(provider, burnTx(provider, o, shape.copy(k = addr(6))), "Burn: wrong tokens burned")
  }

  test("a burn whose index points at an input without the tag fails") {
    val (provider, o) = burnSetup(5)
    val shape = honestBurn(provider, o, 5)
    submitFails(
      provider,
      burnTx(provider, o, shape.copy(wrongIndex = true)),
      "Burn: tag not held by a contract"
    )
  }

  test("a burn of a tag held at a key address fails") {
    val (_, o, _) = createSetup(burn = Burn.Tombstone)
    val faked = Input(genesisHash, 20) -> Output(
      Alice.address,
      Value.asset(o.policyId, chunk(addr(5)), 1L, Coin.ada(2))
    )
    val provider = newProvider(Map(faked))
    val _ = created(provider, o)
    val shape = BurnShape(
      k = addr(5),
      spent = Seq(Utxo(faked) -> None),
      burned = Map(chunk(addr(5)) -> -1L),
      withdraw = Some(contractOf(o).script)
    )
    submitFails(provider, burnTx(provider, o, shape), "Burn: tag not held by a contract")
  }

  test("a burn without the withdrawal of the contract that holds the tag fails") {
    val (provider, o) = burnSetup(5)
    val shape = honestBurn(provider, o, 5)
    submitFails(
      provider,
      burnTx(provider, o, shape.copy(withdraw = None)),
      "Burn: contract did not authorize"
    )
  }

  test("a burn authorized by another contract than the holder fails") {
    val (_, o, _) = createSetup(burn = Burn.Tombstone)
    val other = RamContract.applied(RamParams(o.policyId, PubKeyHash(Bob.addrKeyHash)))
    val faked = Input(genesisHash, 20) -> Output(
      contractAddress(other.withErrorTraces.script),
      Value.asset(o.policyId, chunk(addr(5)), 1L, Coin.ada(2)),
      ByteString.fromString("chunk").toData
    )
    val provider = newProvider(Map(faked))
    val _ = created(provider, o)
    val shape = BurnShape(
      k = addr(5),
      spent = Seq(Utxo(faked) -> Some(other.withErrorTraces.script)),
      burned = Map(chunk(addr(5)) -> -1L),
      withdraw = Some(contractOf(o).script),
      signers = Seq(Alice, Bob)
    )
    submitFails(provider, burnTx(provider, o, shape), "Burn: contract did not authorize")
  }

  test("a Tombstone burn that also spends an interval fails") {
    val (provider, o) = burnSetup(5)
    val shape = honestBurn(provider, o, 5)
    val interval = intervalOf(provider, o)
    submitFails(
      provider,
      burnTx(provider, o, shape.copy(alongside = Seq(interval))),
      "Interval: other boundary tokens in transaction"
    )
  }

  test("Bob cannot burn a chunk tag that Alice's contract holds") {
    val (provider, o) = burnSetup(5)
    val shape = honestBurn(provider, o, 5).copy(signers = Seq(Bob))
    submitFails(provider, burnTx(provider, o, shape), "Ram: admin did not sign")
  }

  test("burn refuses a UTxO that holds no chunk tag before building") {
    val (provider, o, _) = createSetup(burn = Burn.Tombstone)
    val _ = created(provider, o)
    val error = intercept[IllegalArgumentException] {
      o.burn(
        utxosOf(provider, Alice),
        intervalOf(provider, o),
        contractOf(o).script,
        ().toData,
        Alice.address,
        Alice.signer
      )
    }
    assert(error.getMessage.contains("must hold exactly one tag of the policy"))
  }

  test(
    "a Recycle burn takes the name out of its pool, and a later add through App mints it again"
  ) {
    val (provider, o, _) = createSetup(burn = Burn.Recycle)
    val _ = created(provider, o)
    submitOk(provider, honestAdd(provider, o, addr(5)))
    submitOk(provider, honestAdd(provider, o, addr(9)))
    val before = intervalOf(provider, o)
    val tx = o.burn(
      utxosOf(provider, Alice),
      chunkOf(provider, o, 5),
      contractOf(o).script,
      ().toData,
      Alice.address,
      Alice.signer,
      interval = Some(before)
    )
    submitOk(provider, tx)
    val after = intervalOf(provider, o)
    assert(datumOf(after).names == AddTest.pool(9))
    assert(after.output.value.assets == before.output.value.assets)
    assert(after.output.value.coin.value < before.output.value.coin.value)
    assert(provider.utxos.values.forall(!holds(_, o, chunk(addr(5)))))
    submitOk(provider, honestAdd(provider, o, addr(5)))
    assert(datumOf(intervalOf(provider, o)).names == AddTest.pool(5, 9))
    assert(utxosAt(provider, contractAddress(contractOf(o).script)).size == 2)
  }

  test("the honest Recycle burn built by hand passes, so each negative differs in one change") {
    val (provider, o) = burnSetup(Seq(5, 9), Burn.Recycle)
    submitOk(provider, burnTx(provider, o, honestRecycle(provider, o, 5)))
    assert(datumOf(intervalOf(provider, o)).names == AddTest.pool(9))
  }

  test("a Recycle burn that lowers the interval's lovelace to the ledger's minimum passes") {
    val (provider, o) = burnSetup(Seq(5), Burn.Recycle)
    val shape = honestRecycle(provider, o, 5)
    val (interval, written) = shape.recycled.get
    val floor = minAdaOf(written)
    assert(floor.value < interval.output.value.coin.value)
    val lowered = shape.copy(recycled =
      Some(interval -> SplitTest.withValue(written, Value(floor, written.value.assets)))
    )
    submitOk(provider, burnTx(provider, o, lowered))
    assert(intervalOf(provider, o).output.value.coin == floor)
  }

  test("a burn in a Recycle family that does not spend the interval fails") {
    val (provider, o) = burnSetup(Seq(5), Burn.Recycle)
    submitFails(
      provider,
      burnTx(provider, o, honestBurn(provider, o, 5)),
      "Interval: must hold exactly two boundary tokens"
    )
  }

  test("a Recycle burn that spends an interval whose range does not hold the address fails") {
    val (provider, o) = burnSetup(Seq(5), Burn.Recycle, faked(Faked(100, 200, AddTest.pool(5))))
    val other = intervalBetween(provider, o, BigInt(100), BigInt(200))
    val shape = honestRecycle(provider, o, 5).copy(recycled = Some(other -> other.output))
    submitFails(provider, burnTx(provider, o, shape), "Burn: address outside interval")
  }

  test("a Recycle burn that spends an interval without the address in its pool fails") {
    val (provider, o) = burnSetup(Seq(5), Burn.Recycle, faked(Faked(0, 200)))
    val other = intervalBetween(provider, o, BigInt(0), BigInt(200))
    val shape = honestRecycle(provider, o, 5).copy(recycled = Some(other -> other.output))
    submitFails(provider, burnTx(provider, o, shape), "Burn: address not in pool")
  }

  test("a Recycle burn that leaves the address in the pool fails") {
    val (provider, o) = burnSetup(Seq(5), Burn.Recycle)
    val shape = honestRecycle(provider, o, 5)
    val (interval, _) = shape.recycled.get
    val kept = SplitTest.withDatum(interval.output, datumOf(interval))
    submitFails(
      provider,
      burnTx(provider, o, shape.copy(recycled = Some(interval -> kept))),
      "Burn: pool not updated"
    )
  }

  test(
    "a Recycle burn of an interval whose datum names another tag policy fails, though it mints"
  ) {
    val others = Faked(100, 200, AddTest.pool(5), minter = Some(foreign))
    val (provider, o) = burnSetup(Seq(5), Burn.Recycle, faked(others))
    val other = intervalBetween(provider, o, BigInt(100), BigInt(200))
    val shape = honestRecycle(provider, o, 5)
      .copy(recycled = Some(other -> other.output), extra = AddTest.foreignMint)
    submitFails(provider, burnTx(provider, o, shape), "Burn: interval of another family")
  }

  test("a Recycle burn that puts another token into the interval fails") {
    val name = AssetName(ByteString.fromString("junk"))
    val seeded = Input(genesisHash, 30) ->
      Output(Alice.address, Value.asset(InitTest.foreignPolicy, name, 1L, Coin.ada(5)))
    val (provider, o) = burnSetup(Seq(5), Burn.Recycle, Map(seeded))
    // Alice's earlier transactions may have spent it into their change: find it again.
    val junk = utxosOf(provider, Alice)
      .find((_, out) => out.value.assets.assets.contains(InitTest.foreignPolicy))
      .get
    val shape = honestRecycle(provider, o, 5)
    val (interval, written) = shape.recycled.get
    val stuffed = SplitTest.withValue(
      written,
      written.value + Value.asset(InitTest.foreignPolicy, name, 1L)
    )
    val bad = shape.copy(
      spent = shape.spent :+ (Utxo(junk) -> None),
      recycled = Some(interval -> stuffed)
    )
    submitFails(
      provider,
      burnTx(provider, o, bad),
      "Interval: must hold exactly two boundary tokens"
    )
  }

  test("a burn and an add of the same name cannot share a transaction: Minter never runs") {
    val (provider, o) = burnSetup(Seq(5), Burn.Recycle)
    val v = contractOf(o).script
    val held = chunkOf(provider, o, 5)
    val interval = intervalOf(provider, o)
    // Burning Tag[k] (-1) and minting it again (+1) nets to no mint entry under Minter: the chunk
    // moves to a new UTxO at App and the interval keeps its pool, so Minter, the only script with a
    // redeemer to choose the transition, never runs, and Index refuses to let the interval go.
    val tx = TxBuilder(env, quarterEval)
      .spend(held, (_: Transaction) => ().toData, v)
      .spend(interval, (_: Transaction) => ().toData, o.indexScript)
      .output(interval.output)
      .payTo(contractAddress(v), held.output.value, ByteString.fromString("again").toData)
      .withdrawRewards(
        StakeAddress(env.network, StakePayload.Script(v.scriptHash)),
        Coin.zero,
        TwoArgumentPlutusScriptWitness.attached(v, ().toData)
      )
      .requireSignature(AddrKeyHash.fromByteString(Alice.addrKeyHash))
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitFails(provider, tx, "Index: no transition")
  }

  test("at threshold maxThreshold a Recycle burn of a name in a full root fits") {
    val t = SmttOffchain.maxThreshold
    val o = SmttOffchain(env, costing, params(Burn.Recycle, t))
    val v = contractOf(o).script
    val step = Names.MaxAddress / t
    val addresses = (BigInt(0) until t).map(i => Names.encode(i * step + 1))
    val root = Faked(0, Names.MaxAddress, OnchainList.from(addresses), Coin.ada(100))
    val k = addresses(1)
    val held = Input(genesisHash, 40) -> Output(
      contractAddress(v),
      Value.asset(o.policyId, chunk(k), 1L, Coin.ada(2)),
      ByteString.fromString("chunk").toData
    )
    val provider = newProvider(fakedUtxos(o, v.scriptHash, Seq(root)) + held)
    submitOk(provider, registered(provider, v))
    val interval = AddTest.intervalWithLower(provider, o, BigInt(0))
    val tx = o.burn(
      utxosOf(provider, Alice),
      Utxo(held),
      v,
      ().toData,
      Alice.address,
      Alice.signer,
      interval = Some(interval)
    )
    submitOk(provider, tx)
    assert(datumOf(AddTest.intervalWithLower(provider, o, BigInt(0))).names.length == t - 1)
  }

  test("burn refuses an interval in a Tombstone family and needs one in a Recycle family") {
    Seq(Burn.Tombstone -> true, Burn.Recycle -> false).foreach { (mode, withInterval) =>
      val (provider, o) = burnSetup(Seq(5), mode)
      val error = intercept[IllegalArgumentException] {
        o.burn(
          utxosOf(provider, Alice),
          chunkOf(provider, o, 5),
          contractOf(o).script,
          ().toData,
          Alice.address,
          Alice.signer,
          interval = Option.when(withInterval)(intervalOf(provider, o))
        )
      }
      assert(error.getMessage.contains("exactly in a Recycle family"), mode)
    }
  }

object BurnTest:
  /** One burn transaction, honest or with one change, built without running the scripts.
    *
    * @param spent
    *   the inputs spent besides the fee, each with the script it is spent from, if any; the first
    *   is the chunk the redeemer names
    * @param withdraw
    *   the contract whose zero withdrawal authorizes the burn, if any
    * @param wrongIndex
    *   whether the redeemer names the first other input instead of the chunk
    * @param alongside
    *   intervals spent from Index and written back unchanged
    * @param recycled
    *   the interval a [[Burn.Recycle]] burn spends and the output it writes, which the redeemer
    *   names; without it the redeemer names input and output 0
    */
  case class BurnShape(
      k: ByteString,
      spent: Seq[(Utxo, Option[Script.PlutusV3])],
      burned: Map[AssetName, Long],
      withdraw: Option[Script.PlutusV3],
      signers: Seq[Party] = Seq(Alice),
      wrongIndex: Boolean = false,
      alongside: Seq[Utxo] = Seq.empty,
      recycled: Option[(Utxo, TransactionOutput)] = None,
      extra: TxBuilder => TxBuilder = identity
  )

  /** A foreign tag policy, Alice's native script. */
  val foreign: PolicyId = InitTest.foreignPolicy

  /** A created [[Burn.Tombstone]] family with the addresses `ns` added. */
  def burnSetup(ns: Int*): (Emulator, SmttOffchain) = burnSetup(ns, burn = Burn.Tombstone)

  /** A created family of mode `burn` with the addresses `ns` added; the off-chain API returned
    * builds with [[TagFixture.quarterEval]], so a failing burn is built anyway.
    */
  def burnSetup(ns: Seq[Int], burn: Burn, extra: Utxos = Map.empty): (Emulator, SmttOffchain) =
    val (_, o, _) = createSetup(burn = burn)
    val provider = newProvider(extra)
    val _ = created(provider, o)
    ns.foreach(n => submitOk(provider, honestAdd(provider, o, addr(n))))
    (provider, offchain(o.params, quarterEval))

  /** The single chunk at App. */
  def chunkAt(provider: Emulator, o: SmttOffchain): Utxo =
    Utxo(utxosAt(provider, contractAddress(contractOf(o).script)).head)

  /** The chunk at App that holds the tag of address `n`. */
  def chunkOf(provider: Emulator, o: SmttOffchain, n: Int): Utxo =
    Utxo(utxosAt(provider, contractAddress(contractOf(o).script)).find { case (_, out) =>
      holds(out, o, chunk(addr(n)))
    }.get)

  /** Whether `out` holds the token `name` of the policy of `o`. */
  def holds(out: TransactionOutput, o: SmttOffchain, name: AssetName): Boolean =
    out.value.assets.assets.get(o.policyId).exists(_.contains(name))

  /** The lovelace of `utxos` together. */
  def lovelaceOf(utxos: Utxos): Long = utxos.values.map(_.value.coin.value).sum

  /** The honest burn of the tag of address `n`: App spends its chunk, the tag is burned, App
    * withdraws zero and Alice, its admin, signs.
    */
  def honestBurn(provider: Emulator, o: SmttOffchain, n: Int): BurnShape =
    val v = contractOf(o).script
    BurnShape(
      k = addr(n),
      spent = Seq(chunkOf(provider, o, n) -> Some(v)),
      burned = Map(chunk(addr(n)) -> -1L),
      withdraw = Some(v)
    )

  /** The burn transaction of `s`; the first signer pays. */
  def burnTx(
      provider: Emulator,
      o: SmttOffchain,
      s: BurnShape,
      evaluator: PlutusScriptEvaluator = quarterEval
  ): Transaction =
    val named = s.spent.head._1.input
    def redeemer(tx: Transaction): Data =
      val inputs = tx.body.value.inputs.toSeq
      val index = if s.wrongIndex then inputs.indexWhere(_ != named) else inputs.indexOf(named)
      val (intervalIn, intervalOut) = s.recycled.fold((0, 0)) { (u, out) =>
        (inputs.indexOf(u.input), tx.body.value.outputs.indexWhere(_.value == out))
      }
      MinterAction.Burn(s.k, BigInt(index), BigInt(intervalIn), BigInt(intervalOut)).toData
    val spent = s.spent.foldLeft(TxBuilder(env, evaluator)) {
      case (b, (u, Some(script))) => b.spend(u, (_: Transaction) => ().toData, script)
      case (b, (u, None))         => b.spend(u)
    }
    val withAlongside = s.alongside.foldLeft(spent)((b, u) =>
      b.spend(u, (_: Transaction) => ().toData, o.indexScript).output(u.output)
    )
    val withRecycled = s.recycled.fold(withAlongside)((u, out) =>
      withAlongside.spend(u, (_: Transaction) => ().toData, o.indexScript).output(out)
    )
    val minted = s.extra(withRecycled.mint(o.minterScript, s.burned, redeemer))
    val withdrawn = s.withdraw.fold(minted)(v =>
      minted.withdrawRewards(
        StakeAddress(env.network, StakePayload.Script(v.scriptHash)),
        Coin.zero,
        TwoArgumentPlutusScriptWitness.attached(v, ().toData)
      )
    )
    val payer = s.signers.head
    val required = s.signers.foldLeft(withdrawn)((b, p) =>
      b.requireSignature(AddrKeyHash.fromByteString(p.addrKeyHash))
    )
    s.signers
      .foldLeft(required.complete(utxosOf(provider, payer), payer.address))((b, p) =>
        b.sign(p.signer)
      )
      .transaction

  /** The honest [[Burn.Recycle]] burn of the tag of address `n`: [[honestBurn]], and the root
    * interval written back with the same value and `n` taken out of its pool.
    */
  def honestRecycle(provider: Emulator, o: SmttOffchain, n: Int): BurnShape =
    val interval = intervalOf(provider, o)
    val old = datumOf(interval)
    val written = Output(
      interval.output.address,
      interval.output.value,
      IntervalDatum(Pool.remove(addr(n), old.names), old.app, old.minter).toData
    )
    honestBurn(provider, o, n).copy(recycled = Some(interval -> written))

  /** The genesis UTxOs of `intervals` faked at Index's address of a [[Burn.Recycle]] family. */
  def faked(intervals: Faked*): Utxos =
    val o = offchain(params(Burn.Recycle), noEval)
    fakedUtxos(o, contractOf(o).script.scriptHash, intervals)

  /** The interval of the family `[lo, hi]`. */
  def intervalBetween(provider: Emulator, o: SmttOffchain, lo: BigInt, hi: BigInt): Utxo =
    Utxo(utxosAt(provider, o.intervalAddress(None)).find { case (_, out) =>
      Seq(lo, hi).forall(b =>
        out.value.assets.assets.get(o.indexId).exists(_.contains(InitTest.boundary(b)))
      )
    }.get)

  /** Skips the scripts with a fifth of the transaction budget each, for a burn that runs five. */
  val fifthEval: PlutusScriptEvaluator = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / 5,
      env.protocolParams.maxTxExecutionUnits.steps / 5
    )
  )

  /** The ledger's min-ADA of `out`. */
  def minAdaOf(out: TransactionOutput): Coin =
    MinCoinSizedTransactionOutput.computeMinAda(Sized(out), env.protocolParams)

  /** The registration of `v`'s stake credential, witnessed by its certify purpose. */
  def registered(provider: Emulator, v: Script.PlutusV3): Transaction =
    TxBuilder(env, costing)
      .registerStake(
        StakeAddress(env.network, StakePayload.Script(v.scriptHash)),
        TwoArgumentPlutusScriptWitness.attached(v, ().toData)
      )
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
