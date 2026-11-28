package smtt.onchain

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{Address, StakeAddress, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.cardano.txbuilder.{NativeScriptWitness, TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.compiler.Options
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.testing.kit.TestUtil
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import scalus.utils.await

/** The duties of [[SmttApp]], on [[TestApp]]: every refusal of the base class with its exact
  * message, and the paths it lets through to the hooks.
  */
class SmttAppTest extends AnyFunSuite:
  import SmttAppTest.{*, given}

  test("an add whose one tag goes to the app runs mayCreate, which accepts it") {
    val (provider, _) = withState()
    submitOk(
      provider,
      build(
        provider,
        mint = Map(chunk -> 1L),
        outs = Seq(toV(tag(chunk))),
        withdraw = Some(TestApp.Mint)
      )
    )
  }

  test("an add that mayCreate refuses fails") {
    val (provider, _) = withState()
    submitFails(
      provider,
      build(
        provider,
        mint = Map(chunk -> 1L),
        outs = Seq(toV(tag(chunk))),
        withdraw = Some(BigInt(0))
      ),
      "App: refused"
    )
  }

  test("a withdrawal from the app that mints or burns nothing fails") {
    val (provider, _) = withState()
    submitFails(provider, build(provider, withdraw = Some(TestApp.Mint)), "App: wrong tag minted")
  }

  test("an add that mints two tags of the family fails") {
    val (provider, _) = withState()
    submitFails(
      provider,
      build(
        provider,
        mint = Map(chunk -> 1L, other -> 1L),
        outs = Seq(toV(tag(chunk)), toV(tag(other))),
        withdraw = Some(TestApp.Mint)
      ),
      "App: wrong tag minted"
    )
  }

  test("an add that mints two units of one tag fails") {
    val (provider, _) = withState()
    submitFails(
      provider,
      build(
        provider,
        mint = Map(chunk -> 2L),
        outs = Seq(toV(tag(chunk, quantity = 2))),
        withdraw = Some(TestApp.Mint)
      ),
      "App: wrong tag minted"
    )
  }

  test("an add without one output that holds exactly its tag fails") {
    val (provider, _) = withState(atAlice = Seq(tag(chunk)))
    submitFails(
      provider,
      build(
        provider,
        mint = Map(chunk -> 1L),
        outs = Seq(toV(tag(chunk, quantity = 2))),
        wallet = true,
        withdraw = Some(TestApp.Mint)
      ),
      "App: wrong chunk output"
    )
  }

  test("an add whose chunk output also holds another tag of the family fails") {
    val (provider, _) = withState(atAlice = Seq(tag(other)))
    submitFails(
      provider,
      build(
        provider,
        mint = Map(chunk -> 1L),
        outs = Seq(toV(tag(chunk) + tag(other, ada = 0))),
        wallet = true,
        withdraw = Some(TestApp.Mint)
      ),
      "App: chunk holds several tags"
    )
  }

  test("an add that pays two tags of the family to another output at the app fails") {
    val (provider, _) = withState(atAlice = Seq(tag(other) + tag(third, ada = 0)))
    submitFails(
      provider,
      build(
        provider,
        mint = Map(chunk -> 1L),
        outs = Seq(toV(tag(chunk)), toV(tag(other) + tag(third, ada = 0))),
        wallet = true,
        withdraw = Some(TestApp.Mint)
      ),
      "App: chunk holds several tags"
    )
  }

  test("an add that also pays a token of another policy to the app fails") {
    val (provider, _) = withState()
    submitFails(
      provider,
      build(
        provider,
        mint = Map(chunk -> 1L),
        outs = Seq(toV(tag(chunk))),
        withdraw = Some(TestApp.Mint),
        foreign = true
      ),
      "App: foreign token at the app"
    )
  }

  test("an add that pays the token of another policy elsewhere passes") {
    val (provider, _) = withState()
    submitOk(
      provider,
      build(
        provider,
        mint = Map(chunk -> 1L),
        outs = Seq(toV(tag(chunk))),
        withdraw = Some(TestApp.Mint),
        foreign = true,
        foreignTo = Alice.address
      )
    )
  }

  test("a burn of the tag of one chunk input runs mayBurn, which accepts it") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)))
    submitOk(
      provider,
      build(
        provider,
        spends = Seq(locked.head -> BigInt(0)),
        mint = Map(chunk -> -1L),
        withdraw = Some(TestApp.Mint)
      )
    )
  }

  test("a burn that mayBurn refuses fails") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)))
    submitFails(
      provider,
      build(
        provider,
        spends = Seq(locked.head -> BigInt(0)),
        mint = Map(chunk -> -1L),
        withdraw = Some(BigInt(0))
      ),
      "App: refused"
    )
  }

  test("a burn without one input that holds exactly its tag fails") {
    val (provider, _) = withState(atAlice = Seq(tag(chunk, quantity = 2)))
    submitFails(
      provider,
      build(
        provider,
        mint = Map(chunk -> -1L),
        outs = Seq(Output(Alice.address, tag(chunk))),
        wallet = true,
        withdraw = Some(TestApp.Mint)
      ),
      "App: wrong chunk input"
    )
  }

  test("a spend of a chunk whose tag the transaction burns needs no hook") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)))
    submitOk(
      provider,
      build(provider, spends = Seq(locked.head -> BigInt(0)), mint = Map(chunk -> -1L))
    )
  }

  test("a chunk spent back with the same tokens and more lovelace runs mayUpdate") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)))
    submitOk(
      provider,
      build(
        provider,
        spends = Seq(locked.head -> TestApp.Update),
        outs = Seq(toV(tag(chunk, ada = 6)))
      )
    )
  }

  test("a chunk spent back that mayUpdate refuses fails") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)))
    submitFails(
      provider,
      build(provider, spends = Seq(locked.head -> BigInt(0)), outs = Seq(toV(tag(chunk)))),
      "App: chunk not kept"
    )
  }

  test(
    "a chunk spent back to its full address with the same tokens and less lovelace is an update"
  ) {
    val (provider, locked) = withState(atV = Seq(tag(chunk)))
    submitOk(
      provider,
      build(
        provider,
        spends = Seq(locked.head -> TestApp.Update),
        outs = Seq(toV(tag(chunk, ada = 4)))
      )
    )
  }

  test("a chunk spent back with the same tokens and less lovelace does not leave") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)))
    submitFails(
      provider,
      build(
        provider,
        spends = Seq(locked.head -> TestApp.Leave),
        outs = Seq(toV(tag(chunk, ada = 4)))
      ),
      "App: chunk not kept"
    )
  }

  test("a chunk tag sent to another address is a leave, never an update") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)))
    val away = Seq(Output(Alice.address, tag(chunk)))
    submitFails(
      provider,
      build(provider, spends = Seq(locked.head -> TestApp.Update), outs = away),
      "App: chunk not kept"
    )
    submitOk(provider, build(provider, spends = Seq(locked.head -> TestApp.Leave), outs = away))
  }

  test("a chunk tag sent to the app under another staking part is a leave, never an update") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)))
    val staked = Address(
      env.network,
      Credential.ScriptHash(app.script.scriptHash),
      Credential.ScriptHash(app.script.scriptHash)
    )
    val moved = Seq(Output(staked, tag(chunk), DatumOption.Inline(().toData)))
    submitFails(
      provider,
      build(provider, spends = Seq(locked.head -> TestApp.Update), outs = moved),
      "App: chunk not kept"
    )
    submitOk(provider, build(provider, spends = Seq(locked.head -> TestApp.Leave), outs = moved))
  }

  test("a chunk written back to the app with another tag of the family fails, also as a leave") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)), atAlice = Seq(tag(other)))
    val more = Seq(toV(tag(chunk) + tag(other, ada = 0)))
    Seq(TestApp.Update, TestApp.Leave).foreach { redeemer =>
      submitFails(
        provider,
        build(provider, spends = Seq(locked.head -> redeemer), outs = more, wallet = true),
        "App: chunk holds several tags"
      )
    }
  }

  test("a chunk tag that leaves to a wallet beside another tag of the family is a leave") {
    val (provider, locked) = withState(atV = Seq(tag(chunk)), atAlice = Seq(tag(other)))
    val away = Seq(Output(Alice.address, tag(chunk) + tag(other, ada = 0)))
    submitOk(
      provider,
      build(provider, spends = Seq(locked.head -> TestApp.Leave), outs = away, wallet = true)
    )
  }

  test("a UTxO at the app with two tags of the family is never spent, even if both are burned") {
    val both = tag(chunk) + tag(other, ada = 0)
    val (provider, locked) = withState(atV = Seq(both))
    submitFails(
      provider,
      build(
        provider,
        spends = Seq(locked.head -> TestApp.Leave),
        mint = Map(chunk -> -1L),
        outs = Seq(toV(tag(other)))
      ),
      "App: chunk not kept"
    )
    submitFails(
      provider,
      build(
        provider,
        spends = Seq(locked.head -> TestApp.Leave),
        mint = Map(chunk -> -1L, other -> -1L)
      ),
      "App: chunk not kept"
    )
  }

  test("a UTxO at the app without a tag of the family is spent only when maySpendOther accepts") {
    val (provider, locked) = withState(atV = Seq(Value.ada(5)))
    submitFails(
      provider,
      build(provider, spends = Seq(locked.head -> TestApp.Update)),
      "App: refused"
    )
    submitOk(provider, build(provider, spends = Seq(locked.head -> TestApp.Other)))
  }

  test("the registration of the app's stake credential is accepted, nothing else") {
    val (provider, _) = withState()
    submitFails(
      provider,
      certificate(provider, _.delegateVoteToDRep(stakeAddress, DRep.AlwaysAbstain, withdrawal(0))),
      "App: certificate refused"
    )
    submitFails(
      provider,
      certificate(provider, _.deregisterStake(stakeAddress, withdrawal(0))),
      "App: certificate refused"
    )
  }

  test("the app run for any other purpose fails") {
    val (provider, _) = withState()
    val tx = TxBuilder(env, noEval)
      .mint(app.script, Map(chunk -> 1L), BigInt(0).toData)
      .complete(provider.findUtxos(Alice.address).await().toOption.get, Alice.address)
      .sign(Alice.signer)
      .transaction
    submitFails(provider, tx, "SmttApp: purpose refused")
  }

object SmttAppTest:
  given env: CardanoInfo = TestUtil.testEnvironment
  private given Options = Options.release

  /** The family of the tests: a native script Alice signs, so a test mints and burns by hand. */
  private val minterScript =
    Script.Native(Timelock.Signature(AddrKeyHash.fromByteString(Alice.addrKeyHash)))
  private val policy = minterScript.scriptHash

  /** Another policy Alice signs: its tokens are foreign to the family. */
  private val foreignScript = Script.Native(
    Timelock.AllOf(IndexedSeq(Timelock.Signature(AddrKeyHash.fromByteString(Alice.addrKeyHash))))
  )

  val chunk: AssetName = AssetName(ByteString.fromHex("01" + "00" * 30 + "07"))
  val other: AssetName = AssetName(ByteString.fromHex("01" + "00" * 30 + "08"))
  val third: AssetName = AssetName(ByteString.fromHex("01" + "00" * 30 + "09"))

  /** The test app applied to the family's policy, with error traces. */
  val app: PlutusV3[Data => Unit] =
    PlutusV3.compile(TestApp.validate)(policy.toData).withErrorTraces

  private val appAddress: Address = app.address(env.network)
  val stakeAddress: StakeAddress =
    StakeAddress(env.network, StakePayload.Script(app.script.scriptHash))

  /** The witness of the app's reward or certify purpose, with `redeemer`. */
  def withdrawal(redeemer: BigInt): TwoArgumentPlutusScriptWitness =
    TwoArgumentPlutusScriptWitness.attached(app.script, redeemer.toData)

  /** Builds without running the scripts, a third of the budget each, so failing ones are built. */
  val noEval: PlutusScriptEvaluator = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / 3,
      env.protocolParams.maxTxExecutionUnits.steps / 3
    )
  )

  /** Lovelace and `quantity` of the family's tag `name`. */
  def tag(name: AssetName, ada: Long = 5, quantity: Long = 1): Value =
    Value.asset(policy, name, quantity, Coin.ada(ada))

  /** An output at the app's address, with a unit datum. */
  def toV(value: Value): TransactionOutput =
    Output(appAddress, value, DatumOption.Inline(().toData))

  private def utxosAt(provider: Emulator, address: Address): Utxos =
    provider.findUtxos(address).await().toOption.get

  private def familyTokens(value: Value): Map[AssetName, Long] =
    value.assets.assets.getOrElse(policy, Map.empty).toMap

  /** A new emulator with the app's stake credential registered, `atV` at the app and `atAlice` in
    * Alice's wallet, the family's tokens minted by hand. Returns the UTxOs at the app.
    */
  def withState(atV: Seq[Value] = Nil, atAlice: Seq[Value] = Nil): (Emulator, Seq[Utxo]) =
    val provider = Emulator(
      initialUtxos = Map(
        Input(genesisHash, 0) -> Output(Alice.address, Value.ada(10_000)),
        Input(genesisHash, 1) -> Output(Bob.address, Value.ada(10_000))
      )
    )
    val minted = (atV ++ atAlice).map(familyTokens).foldLeft(Map.empty[AssetName, Long]) {
      (sum, m) => m.foldLeft(sum)((s, kv) => s.updated(kv._1, s.getOrElse(kv._1, 0L) + kv._2))
    }
    val registered = TxBuilder(env, noEval).registerStake(stakeAddress, withdrawal(0))
    val withMint =
      if minted.isEmpty then registered
      else registered.mint(policy, minted, NativeScriptWitness.attached(minterScript))
    val tx = (atV.map(toV) ++ atAlice.map(v => Output(Alice.address, v)))
      .foldLeft(withMint)(_.output(_))
      .complete(utxosAt(provider, Alice.address), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(provider, tx)
    (provider, utxosAt(provider, appAddress).toSeq.map(Utxo(_)))

  /** A transaction of Alice: spends `spends` at the app, each with its spend redeemer, and, with
    * `wallet`, her UTxOs that hold tokens of the family; mints `mint` of the family; writes
    * `outs`; withdraws zero from the app with the redeemer `withdraw`; with `foreign`, mints one
    * token of another policy and pays it to `foreignTo`.
    */
  def build(
      provider: Emulator,
      spends: Seq[(Utxo, BigInt)] = Nil,
      mint: Map[AssetName, Long] = Map.empty,
      outs: Seq[TransactionOutput] = Nil,
      wallet: Boolean = false,
      withdraw: Option[BigInt] = None,
      foreign: Boolean = false,
      foreignTo: Address = appAddress
  ): Transaction =
    val own = utxosAt(provider, Alice.address)
    val start = spends.foldLeft(TxBuilder(env, noEval))((b, s) => b.spend(s._1, s._2, app))
    val spent =
      if wallet then start.spend(own.filter((_, out) => familyTokens(out.value).nonEmpty))
      else start
    val minted =
      if mint.isEmpty then spent
      else spent.mint(policy, mint, NativeScriptWitness.attached(minterScript))
    val withForeign =
      if !foreign then minted
      else
        minted
          .mint(
            foreignScript.scriptHash,
            Map(chunk -> 1L),
            NativeScriptWitness.attached(foreignScript)
          )
          .output(
            Output(
              foreignTo,
              Value.asset(foreignScript.scriptHash, chunk, 1L, Coin.ada(2)),
              DatumOption.Inline(().toData)
            )
          )
    val written = outs.foldLeft(withForeign)(_.output(_))
    val withdrawn =
      withdraw.fold(written)(r => written.withdrawRewards(stakeAddress, Coin.zero, withdrawal(r)))
    withdrawn
      .complete(own.filter((_, out) => familyTokens(out.value).isEmpty), Alice.address)
      .sign(Alice.signer)
      .transaction

  /** Alice submits one certificate step of the app's stake credential. */
  def certificate(provider: Emulator, step: TxBuilder => TxBuilder): Transaction =
    step(TxBuilder(env, noEval))
      .complete(utxosAt(provider, Alice.address), Alice.address)
      .sign(Alice.signer)
      .transaction

  def submitOk(provider: Emulator, tx: Transaction): Unit =
    provider.submit(tx).await() match
      case Left(e)  => throw AssertionError(s"submit failed: $e")
      case Right(_) => ()

  /** The transaction is refused and the script log of the refusal holds `message`. */
  def submitFails(provider: Emulator, tx: Transaction, message: String): Unit =
    provider.submit(tx).await() match
      case Left(e) =>
        if !e.toString.contains(message) then throw AssertionError(s"expected '$message' in: $e")
      case Right(_) =>
        throw AssertionError(s"expected a refusal with '$message', but the transaction passed")
