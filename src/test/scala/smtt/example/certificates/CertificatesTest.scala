package smtt.example.certificates

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.Future

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{
  Address,
  Pointer,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart,
  StakeAddress,
  StakePayload
}
import scalus.cardano.ledger.{Certificate as _, *}
import scalus.cardano.node.{Emulator, NodeSubmitError, UtxoQueryError}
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
import scalus.uplc.builtin.{Builtins, ByteString, Data}
import scalus.utils.await
import smtt.AddTest.{chunk, datumOf}
import smtt.BurnTest.holds
import smtt.ClientTest.{Interposed, ok}
import smtt.InitTest
import smtt.TagFixture.{*, given}
import smtt.example.certificates.onchain.*
import smtt.offchain.SmttClient.NotVerified
import smtt.offchain.{SmttClient, SmttError, SmttOffchain}
import smtt.onchain.{Burn, FamilyRules, IndexParams, IntervalDatum, MinterAction, Pool}

class CertificatesTest extends AnyFunSuite:
  import CertificatesTest.*

  test("an issue mints the tag to the contract with the certificate, and verify finds it there") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    val held = ok(s.certificates.verify(certificate).await()).get
    assert(held.output.address == s.contractAt)
    assert(held.output.inlineDatum.contains(certificate.toData))
    assert(holds(held.output, s.o, chunk(s.k)))
    assert(datumOf(ok(s.client.intervalOf(s.k).await())).names.asScala == Seq(s.k))
  }

  test("a delivery moves the tag to the subject with its certificate, and verify follows it") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    val result = s.certificates.deliver(certificate).await()
    assert(result.isRight, result)
    val held = ok(s.certificates.verify(certificate).await()).get
    assert(held.output.address == subject)
    assert(held.output.inlineDatum.contains(certificate.toData))
    assert(holds(held.output, s.o, chunk(s.k)))
    assert(utxosAt(s.provider, s.contractAt).isEmpty)
  }

  test("after delivery, a holder that rewrites the datum leaves the original claim proved") {
    val s = Setup()
    s.delivered()
    val held = ok(s.certificates.verify(certificate).await()).get
    submitOk(s.provider, s.moveTx(held, Dave.address, Some(forged.toData)))
    val moved = ok(s.certificates.verify(certificate).await()).get
    assert(moved.output.address == Dave.address)
    assert(moved.output.inlineDatum.contains(forged.toData))
    assert(holds(moved.output, s.o, chunk(s.k)))
  }

  test("a forged certificate, with another claim or another subject, does not verify") {
    val s = Setup()
    s.delivered()
    val held = ok(s.certificates.verify(certificate).await()).get
    submitOk(s.provider, s.moveTx(held, Charles.address, Some(forged.toData)))
    assert(s.certificates.verify(forged).await() == Right(None))
    val elsewhere = certificate.copy(subject = CertificatesClient.plutusAddress(Dave.address))
    assert(s.certificates.verify(elsewhere).await() == Right(None))
  }

  test("a certificate delivered once is refused by the client a second time") {
    val s = Setup()
    s.delivered()
    val again = s.certificates.deliver(certificate).await()
    assert(again == Left(SmttError.Refused("the certificate was delivered already")))
  }

  test("the same certificate again fails: the client sees the name taken, the chain refuses it") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    assert(s.certificates.issue(certificate).await() == Left(SmttError.AddressTaken(s.k)))
    submitFails(s.provider, s.issueTx(), "Add: address already minted")
  }

  test("a burn of a certificate at the contract fails: the family is Disabled") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    val held = ok(s.certificates.verify(certificate).await()).get
    def burn(tx: Transaction): Data =
      MinterAction.Burn(s.k, BigInt(tx.body.value.inputs.toSeq.indexOf(held.input)), 0, 0).toData
    val tx = TxBuilder(env, quarterEval)
      .spend(held, ().toData, s.script)
      .mint(s.uncosted.minterScript, Map(chunk(s.k) -> -1L), burn)
      .withdrawRewards(
        StakeAddress(env.network, StakePayload.Script(s.script.scriptHash)),
        Coin.zero,
        TwoArgumentPlutusScriptWitness.attached(s.script, ().toData)
      )
      .requireSignatures(Set(Alice.addrKeyHash))
      .complete(utxosOf(s.provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitFails(s.provider, tx, "Burn: disabled for this family")
  }

  test("a burn of a delivered certificate by its holder fails: the family is Disabled") {
    val s = Setup()
    s.delivered()
    val held = ok(s.certificates.verify(certificate).await()).get
    def burn(tx: Transaction): Data =
      MinterAction.Burn(s.k, BigInt(tx.body.value.inputs.toSeq.indexOf(held.input)), 0, 0).toData
    val tx = TxBuilder(env, quarterEval)
      .spend(held)
      .mint(s.uncosted.minterScript, Map(chunk(s.k) -> -1L), burn)
      .complete(utxosOf(s.provider, Charles), Charles.address)
      .sign(Charles.signer)
      .transaction
    submitFails(s.provider, tx, "Burn: disabled for this family")
  }

  test("the honest issue built by hand passes, so each negative differs in one change") {
    val s = Setup()
    submitOk(s.provider, s.issueTx())
    val second = certificate.copy(claim = ByteString.fromString("passed the exam, grade Index"))
    submitOk(s.provider, s.issueTx(IssueShape(second, chunk = Some(s.plain(second)))))
  }

  test("an issue the issuer did not sign fails") {
    val s = Setup()
    submitFails(s.provider, s.issueTx(sponsorBob = true), "Certificates: issuer did not sign")
  }

  test("an issue whose datum is another certificate than the name commits to fails") {
    val s = Setup()
    submitFails(
      s.provider,
      s.issueTx(IssueShape(certificate, datum = Some(forged.toData))),
      "Certificates: name is not the certificate's hash"
    )
  }

  test("a certificate at the contract's script with a staking part of someone else fails") {
    val s = Setup()
    val staked = (v: Value) => TransactionOutput(s.stakedContract, v, certificate.toData)
    submitFails(
      s.provider,
      s.issueTx(IssueShape(certificate, chunk = Some(staked))),
      "Certificates: wrong certificate output"
    )
  }

  test("a certificate that also holds a token of another policy fails") {
    val s = Setup(junkToken = true)
    val junked = (v: Value) =>
      TransactionOutput(
        s.contractAt,
        v + Value.asset(InitTest.foreignPolicy, junk, 1L),
        certificate.toData
      )
    submitFails(
      s.provider,
      s.issueTx(IssueShape(certificate, chunk = Some(junked)), sponsorJunk = true),
      "Certificates: wrong certificate output"
    )
  }

  test("a certificate that carries a reference script fails") {
    val s = Setup()
    val loaded = (v: Value) =>
      TransactionOutput.Babbage(
        s.contractAt,
        v,
        Some(DatumOption.Inline(certificate.toData)),
        Some(ScriptRef(s.script))
      )
    submitFails(
      s.provider,
      s.issueTx(IssueShape(certificate, chunk = Some(loaded))),
      "Certificates: wrong certificate output"
    )
  }

  test("a certificate with a datum hash instead of an inline datum fails") {
    val s = Setup()
    val hashed = (v: Value) =>
      TransactionOutput.Shelley(
        s.contractAt,
        v,
        Some(DatumOption.Inline(certificate.toData).dataHash)
      )
    submitFails(
      s.provider,
      s.issueTx(IssueShape(certificate, chunk = Some(hashed))),
      "Certificates: wrong certificate output"
    )
  }

  test("a certificate whose subject is the contract fails") {
    val s = Setup()
    val toItself = Certificate(CertificatesClient.plutusAddress(s.stakedContract), claim)
    submitFails(
      s.provider,
      s.issueTx(IssueShape(toItself)),
      "Certificates: subject is the contract"
    )
  }

  test("an issue that pays something else to the contract fails") {
    val s = Setup()
    val more: TxBuilder => TxBuilder = _.payTo(s.contractAt, Value.ada(5), certificate.toData)
    submitFails(
      s.provider,
      s.issueTx(IssueShape(certificate, more = more)),
      "Certificates: one output at the contract only"
    )
  }

  test("a parasitic family naming the contract cannot add into it beside an issue") {
    val s = Setup()
    val parasite = s.parasite()
    val root = s.rootOf(parasite)
    val k = ByteString.fromArray(Array.fill(32)(7.toByte))
    val name = chunk(k)
    val old = datumOf(root)
    val written = TransactionOutput(
      root.output.address,
      Value(root.output.value.coin + Coin.ada(1), root.output.value.assets),
      IntervalDatum(Pool.insert(k, old.names), old.app, old.minter).toData
    )
    def addParasite(tx: Transaction): Data =
      val outputs = tx.body.value.outputs.map(_.value)
      MinterAction
        .Add(
          k,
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
      b.spend(root, (_: Transaction) => ().toData, parasite.indexScript)
        .mint(parasite.minterScript, Map(name -> 1L), addParasite)
        .output(written)
        .payTo(s.contractAt, Value.asset(parasite.policyId, name, 1L), certificate.toData)
    submitFails(
      s.provider,
      s.issueTx(IssueShape(certificate, more = more), evalFor(7)),
      "Certificates: one output at the contract only"
    )
    submitOk(s.provider, s.issueTx())
  }

  test("a parasitic family naming the contract cannot add alone, even with the issuer's key") {
    val s = Setup()
    val parasite = s.parasite()
    val k = CertificatesValidator.nameOf(parasite.policyId, issuer, certificate)
    val tx = parasite.add(
      utxosOf(s.provider, Alice),
      s.rootOf(parasite),
      k,
      s.script,
      certificate.toData,
      ().toData,
      Alice.address,
      Alice.signer
    )
    submitFails(s.provider, tx, "Certificates: name is not the certificate's hash")
  }

  test("the honest delivery built by hand passes") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    submitOk(s.provider, s.deliverTx())
    assert(ok(s.certificates.verify(certificate).await()).get.output.address == subject)
  }

  test("a delivery to anyone else than the subject fails") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    submitFails(
      s.provider,
      s.deliverTx(to = Bob.address),
      "Certificates: not delivered to the subject"
    )
  }

  test("a delivery to the subject's key with a staking part of someone else fails") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    val otherStake = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Key(Charles.addrKeyHash),
      ShelleyDelegationPart.Script(s.o.policyId)
    )
    submitFails(
      s.provider,
      s.deliverTx(to = otherStake),
      "Certificates: not delivered to the subject"
    )
  }

  test("a delivery that drops the certificate datum fails") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    submitFails(s.provider, s.deliverTx(datum = None), "Certificates: delivered without its datum")
  }

  test("a delivery that rewrites the certificate fails") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    submitFails(
      s.provider,
      s.deliverTx(datum = Some(forged.toData)),
      "Certificates: delivered without its datum"
    )
  }

  test("spending a UTxO at the contract that holds no certificate fails") {
    val s = Setup()
    submitOk(
      s.provider,
      TxBuilder(env)
        .payTo(s.contractAt, Value.ada(5), certificate.toData)
        .complete(utxosOf(s.provider, Bob), Bob.address)
        .sign(Bob.signer)
        .transaction
    )
    val stray = Utxo(utxosAt(s.provider, s.contractAt).head)
    val tx = TxBuilder(env, quarterEval)
      .spend(stray, ().toData, s.script)
      .payTo(subject, stray.output.value, certificate.toData)
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Certificates: not a certificate")
  }

  test("a tag its holder pays back to the contract with a datum hash cannot be spent from it") {
    val s = Setup()
    s.delivered()
    val held = ok(s.certificates.verify(certificate).await()).get
    val hash = DatumOption.Inline(certificate.toData).dataHash
    submitOk(
      s.provider,
      TxBuilder(env)
        .spend(held)
        .output(TransactionOutput.Shelley(s.contractAt, held.output.value, Some(hash)))
        .complete(utxosOf(s.provider, Charles), Charles.address)
        .sign(Charles.signer)
        .transaction
    )
    val back = ok(s.certificates.verify(certificate).await()).get
    val tx = TxBuilder(env, quarterEval)
      .spend(
        back,
        ThreeArgumentPlutusScriptWitness
          .attached(s.script, ().toData, Datum.DatumValue(certificate.toData))
      )
      .payTo(subject, back.output.value, certificate.toData)
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Certificates: not a certificate")
  }

  test("a tag paid back to the contract with another datum is refused by the client") {
    val s = Setup()
    s.delivered()
    val held = ok(s.certificates.verify(certificate).await()).get
    submitOk(s.provider, s.moveTx(held, s.contractAt, Some(forged.toData)))
    val result = s.certificates.deliver(certificate).await()
    assert(result == Left(SmttError.Refused("the tag at the contract holds another datum")))
  }

  test("a deregistration certificate of the contract's stake credential is refused") {
    val s = Setup()
    val tx = TxBuilder(env, quarterEval)
      .deregisterStake(
        StakeAddress(env.network, StakePayload.Script(s.script.scriptHash)),
        TwoArgumentPlutusScriptWitness.attached(s.script, ().toData)
      )
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Certificates: stake certificate refused")
  }

  test("a delivery of a certificate never issued is Absent, and verify finds nothing") {
    val s = Setup()
    assert(s.certificates.deliver(certificate).await() == Left(SmttError.Absent(s.k)))
    assert(s.certificates.verify(certificate).await() == Right(None))
  }

  test("a provider that answers with an error or fails is an error value, never thrown") {
    val s = Setup()
    val down = UtxoQueryError.NetworkError("down for the test")
    val boom = RuntimeException("boom for the test")
    Seq(Future.successful(Left(down)), Future.failed(boom)).foreach { answer =>
      val certificates = s.over(Interposed(s.provider, _ => (), query = _ => Some(answer)))
      certificates.deliver(certificate).await() match
        case Left(SmttError.Query(error))    => assert(error == down)
        case Left(SmttError.Provider(cause)) => assert(cause eq boom)
        case other                           => fail(s"expected Query or Provider, got $other")
    }
    val throwing = s.over(Interposed(s.provider, _ => (), query = _ => throw boom))
    assert(throwing.deliver(certificate).await() == Left(SmttError.Provider(boom)))
  }

  test("a delivery whose sponsor the provider cannot read is a Query error") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    val down = UtxoQueryError.NetworkError("down for the test")
    val n = AtomicInteger(0)
    val second = Interposed(
      s.provider,
      _ => (),
      query = _ => if n.incrementAndGet() >= 2 then Some(Future.successful(Left(down))) else None
    )
    assert(s.over(second).deliver(certificate).await() == Left(SmttError.Query(down)))
  }

  test("a delivery that loses the chunk to another delivery reads it again: delivered") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    val first = s.deliverTx()
    val racing = Interposed(s.provider, n => if n == 1 then submitOk(s.provider, first))
    val result = s.over(racing).deliver(certificate).await()
    assert(result == Left(SmttError.Refused("the certificate was delivered already")))
    assert(ok(s.certificates.verify(certificate).await()).get.output.address == subject)
  }

  test("a delivery the ledger refuses for another reason is a Submit error") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    val refusing = Interposed(
      s.provider,
      _ => (),
      _ => Some(NodeSubmitError.ValueNotConserved("refused for the test"))
    )
    s.over(refusing).deliver(certificate).await() match
      case Left(SmttError.Submit(message)) => assert(message.contains("refused for the test"))
      case other                           => fail(s"expected Submit, got $other")
  }

  test("a delivery whose sponsor holds nothing cannot be built: a Build error") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    val poor =
      CertificatesClient(s.attached(Dave.address, Dave.signer), issuer)
    poor.deliver(certificate).await() match
      case Left(SmttError.Build(_)) => ()
      case other                    => fail(s"expected Build, got $other")
  }

  test("a delivery reads the contract from a reference UTxO when the family has one") {
    val s = Setup()
    assert(s.certificates.issue(certificate).await().isRight)
    val deploy = TxBuilder(env)
      .output(TransactionOutput(Bob.address, Value.ada(30), None, Some(ScriptRef(s.script))))
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitOk(s.provider, deploy)
    val index = deploy.body.value.outputs.indexWhere(_.value.scriptRef.isDefined)
    val ref = Utxo(TransactionInput(deploy.id, index), deploy.body.value.outputs(index).value)
    val referencing =
      s.attached(
        Alice.address,
        Alice.signer,
        s.o.copy(scriptRefs = Map(s.script.scriptHash -> ref))
      )
    val certificates = CertificatesClient(referencing, issuer)
    assert(certificates.deliver(certificate).await().isRight)
    assert(ok(s.certificates.verify(certificate).await()).get.output.address == subject)
  }

  test("a provider that answers with a UTxO without the tag makes verify Inconsistent") {
    val s = Setup()
    val fake: Utxos = Map(Input(genesisHash, 30) -> Output(Alice.address, Value.ada(2)))
    val lying =
      s.over(Interposed(s.provider, _ => (), query = _ => Some(Future.successful(Right(fake)))))
    lying.verify(certificate).await() match
      case Left(SmttError.Inconsistent(message)) => assert(message.contains("does not hold"))
      case other                                 => fail(s"expected Inconsistent, got $other")
  }

  test("the name hashes the family, the issuer, the subject and the claim, 32 bytes") {
    val s = Setup()
    val fields = Data.Constr(
      0,
      OnchainList(
        Data.B(s.o.policyId),
        Data.B(issuer.hash),
        certificate.subject.toData,
        Data.B(certificate.claim)
      )
    )
    val k = Builtins.blake2b_256(Builtins.serialiseData(fields))
    assert(s.k == k && k.size == 32)
    assert(s.certificates.nameOf(certificate) == k)
    assert(s.certificates.nameOf(forged) != k)
    assert(
      CertificatesValidator.nameOf(s.o.policyId, PubKeyHash(Bob.addrKeyHash), certificate) != k
    )
    assert(CertificatesValidator.nameOf(InitTest.foreignPolicy, issuer, certificate) != k)
  }

  test("an address converts to the contract's form and back, a pointer only one way") {
    val script = ScriptHash.fromByteString(InitTest.foreignPolicy)
    val addresses = Seq(
      Alice.address,
      Dave.address,
      ShelleyAddress(
        env.network,
        ShelleyPaymentPart.Key(Bob.addrKeyHash),
        ShelleyDelegationPart.Null
      ),
      ShelleyAddress(
        env.network,
        ShelleyPaymentPart.Script(script),
        ShelleyDelegationPart.Script(script)
      )
    )
    addresses.foreach { a =>
      assert(
        CertificatesClient.ledgerAddress(env.network, CertificatesClient.plutusAddress(a)) ==
          Some(a)
      )
    }
    assert(
      CertificatesClient
        .ledgerAddress(env.network, CertificatesClient.plutusAddress(pointed(Bob.addrKeyHash)))
        .isEmpty
    )
  }

  test("a certificate whose subject has a pointer is refused before building") {
    val s = Setup()
    val odd = Certificate(CertificatesClient.plutusAddress(pointed(Charles.addrKeyHash)), claim)
    assert(s.certificates.issue(odd).await().isRight)
    val result = s.certificates.deliver(odd).await()
    assert(result == Left(SmttError.Refused("the subject's staking part is a pointer")))
  }

  test("forNewFamily creates and verifies; another user attaches, a wrong issuer does not") {
    val provider = newProvider(extraGenesis)
    val certificates = CertificatesClient.forNewFamily(
      provider,
      seedInput,
      threshold = 4,
      issuer = issuer,
      sponsor = Alice.address,
      signer = Alice.signer
    )
    val policy = certificates.client.offchain.policyId
    assert(
      certificates.client.offchain.params == IndexParams.of(
        seedInput,
        FamilyRules(4, Burn.Disabled)
      )
    )
    assert(
      certificates.client.app ==
        CertificatesContract.applied(CertificatesParams(policy, issuer)).script
    )
    assert(certificates.issue(certificate).await() == Left(SmttError.Unverified(NotVerified)))
    assert(certificates.client.create().await().isRight)
    assert(certificates.issue(certificate).await().isRight)
    val bob = ok(
      CertificatesClient.attach(provider, seedInput, 4, issuer, Bob.address, Bob.signer).await()
    )
    assert(bob.deliver(certificate).await().isRight)
    val held = ok(bob.verify(certificate).await()).get
    assert(held.output.address == subject)
    val impostor = PubKeyHash(Bob.addrKeyHash)
    CertificatesClient
      .attach(provider, seedInput, 4, impostor, Bob.address, Bob.signer)
      .await() match
      case Left(SmttError.Unverified(_)) => ()
      case other                         => fail(s"expected Unverified, got $other")
  }

object CertificatesTest:
  /** The issuer of every test: Alice, who also creates the family. */
  val issuer: PubKeyHash = PubKeyHash(Alice.addrKeyHash)

  /** The subject of the certificate of the tests: Charles's address, with its staking part. */
  val subject: Address = Charles.address

  /** The claim of the certificate of the tests. */
  val claim: ByteString = ByteString.fromString("passed the exam, grade A")

  /** The certificate of the tests. */
  val certificate: Certificate = Certificate(CertificatesClient.plutusAddress(subject), claim)

  /** The certificate of the tests with a better claim, which the issuer never issued. */
  val forged: Certificate = certificate.copy(claim = ByteString.fromString("grade A+"))

  /** The key address of `key` whose staking part is a pointer. */
  def pointed(key: AddrKeyHash): Address = ShelleyAddress(
    env.network,
    ShelleyPaymentPart.Key(key),
    ShelleyDelegationPart.Pointer(Pointer(Slot(1), 2, 3))
  )

  /** Bob's UTxO that seeds a parasitic family. */
  val parasiteSeed: TransactionInput = Input(genesisHash, 20)

  /** Charles's UTxO, so the subject pays fees of his own. */
  val charlesInput: TransactionInput = Input(genesisHash, 21)

  /** A UTxO of Alice's with a token of another policy, for the junk token test. */
  val junkInput: TransactionInput = Input(genesisHash, 22)

  /** The token of [[junkInput]]. */
  val junk: AssetName = AssetName(ByteString.fromString("junk"))

  /** The genesis UTxOs every test adds to the fixture's. */
  val extraGenesis: Utxos = Map(
    parasiteSeed -> Output(Bob.address, Value.ada(1_000)),
    charlesInput -> Output(Charles.address, Value.ada(1_000))
  )

  /** Budgets the transaction's units evenly over `n` scripts, for a transaction that runs `n`. */
  def evalFor(n: Int): PlutusScriptEvaluator = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / n,
      env.protocolParams.maxTxExecutionUnits.steps / n
    )
  )

  /** An issue built by hand: the honest one of `certificate`, or one change of it.
    *
    * @param datum
    *   the chunk's datum, `certificate` when empty
    * @param chunk
    *   the chunk output made of the tag's value (the tag and 2 ADA), in place of the one
    *   [[SmttOffchain.add]] writes
    * @param more
    *   more steps after the issue's own
    */
  case class IssueShape(
      certificate: Certificate,
      datum: Option[Data] = None,
      chunk: Option[Value => TransactionOutput] = None,
      more: TxBuilder => TxBuilder = identity
  )

  /** The emulator of a test with a `Disabled` family whose App is the issuing contract of
    * [[issuer]], created by Alice, and Alice's clients over it.
    *
    * @param junkToken
    *   whether Alice holds [[junk]] from the genesis
    */
  case class Setup(junkToken: Boolean = false):
    private val p = params(burn = Burn.Disabled)

    /** The emulator. */
    val provider: Emulator = newProvider(
      extraGenesis ++
        (if junkToken then
           Map(
             junkInput -> Output(
               Alice.address,
               Value.asset(InitTest.foreignPolicy, junk, 1L, Coin.ada(5))
             )
           )
         else Map.empty)
    )

    /** The costed off-chain API of the family. */
    val o: SmttOffchain = offchain(p, costing)

    /** The off-chain API of the family that skips the scripts, so failing transactions build. */
    val uncosted: SmttOffchain = offchain(p, quarterEval)

    /** The issuing contract, with error traces. */
    val script: Script.PlutusV3 =
      CertificatesContract.applied(CertificatesParams(o.policyId, issuer)).withErrorTraces.script

    /** The enterprise address of the contract. */
    val contractAt: Address = CertificatesClient.contractAddress(env.network, script)

    /** The contract's script with a staking part of someone else. */
    val stakedContract: Address = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Script(script.scriptHash),
      ShelleyDelegationPart.Script(o.policyId)
    )

    /** The name of the certificate of the tests in this family. */
    val k: ByteString = CertificatesValidator.nameOf(o.policyId, issuer, certificate)

    /** Alice's client of the family, which creates it and so verifies it. */
    val client: SmttClient = SmttClient(provider, o, script, Alice.address, Alice.signer)

    assert(client.create().await().isRight)

    /** The client of another user of the family, sponsored by `sponsor`: it attaches, that is, it
      * verifies the family before it acts.
      */
    def attached(
        sponsor: Address,
        signer: TransactionSigner,
        family: SmttOffchain = o
    ): SmttClient =
      val other = SmttClient(provider, family, script, sponsor, signer)
      assert(other.verify().await().isRight)
      other

    /** Alice's certificates client, who issues and delivers. */
    val certificates: CertificatesClient =
      CertificatesClient(client, issuer)

    /** A certificates client of the family over `chain`. The family is the one [[client]]
      * created and verified; `chain` answers queries wrongly on purpose, so this client could not
      * read the family to verify it, and is built as verified.
      */
    def over(chain: Interposed): CertificatesClient =
      CertificatesClient(
        SmttClient(chain, o, script, Alice.address, Alice.signer, verified = true),
        issuer
      )

    /** The certificate of the tests, issued and delivered through the client. */
    def delivered(): Unit =
      assert(certificates.issue(certificate).await().isRight)
      assert(certificates.deliver(certificate).await().isRight)

    /** The honest chunk output of `c`, made of the tag's value, built by hand. */
    def plain(c: Certificate): Value => TransactionOutput =
      v => TransactionOutput(contractAt, v, c.toData)

    /** The holder Charles moves `held` to `to`, with `datum`. */
    def moveTx(held: Utxo, to: Address, datum: Option[Data]): Transaction =
      val spent = TxBuilder(env).spend(held)
      datum
        .fold(spent.payTo(to, held.output.value))(d => spent.payTo(to, held.output.value, d))
        .complete(utxosOf(provider, Charles), Charles.address)
        .sign(Charles.signer)
        .transaction

    /** A parasitic family seeded by Bob, naming the contract as its App. */
    def parasite(): SmttOffchain =
      val parasite =
        SmttOffchain(env, quarterEval, IndexParams.of(parasiteSeed, FamilyRules(4, Burn.Disabled)))
      submitOk(
        provider,
        parasite.create(utxosOf(provider, Bob), script, None, Bob.address, Bob.signer, true)
      )
      parasite

    /** The root interval of `family`. */
    def rootOf(family: SmttOffchain): Utxo = Utxo(
      utxosAt(provider, family.intervalAddress(None)).head
    )

    /** The issue of `shape`, built without running the scripts: sponsored by Alice, the issuer,
      * or by Bob when `sponsorBob`, from Alice's junk token too when `sponsorJunk`.
      */
    def issueTx(
        shape: IssueShape = IssueShape(certificate),
        evaluator: PlutusScriptEvaluator = quarterEval,
        sponsorBob: Boolean = false,
        sponsorJunk: Boolean = false
    ): Transaction =
      val name = CertificatesValidator.nameOf(o.policyId, issuer, shape.certificate)
      val interval = ok(client.intervalOf(name).await())
      val datum = shape.datum.getOrElse(shape.certificate.toData)
      val (sponsor, signer) =
        if sponsorBob then (Bob.address, Bob.signer) else (Alice.address, Alice.signer)
      val utxos = utxosOf(provider, if sponsorBob then Bob else Alice)
      val coins = if sponsorJunk then utxos else utxos -- Set(junkInput)
      shape.chunk match
        case None =>
          offchain(p, evaluator).add(
            coins,
            interval,
            name,
            script,
            datum,
            ().toData,
            sponsor,
            signer,
            extra = shape.more
          )
        case Some(out) =>
          val old = datumOf(interval)
          val written = TransactionOutput(
            interval.output.address,
            Value(interval.output.value.coin + Coin.ada(1), interval.output.value.assets),
            IntervalDatum(Pool.insert(name, old.names), old.app, old.minter).toData
          )
          def mintRedeemer(tx: Transaction): Data =
            val outputs = tx.body.value.outputs.map(_.value)
            MinterAction
              .Add(
                name,
                BigInt(tx.body.value.inputs.toSeq.indexOf(interval.input)),
                BigInt(outputs.indexWhere(_.address == interval.output.address)),
                BigInt(
                  outputs.indexWhere(
                    _.value.assets.assets.get(o.policyId).exists(_.contains(chunk(name)))
                  )
                )
              )
              .toData
          val built = TxBuilder(env, evaluator)
            .spend(interval, (_: Transaction) => ().toData, uncosted.indexScript)
            .mint(uncosted.minterScript, Map(chunk(name) -> 1L), mintRedeemer)
            .output(written)
            .output(out(Value.asset(o.policyId, chunk(name), 1L, Coin.ada(2))))
            .withdrawRewards(
              StakeAddress(env.network, StakePayload.Script(script.scriptHash)),
              Coin.zero,
              TwoArgumentPlutusScriptWitness.attached(script, ().toData)
            )
            .requireSignatures(Set(if sponsorBob then Bob.addrKeyHash else Alice.addrKeyHash))
          shape
            .more(built)
            .complete(coins, sponsor)
            .sign(signer)
            .transaction

    /** The delivery of the certificate of the tests to `to` with `datum`, sponsored by Bob, built
      * without running the scripts.
      */
    def deliverTx(
        to: Address = subject,
        datum: Option[Data] = Some(certificate.toData)
    ): Transaction =
      val held = ok(certificates.verify(certificate).await()).get
      val spent = TxBuilder(env, quarterEval).spend(held, ().toData, script)
      datum
        .fold(spent.payTo(to, held.output.value))(d => spent.payTo(to, held.output.value, d))
        .complete(utxosOf(provider, Bob), Bob.address)
        .sign(Bob.signer)
        .transaction
