package smtt

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{Address, StakeAddress, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.cardano.onchain.plutus.v3.{TxId, TxOutRef}
import scalus.cardano.txbuilder.{NativeScriptWitness, TxBuilder}
import scalus.testing.kit.Party.Alice
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import scalus.utils.await
import smtt.TagFixture.{*, given}
import smtt.offchain.{AppAuth, SmttClient, SmttOffchain}
import smtt.onchain.{
  Burn,
  FamilyRules,
  IndexAction,
  IndexParams,
  IntervalDatum,
  MinterParams,
  Names
}

class InitTest extends AnyFunSuite:
  import InitTest.*

  test("IndexParams.of takes the seed as a ledger input, the inverse of seedInput") {
    val input = Input(genesisHash, 7)
    val p = IndexParams.of(input, FamilyRules(32, Burn.Tombstone))
    assert(
      p == IndexParams(TxOutRef(TxId(genesisHash), BigInt(7)), FamilyRules(32, Burn.Tombstone))
    )
    assert(SmttOffchain(env, noEval, p).seedInput == input)
    assert(IndexParams.of(seedInput, FamilyRules(4, Burn.Disabled)) == params())
  }

  test("Minter is applied to Index's policy id and the rules of the family") {
    val o = SmttOffchain(env, noEval, params(Burn.Recycle, BigInt(9)))
    assert(o.minterParams == MinterParams(o.indexId, FamilyRules(9, Burn.Recycle)))
    assert(o.policyId == MinterContract.compiled(o.minterParams.toData).script.scriptHash)
    assert(o.indexId == IndexContract.compiled(o.params.toData).script.scriptHash)
    assert(o.policyId != o.indexId)
  }

  test("create leaves one interval with the two root boundaries and an empty pool") {
    val (provider, o, _) = createSetup()
    val tx = created(provider, o)
    val intervals = utxosAt(provider, o.intervalAddress(None)).toSeq
    assert(intervals.size == 1)
    val (_, out) = intervals.head
    assert(out.value.assets.assets.keySet == Set(o.indexId))
    assert(out.value.assets.assets(o.indexId) == rootTokens.toMap)
    assert(out.scriptRef.isEmpty)
    val datum = out.inlineDatum.get.to[IntervalDatum]
    assert(datum == IntervalDatum(OnchainList.Nil, contractOf(o).script.scriptHash, o.policyId))
    assert(tx.body.value.certificates.toSeq.exists {
      case Certificate.RegCert(Credential.ScriptHash(h), Some(_)) =>
        h == contractOf(o).script.scriptHash
      case _ => false
    })
  }

  test(
    "create registers the stake credential of App: an add, which withdraws from App, then succeeds"
  ) {
    val (provider, o, _) = createSetup()
    val _ = created(provider, o)
    val v = contractOf(o).script
    val client = SmttClient(provider, o, v, Alice.address, Alice.signer, verified = true)
    val added = client
      .addRaw(ByteString.fromArray(Array.fill(32)(7.toByte)), ().toData, AppAuth(().toData))
      .await()
    assert(added.isRight, added)
    val withdrawn = provider.appliedTxLog.last.tx.body.value.withdrawals.toSeq
      .flatMap(_.withdrawals.keys)
      .map(_.address)
    assert(withdrawn == Seq(StakeAddress(env.network, StakePayload.Script(v.scriptHash))))
  }

  test("create keeps the staking part chosen for the interval") {
    val (provider, o, _) = createSetup()
    val stake = Some(StakePayload.Script(contractOf(o).script.scriptHash))
    submitOk(
      provider,
      o.create(utxosOf(provider, Alice), contractOf(o).script, stake, Alice.address, Alice.signer)
    )
    assert(utxosAt(provider, o.intervalAddress(stake)).size == 1)
    assert(utxosAt(provider, o.intervalAddress(None)).isEmpty)
  }

  test("a second Init of the same family is refused: the seed is already spent") {
    val (provider, o, uncosted) = createSetup()
    val before = utxosOf(provider, Alice)
    submitOk(provider, o.create(before, contractOf(o).script, None, Alice.address, Alice.signer))
    val again =
      uncosted.create(before, contractOf(o).script, None, Alice.address, Alice.signer)
    assert(provider.submit(again).await().isLeft)
    val names = provider.ledgerFailures(again).flatMap(TransactionException.ledgerNames)
    assert(names.exists(_.contains("BadInputs")), s"ledger failures: $names")
  }

  test("Init minting a third token fails") {
    val (provider, _, uncosted) = createSetup()
    val extra = boundary(BigInt(5))
    val shape = honest(uncosted).copy(
      minted = rootTokens :+ (extra -> 1L),
      extraOutputs = Seq(
        Output(Alice.address, Value.asset(uncosted.indexId, extra, 1L, Coin.ada(2)))
      )
    )
    submitFails(provider, initTx(provider, uncosted, shape), "Init: wrong tokens minted")
  }

  test("Init minting a root boundary twice fails") {
    val (provider, _, uncosted) = createSetup()
    val shape = honest(uncosted).copy(minted = Seq(rootTokens.head, rootTokens(1)._1 -> 2L))
    submitFails(provider, initTx(provider, uncosted, shape), "Init: wrong tokens minted")
  }

  test("Init with a non-empty pool fails") {
    val (provider, _, uncosted) = createSetup()
    val pool = OnchainList.Cons(Names.encode(BigInt(5)), OnchainList.Nil)
    val shape =
      honest(uncosted).copy(datum = Some(IntervalDatum(pool, someContract, someContract).toData))
    submitFails(provider, initTx(provider, uncosted, shape), "Init: pool not empty")
  }

  test("Init appending a field to the interval datum fails") {
    val (provider, _, uncosted) = createSetup()
    val longer = IntervalDatum(OnchainList.Nil, someContract, someContract).toData match
      case Data.Constr(tag, fields) => Data.Constr(tag, fields :+ Data.I(7))
      case other                    => other
    val shape = honest(uncosted).copy(datum = Some(longer))
    submitFails(provider, initTx(provider, uncosted, shape), "Init: interval datum not canonical")
  }

  test("Init with a reference script on the interval fails") {
    val (provider, _, uncosted) = createSetup()
    val shape = honest(uncosted).copy(scriptRef = Some(ScriptRef(uncosted.indexScript)))
    submitFails(
      provider,
      initTx(provider, uncosted, shape),
      "Interval: reference script not allowed"
    )
  }

  test("Init with threshold 3 fails on-chain") {
    val (provider, _, uncosted) = createSetup(threshold = BigInt(3))
    submitFails(provider, initTx(provider, uncosted, honest(uncosted)), "Init: threshold below 4")
  }

  test("create refuses threshold 3 before building") {
    val (provider, o, _) = createSetup(threshold = BigInt(3))
    val e = intercept[IllegalArgumentException](
      o.create(utxosOf(provider, Alice), contractOf(o).script, None, Alice.address, Alice.signer)
    )
    assert(e.getMessage.contains("Init: threshold below 4"))
  }

  test("create refuses a sponsor whose only UTxO is the seed: nothing is left for collateral") {
    val (provider, o, _) = createSetup()
    val seedOnly = utxosOf(provider, Alice).filter((input, _) => input == seedInput)
    val e = intercept[IllegalArgumentException](
      o.create(seedOnly, contractOf(o).script, None, Alice.address, Alice.signer)
    )
    assert(e.getMessage.contains("create: no UTxO for collateral besides the seed"))
  }

  test("Init without spending the seed fails") {
    val (provider, _, uncosted) = createSetup()
    val shape = honest(uncosted).copy(spendSeed = false)
    submitFails(provider, initTx(provider, uncosted, shape), "Init: seed not spent")
  }

  test("the release script, without traces, also refuses an Init without the seed") {
    val provider = newProvider()
    val release = SmttOffchain(env, noEval, params())
    val shape = honest(release).copy(spendSeed = false)
    assert(provider.submit(initTx(provider, release, shape)).await().isLeft)
    submitOk(provider, initTx(provider, release, honest(release)))
  }

  test("Init paying the interval outside Index fails") {
    val (provider, _, uncosted) = createSetup()
    val shape = honest(uncosted).copy(address = Alice.address)
    submitFails(
      provider,
      initTx(provider, uncosted, shape),
      "Init: interval not at the index"
    )
  }

  test("Init with no inline datum on the interval fails") {
    val (provider, _, uncosted) = createSetup()
    val shape = honest(uncosted).copy(datum = None)
    submitFails(provider, initTx(provider, uncosted, shape), "Interval: datum not inline")
  }

  test("Init splitting the root boundaries across two UTxOs fails") {
    val (provider, _, uncosted) = createSetup()
    val (lo, hi) = (rootTokens.head._1, rootTokens(1)._1)
    val shape = honest(uncosted).copy(
      value = Value.asset(uncosted.indexId, lo, 1L, Coin.ada(2)),
      extraOutputs = Seq(
        Output(
          uncosted.intervalAddress(None),
          Value.asset(uncosted.indexId, hi, 1L, Coin.ada(2)),
          IntervalDatum(OnchainList.Nil, someContract, someContract).toData
        )
      )
    )
    submitFails(
      provider,
      initTx(provider, uncosted, shape),
      "Interval: must hold exactly two boundary tokens"
    )
  }

  test("Init with a foreign token in the interval fails") {
    val (provider, _, uncosted) = createSetup()
    val junk = AssetName(ByteString.fromString("junk"))
    val honestShape = honest(uncosted)
    val shape = honestShape.copy(
      value = honestShape.value + Value.asset(foreignPolicy, junk, 1L),
      foreignMint = Some(junk)
    )
    submitFails(
      provider,
      initTx(provider, uncosted, shape),
      "Interval: must hold exactly two boundary tokens"
    )
  }

  test("the honest Init built by hand passes, so each negative differs in one change") {
    val (provider, _, uncosted) = createSetup()
    submitOk(provider, initTx(provider, uncosted, honest(uncosted)))
  }

  test("spending a UTxO at Index's address whose datum names Minter, without a mint, fails") {
    val (provider, _, uncosted) = createSetup()
    val datum = IntervalDatum(OnchainList.Nil, someContract, uncosted.policyId).toData
    submitFails(provider, junkSpend(provider, uncosted, datum), "Index: no transition")
  }

object InitTest:
  /** The asset name of the boundary at `n`. */
  def boundary(n: BigInt): AssetName = AssetName(Names.boundaryName(n))

  /** The two root boundaries, in ledger order. */
  val rootTokens: Seq[(AssetName, Long)] =
    Seq(boundary(BigInt(0)) -> 1L, boundary(Names.MaxAddress) -> 1L)

  /** A native script Alice signs: a foreign policy for junk tokens, a stand-in App hash, and a
    * policy that mints beside a transition of the family.
    */
  val aliceScript: Script.Native =
    Script.Native(Timelock.Signature(AddrKeyHash.fromByteString(Alice.addrKeyHash)))
  val foreignPolicy: PolicyId = aliceScript.scriptHash
  val someContract: ByteString = aliceScript.scriptHash

  /** One Init transaction, honest or with one change, built without running the scripts. */
  case class InitShape(
      minted: Seq[(AssetName, Long)],
      address: Address,
      value: Value,
      datum: Option[Data],
      scriptRef: Option[ScriptRef] = None,
      extraOutputs: Seq[TransactionOutput] = Seq.empty,
      spendSeed: Boolean = true,
      foreignMint: Option[AssetName] = None
  )

  /** The honest Init of `o`: the two roots minted to one interval with an empty pool. */
  def honest(o: SmttOffchain): InitShape = InitShape(
    minted = rootTokens,
    address = o.intervalAddress(None),
    value = Value.assets(Map(o.indexId -> rootTokens.toMap), Coin.ada(2)),
    datum = Some(IntervalDatum(OnchainList.Nil, someContract, someContract).toData)
  )

  /** Locks 5 ADA at Index's address with `datum`, then spends it under Index with no mint. */
  def junkSpend(provider: Emulator, o: SmttOffchain, datum: Data): Transaction =
    val lock = TxBuilder(env, noEval)
      .payTo(o.intervalAddress(None), Value.ada(5), datum)
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(provider, lock)
    val junk = Utxo(utxosAt(provider, o.intervalAddress(None)).head)
    TxBuilder(env, noEval)
      .spend(junk, (), o.indexScript)
      .payTo(Alice.address, Value.ada(5))
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction

  /** One Init transaction under Index from `s`, built without running the scripts. */
  def initTx(provider: Emulator, o: SmttOffchain, s: InitShape): Transaction =
    val interval = Output(s.address, s.value, s.datum.map(DatumOption.Inline(_)), s.scriptRef)
    def redeemer(tx: Transaction): Data =
      val index = tx.body.value.outputs.indexWhere { o2 =>
        o2.value.address == s.address && o2.value.value.assets.assets.contains(o.indexId)
      }
      IndexAction.Init(BigInt(index)).toData
    val alice = utxosOf(provider, Alice)
    val withSeed =
      if s.spendSeed then TxBuilder(env, noEval).spend(Utxo(seedInput, alice(seedInput)))
      else TxBuilder(env, noEval)
    val minted = withSeed.mint(o.indexScript, s.minted.toMap, redeemer)
    val withForeign = s.foreignMint.fold(minted) { name =>
      minted.mint(foreignPolicy, Map(name -> 1L), NativeScriptWitness.attached(aliceScript))
    }
    s.extraOutputs
      .foldLeft(withForeign.output(interval))(_.output(_))
      .complete(if s.spendSeed then alice else alice - seedInput, Alice.address)
      .sign(Alice.signer)
      .transaction
