package smtt.example.voucher

import java.time.Instant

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
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{
  Datum,
  ThreeArgumentPlutusScriptWitness,
  TwoArgumentPlutusScriptWitness,
  TxBuilder
}
import scalus.crypto.ed25519.{JvmEd25519Signer, Signature, SigningKey, VerificationKey}
import scalus.testing.kit.Party.{Alice, Bob, Charles}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{Builtins, ByteString, Data}
import scalus.utils.await
import smtt.AddTest.{chunk, datumOf}
import smtt.BurnTest.{holds, lovelaceOf}
import smtt.ClientTest.{Interposed, ok}
import smtt.InitTest
import smtt.TagFixture.{*, given}
import smtt.example.voucher.onchain.{
  Receipt,
  Voucher,
  VoucherParams,
  VoucherRedeemer,
  VoucherTreasury
}
import smtt.offchain.{IntervalTree, ScriptSteps, SmttClient, SmttError, SmttOffchain}
import smtt.onchain.{Burn, FamilyRules, IndexParams, IntervalDatum, MinterAction, Pool}

class VoucherTest extends AnyFunSuite:
  import VoucherTest.*

  test("a redemption pays the beneficiary and leaves the receipt at the treasury") {
    val s = Setup()
    val result = s.vouchers.redeem(voucher, signed(voucher)).await()
    assert(result.isRight, result)
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == Amount)
    val receipt = ok(s.client.lookupRaw(kOf(voucher)).await()).get
    assert(receipt.output.address == s.vouchers.treasuryAddress)
    assert(receipt.output.inlineDatum.contains(Receipt(voucher.id, voucher.beneficiary).toData))
    assert(holds(receipt.output, s.o, chunk(kOf(voucher))))
    assert(lovelaceOf(s.freeTreasury) == Funded - Amount)
    assert(
      datumOf(ok(s.client.intervalOf(kOf(voucher)).await())).names.asScala == Seq(kOf(voucher))
    )
  }

  test("a redemption that leaves the treasury less than its min-ADA tops it up and passes") {
    val s = Setup()
    val v = voucher.copy(amount = BigInt(Funded - 300_000L))
    val result = s.vouchers.redeem(v, signed(v)).await()
    assert(result.isRight, result)
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == Funded - 300_000L)
    assert(lovelaceOf(s.freeTreasury) > 300_000L)
  }

  test("a treasury the provider cannot read is an error value, Query or Provider, never thrown") {
    val s = Setup()
    val down = UtxoQueryError.NetworkError("down for the test")
    val boom = RuntimeException("boom for the test")
    Seq(Future.successful(Left(down)), Future.failed(boom)).foreach { answer =>
      val failing = Interposed(s.provider, _ => (), query = _ => Some(answer))
      val vouchers =
        VoucherClient(SmttClient(failing, s.o, s.script, Bob.address, Bob.signer, verified = true))
      vouchers.redeem(voucher, signed(voucher)).await() match
        case Left(SmttError.Query(error))    => assert(error == down)
        case Left(SmttError.Provider(cause)) => assert(cause eq boom)
        case other                           => fail(s"expected Query or Provider, got $other")
    }
    assert(s.client.lookupRaw(kOf(voucher)).await() == Right(None))
  }

  test("a redemption passes over funds sent to the treasury without a datum") {
    val s = Setup()
    val bare = TxBuilder(env)
      .payTo(s.vouchers.treasuryAddress, Value.lovelace(Funded * 2))
      .complete(utxosOf(s.provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(s.provider, bare)
    val result = s.vouchers.redeem(voucher, signed(voucher)).await()
    assert(result.isRight, result)
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == Amount)
  }

  test("the same voucher again fails: the client sees the address taken, the chain refuses it") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val again = s.vouchers.redeem(voucher, signed(voucher)).await()
    assert(again == Left(SmttError.AddressTaken(kOf(voucher))))
    submitFails(s.provider, s.redeemTx(honest(voucher)), "Add: address already minted")
  }

  test("a reclaim pays the receipt's lovelace to the beneficiary, and the voucher stays used") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val receipt = ok(s.client.lookupRaw(kOf(voucher)).await()).get
    val before = lovelaceOf(utxosAt(s.provider, beneficiary))
    val result = s.vouchers.reclaim(voucher).await()
    assert(result.isRight, result)
    val after = lovelaceOf(utxosAt(s.provider, beneficiary))
    assert(after == before + receipt.output.value.coin.value)
    assert(s.client.lookupRaw(kOf(voucher)).await() == Right(None))
    assert(s.provider.utxos.values.forall(!holds(_, s.o, chunk(kOf(voucher)))))
    assert(lovelaceOf(s.freeTreasury) == Funded - Amount)
    val again = s.vouchers.redeem(voucher, signed(voucher)).await()
    assert(again == Left(SmttError.AddressTaken(kOf(voucher))))
    submitFails(s.provider, s.redeemTx(honest(voucher)), "Add: address already minted")
  }

  test("the honest redemption built by hand passes, so each negative differs in one change") {
    val s = Setup()
    submitOk(s.provider, s.redeemTx(honest(voucher)))
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == Amount)
  }

  test("a voucher signed by another key than the authority's fails") {
    val s = Setup()
    val forged =
      honest(voucher).copy(signature = VoucherClient.sign(FirstPolicy, voucher, impostorKey))
    submitFails(s.provider, s.redeemTx(forged), "Voucher: bad signature")
  }

  test("a signature over another voucher fails") {
    val s = Setup()
    val richer = voucher.copy(amount = Amount * 2)
    val shape = honest(richer).copy(signature = signed(voucher))
    submitFails(s.provider, s.redeemTx(shape), "Voucher: bad signature")
  }

  test("a redemption valid after the voucher's deadline fails") {
    val s = Setup()
    val late = honest(voucher).copy(validTo = Some(Instant.ofEpochMilli(Deadline + SlotMs)))
    submitFails(s.provider, s.redeemTx(late), "Voucher: expired")
  }

  test("a redemption without an upper validity bound fails") {
    val s = Setup()
    submitFails(s.provider, s.redeemTx(honest(voucher).copy(validTo = None)), "Voucher: expired")
  }

  test("a redemption valid up to exactly the deadline passes") {
    val s = Setup()
    val edge = honest(voucher).copy(validTo = Some(Instant.ofEpochMilli(Deadline)))
    submitOk(s.provider, s.redeemTx(edge))
  }

  test("a redemption that mints the tag of another address than the voucher's fails") {
    val s = Setup()
    val other = kOf(voucher.copy(id = ByteString.fromString("other")))
    submitFails(
      s.provider,
      s.redeemTx(honest(voucher).copy(k = other)),
      "Voucher: wrong tag minted"
    )
  }

  test("a receipt that names another beneficiary fails") {
    val s = Setup()
    val wrong = Receipt(voucher.id, PubKeyHash(Alice.addrKeyHash)).toData
    submitFails(
      s.provider,
      s.redeemTx(honest(voucher).copy(receiptDatum = wrong)),
      "Voucher: wrong receipt"
    )
  }

  test("a receipt with lovelace, its tag and its datum only, built by hand, passes") {
    val s = Setup()
    val plain = (value: Value) => TransactionOutput(s.treasuryAt, value, receiptOf(voucher))
    submitOk(s.provider, s.redeemTx(honest(voucher).copy(receipt = Some(plain))))
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == Amount)
  }

  test("a receipt that also holds a token of another policy fails") {
    val s = Setup(junkToken = true)
    val junked = (value: Value) =>
      TransactionOutput(
        s.treasuryAt,
        value + Value.asset(InitTest.foreignPolicy, junk, 1L),
        receiptOf(voucher)
      )
    submitFails(
      s.provider,
      s.redeemTx(honest(voucher).copy(receipt = Some(junked))),
      "Voucher: wrong receipt"
    )
  }

  test("a receipt that carries a reference script fails") {
    val s = Setup()
    val loaded = (value: Value) =>
      TransactionOutput.Babbage(
        s.treasuryAt,
        value,
        Some(DatumOption.Inline(receiptOf(voucher))),
        Some(ScriptRef(s.o.minterScript))
      )
    submitFails(
      s.provider,
      s.redeemTx(honest(voucher).copy(receipt = Some(loaded))),
      "Voucher: wrong receipt"
    )
  }

  test("paying the beneficiary less than the amount fails") {
    val s = Setup()
    val less = honest(voucher).copy(paid = Amount - 1)
    submitFails(s.provider, s.redeemTx(less), "Voucher: beneficiary underpaid")
  }

  test("paying the beneficiary's key at an address with a staking part of someone else fails") {
    val s = Setup()
    val staked = honest(voucher).copy(paidAt = s.stakedBeneficiary)
    submitFails(s.provider, s.redeemTx(staked), "Voucher: beneficiary underpaid")
  }

  test("paying the beneficiary more than the amount out of the sponsor's funds passes") {
    val s = Setup()
    submitOk(s.provider, s.redeemTx(honest(voucher).copy(paid = Amount + 5_000_000L)))
  }

  test("taking more than the amount from the treasury fails") {
    val s = Setup()
    val greedy = honest(voucher).copy(kept = Funded - Amount - 5_000_000L)
    submitFails(s.provider, s.redeemTx(greedy), "Voucher: treasury overspent")
  }

  test("keeping the change at the treasury's script with a staking part of someone else fails") {
    val s = Setup()
    val hijacked = honest(voucher).copy(keptAt = Some(s.stakedTreasury))
    submitFails(s.provider, s.redeemTx(hijacked), "Voucher: treasury overspent")
  }

  test("a treasury UTxO at the script with another staking part counts as the treasury's") {
    val s = Setup()
    val funding = TxBuilder(env)
      .payTo(s.stakedTreasury, Value.lovelace(Funded), VoucherClient.FundsDatum)
      .complete(utxosOf(s.provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(s.provider, funding)
    val stray = utxosAt(s.provider, s.stakedTreasury).toSeq.map(Utxo(_))
    val shape = honest(voucher).copy(alongside = stray)
    submitFails(s.provider, s.redeemTx(shape, fifthEval), "Voucher: treasury overspent")
  }

  test("spending a treasury UTxO without a redemption fails") {
    val s = Setup()
    val free = s.freeTreasury.head
    val tx = TxBuilder(env, quarterEval)
      .spend(Utxo(free), ().toData, s.script)
      .payTo(Bob.address, free._2.value)
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Voucher: no redemption in transaction")
  }

  test("spending a receipt inside another valid redemption fails") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val receipt = ok(s.client.lookupRaw(kOf(voucher)).await()).get
    val second = voucher.copy(id = ByteString.fromString("v-2"))
    val shape = honest(second).copy(alongside = Seq(receipt))
    submitFails(s.provider, s.redeemTx(shape, fifthEval), "Voucher: receipts are permanent")
  }

  test("a reclaim that pays the receipt's lovelace to anyone else fails") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    submitFails(
      s.provider,
      s.reclaimTx(payee = Alice.address),
      "Voucher: reclaim not paid to beneficiary"
    )
  }

  test("a reclaim whose payment to the beneficiary is not tagged with the address fails") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    submitFails(s.provider, s.reclaimTx(tag = None), "Voucher: reclaim not paid to beneficiary")
  }

  test("the honest reclaim built by hand passes") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    submitOk(s.provider, s.reclaimTx())
  }

  test("a redemption whose payment to the beneficiary is not tagged with the address fails") {
    val s = Setup()
    val untagged = honest(voucher).copy(paidDatum = None)
    submitFails(s.provider, s.redeemTx(untagged), "Voucher: beneficiary underpaid")
  }

  test("a reclaim that also spends a treasury UTxO fails") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val free = s.freeTreasury.head
    val raid = s.reclaimTx(extra = _.spend(Utxo(free), ().toData, s.script))
    submitFails(s.provider, raid, "Voucher: treasury overspent")
  }

  test("a reclaim of a receipt without an inline datum fails") {
    val s = Setup(fakeReceipt = true)
    submitFails(s.provider, s.fakeReclaimTx, "Voucher: wrong receipt")
  }

  test("a Reclaim redeemer does not authorize an add") {
    val s = Setup()
    val k = kOf(voucher)
    val shape = honest(voucher).copy(redeemer = Some(VoucherRedeemer.Reclaim(k).toData))
    submitFails(s.provider, s.redeemTx(shape), "Voucher: receipt not burned")
  }

  test("a deregistration certificate of the treasury's stake credential is refused") {
    val s = Setup()
    val tx = TxBuilder(env, quarterEval)
      .deregisterStake(
        StakeAddress(env.network, StakePayload.Script(s.script.scriptHash)),
        TwoArgumentPlutusScriptWitness.attached(s.script, ().toData)
      )
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Voucher: certificate refused")
  }

  test("a redemption the treasury cannot cover is refused before building") {
    val s = Setup()
    val huge = voucher.copy(amount = Funded + 1)
    val result = s.vouchers.redeem(huge, signed(huge)).await()
    assert(result == Left(SmttError.Refused("the treasury holds less than the amount")))
  }

  test("a reclaim that rewrites the treasury with a datum hash, locking it, fails") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val free = Utxo(s.freeTreasury.head)
    val locked = TransactionOutput.Shelley(
      s.treasuryAt,
      free.output.value,
      Some(DatumOption.Inline(Data.I(42)).dataHash)
    )
    val tx = s.reclaimTx(extra = _.spend(free, ().toData, s.script).output(locked))
    submitFails(s.provider, tx, "Voucher: treasury overspent")
  }

  test("a reclaim that writes the treasury back with a junk token fails") {
    val s = Setup(junkToken = true)
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val free = Utxo(s.freeTreasury.head)
    val junked = TransactionOutput(
      s.treasuryAt,
      free.output.value + Value.asset(InitTest.foreignPolicy, junk, 1L),
      VoucherClient.FundsDatum
    )
    val tx = s.reclaimTx(extra = _.spend(free, ().toData, s.script).output(junked))
    submitFails(s.provider, tx, "Voucher: treasury overspent")
  }

  test("a reclaim that writes the treasury back with a reference script fails") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val free = Utxo(s.freeTreasury.head)
    val heavy = TransactionOutput.Babbage(
      s.treasuryAt,
      free.output.value,
      Some(DatumOption.Inline(VoucherClient.FundsDatum)),
      Some(ScriptRef(s.script))
    )
    val tx = s.reclaimTx(extra = _.spend(free, ().toData, s.script).output(heavy))
    submitFails(s.provider, tx, "Voucher: treasury overspent")
  }

  test("a reclaim that splits the treasury into two outputs fails") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val free = Utxo(s.freeTreasury.head)
    val half = Value.lovelace(free.output.value.coin.value / 2)
    val tx = s.reclaimTx(extra =
      _.spend(free, ().toData, s.script)
        .payTo(s.treasuryAt, half, VoucherClient.FundsDatum)
        .payTo(s.treasuryAt, half, VoucherClient.FundsDatum)
    )
    submitFails(s.provider, tx, "Voucher: treasury overspent")
  }

  test("a voucher redeemed in one treasury is refused by another treasury of the same authority") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val t2 = s.second()
    val replay = t2.honest(voucher).copy(signature = signed(voucher))
    submitFails(s.provider, t2.redeemTx(replay), "Voucher: bad signature")
  }

  test("one payment output cannot pay the beneficiary of two treasuries in one transaction") {
    val s = Setup(tracedMinter = false, referenced = true)
    val t2 = s.second()
    val v2 = voucher.copy(id = ByteString.fromString("v-2"))
    val r2 = VoucherRedeemer.Redeem(v2, t2.signed(v2)).toData
    val more = t2.addSteps(t2.kOf(v2), Receipt(v2.id, v2.beneficiary).toData, r2)
    val shared = s.first.honest(voucher).copy(treasuryInputs = false)
    submitFails(s.provider, s.redeemTx(shared, evalFor(6), more), "Voucher: beneficiary underpaid")
  }

  test("a signature that is not 64 bytes fails with the signature message") {
    val s = Setup()
    val short = ByteString.fromArray(signed(voucher).bytes.take(63))
    val shape = honest(voucher).copy(signature = short)
    submitFails(s.provider, s.redeemTx(shape), "Voucher: bad signature")
  }

  test("a treasury whose authority key is not 32 bytes refuses every voucher") {
    val s = Setup()
    val t2 = s.second(authorityVk = ByteString.fromArray(authority.bytes.take(31)))
    submitFails(s.provider, t2.redeemTx(t2.honest(voucher)), "Voucher: bad signature")
  }

  test("a provider that throws at once is an error value too") {
    val s = Setup()
    val boom = RuntimeException("thrown for the test")
    val throwing = Interposed(s.provider, _ => (), query = _ => throw boom)
    val vouchers =
      VoucherClient(SmttClient(throwing, s.o, s.script, Bob.address, Bob.signer, verified = true))
    assert(vouchers.redeem(voucher, signed(voucher)).await() == Left(SmttError.Provider(boom)))
  }

  test("the voucher client takes the chain, the family and the treasury from its SmttClient") {
    val s = Setup()
    assert(s.client.provider eq s.provider)
    assert(s.client.offchain == s.o)
    assert(s.client.app == s.script)
    assert(s.vouchers.treasuryAddress == VoucherClient.treasuryAddress(env.network, s.script))
    assert(s.vouchers.addressOf(voucher) == kOf(voucher))
  }

  test("forNewFamily: the treasury of the family's policy id, end to end") {
    val provider = newProvider()
    val vouchers = VoucherClient.forNewFamily(
      provider,
      seedInput,
      threshold = 4,
      authority = authority,
      sponsor = Alice.address,
      signer = Alice.signer
    )
    val policy = vouchers.client.offchain.policyId
    assert(
      vouchers.client.offchain.params == IndexParams.of(seedInput, FamilyRules(4, Burn.Tombstone))
    )
    assert(
      vouchers.client.app == VoucherContract.applied(VoucherParams(policy, authority)).script
    )
    assert(vouchers.client.create().await().isRight)
    submitOk(
      provider,
      TxBuilder(env)
        .payTo(vouchers.treasuryAddress, Value.lovelace(Funded), VoucherClient.FundsDatum)
        .complete(utxosOf(provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction
    )
    val sig = VoucherClient.sign(policy, voucher, authorityKey)
    assert(vouchers.redeem(voucher, sig).await().isRight)
    assert(lovelaceOf(utxosAt(provider, beneficiary)) == Amount)
    val k = VoucherClient.addressOf(policy, voucher)
    assert(vouchers.redeem(voucher, sig).await() == Left(SmttError.AddressTaken(k)))
    assert(vouchers.reclaim(voucher).await().isRight)
    assert(vouchers.client.lookupRaw(k).await() == Right(None))
  }

  test("a redemption of the whole treasury writes nothing back and passes") {
    val s = Setup()
    val all = voucher.copy(amount = BigInt(Funded))
    val result = s.vouchers.redeem(all, signed(all)).await()
    assert(result.isRight, result)
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == Funded)
    assert(s.freeTreasury.isEmpty)
  }

  test("a reclaim of a voucher never redeemed is Absent, and sends nothing") {
    val s = Setup()
    val before = s.provider.utxos
    assert(s.vouchers.reclaim(voucher).await() == Left(SmttError.Absent(kOf(voucher))))
    assert(s.provider.utxos == before)
  }

  test("a reclaim whose lookup the provider answers with an error is that error") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val down = UtxoQueryError.NetworkError("down for the test")
    val failing = Interposed(s.provider, _ => (), query = _ => Some(Future.successful(Left(down))))
    val vouchers =
      VoucherClient(SmttClient(failing, s.o, s.script, Bob.address, Bob.signer, verified = true))
    assert(vouchers.reclaim(voucher).await() == Left(SmttError.Query(down)))
  }

  test("a voucher whose amount or deadline does not fit a Long is refused as a value") {
    val s = Setup()
    val huge = BigInt(Long.MaxValue) + 1
    Seq(voucher.copy(amount = huge), voucher.copy(validUntil = huge)).foreach { v =>
      s.vouchers.redeem(v, signed(v)).await() match
        case Left(SmttError.Refused(reason)) => assert(reason.contains("does not fit"))
        case other                           => fail(s"expected a refusal, got $other")
    }
  }

  test("the address of a voucher is the hash of its family and its data, as the signed bytes") {
    val bytes = Builtins.serialiseData((FirstPolicy: ByteString, voucher).toData)
    assert(VoucherTreasury.signedBytes(FirstPolicy, voucher) == bytes)
    assert(VoucherClient.addressOf(FirstPolicy, voucher) == IntervalTree.addressOf(bytes))
    assert(Setup().second().kOf(voucher) != kOf(voucher))
    assert(
      JvmEd25519Signer.verify(authority, bytes, Signature.unsafeFromByteString(signed(voucher)))
    )
    val forged =
      Signature.unsafeFromByteString(VoucherClient.sign(FirstPolicy, voucher, impostorKey))
    assert(!JvmEd25519Signer.verify(authority, bytes, forged))
  }

object VoucherTest:
  /** The policy of the first family of every test. */
  val FirstPolicy: PolicyId = offchain(params(burn = Burn.Tombstone), costing).policyId

  /** The lovelace the treasury is funded with. */
  val Funded: Long = 100_000_000L

  /** The amount of the voucher of the tests. */
  val Amount: Long = 30_000_000L

  /** The length of a slot of the test environment. */
  val SlotMs: Long = env.slotConfig.slotLength

  /** The deadline of the voucher of the tests, in the future of the emulator's first slot. */
  val Deadline: Long = env.slotConfig.slotToTime(1000)

  /** The authority's signing key. */
  val authorityKey: SigningKey =
    SigningKey.unsafeFromByteString(Builtins.blake2b_256(ByteString.fromString("authority")))

  /** The authority's verification key, a parameter of the treasury. */
  val authority: VerificationKey = JvmEd25519Signer.derivePublicKey(authorityKey)

  /** A key that is not the authority's. */
  val impostorKey: SigningKey =
    SigningKey.unsafeFromByteString(Builtins.blake2b_256(ByteString.fromString("impostor")))

  /** The voucher of the tests: Charles may take `Amount` until `Deadline`. Bob sponsors every
    * transaction, so his change never counts as a payment to the beneficiary.
    */
  val voucher: Voucher = Voucher(
    ByteString.fromString("v-1"),
    PubKeyHash(Charles.addrKeyHash),
    BigInt(Amount),
    BigInt(Deadline)
  )

  /** Where the beneficiary is paid: the enterprise address of Charles's key. */
  val beneficiary: Address = VoucherClient.beneficiaryAddress(env.network, voucher.beneficiary)

  /** The authority's signature of `v`. */
  def signed(v: Voucher): ByteString = VoucherClient.sign(FirstPolicy, v, authorityKey)

  /** The address of `v`. */
  def kOf(v: Voucher): ByteString = VoucherClient.addressOf(FirstPolicy, v)

  /** Budgets the transaction's units evenly over `n` scripts, for a transaction that runs `n`. */
  def evalFor(n: Int): PlutusScriptEvaluator = PlutusScriptEvaluator.const(
    ExUnits(
      env.protocolParams.maxTxExecutionUnits.memory / n,
      env.protocolParams.maxTxExecutionUnits.steps / n
    )
  )

  /** Budgets one fifth of the transaction's per script, for a transaction that runs five. */
  val fifthEval: PlutusScriptEvaluator = evalFor(5)

  /** A redemption built by hand: the honest one from [[honest]], or one change of it.
    *
    * @param redeemer
    *   the redeemer of the treasury, `Redeem(voucher, signature)` when empty
    * @param paid
    *   the lovelace paid to `paidAt`
    * @param kept
    *   the lovelace written back to `keptAt`, out of the free treasury
    * @param alongside
    *   more UTxOs of the treasury's script spent with it
    * @param paidDatum
    *   the inline datum of the payment to `paidAt`
    * @param treasuryInputs
    *   whether the free treasury is spent; without it nothing is written back either
    * @param receipt
    *   the receipt output made of the chunk tag's value (the tag and 2 ADA), in place of the one
    *   [[SmttOffchain.add]] writes
    */
  case class RedeemShape(
      voucher: Voucher,
      signature: ByteString,
      k: ByteString,
      receiptDatum: Data,
      paid: Long,
      paidAt: Address,
      kept: Long,
      keptAt: Option[Address] = None,
      validTo: Option[Instant],
      alongside: Seq[Utxo] = Seq.empty,
      redeemer: Option[Data] = None,
      paidDatum: Option[Data] = None,
      treasuryInputs: Boolean = true,
      receipt: Option[Value => TransactionOutput] = None
  )

  /** The honest redemption of `v`, signed by the authority. */
  def honest(v: Voucher): RedeemShape = RedeemShape(
    voucher = v,
    signature = signed(v),
    k = kOf(v),
    receiptDatum = Receipt(v.id, v.beneficiary).toData,
    paid = v.amount.toLong,
    paidAt = VoucherClient.beneficiaryAddress(env.network, v.beneficiary),
    kept = Funded - v.amount.toLong,
    paidDatum = Some(kOf(v).toData),
    validTo = Some(Instant.ofEpochMilli(v.validUntil.toLong))
  )

  /** The inline datum of the receipt of `v`. */
  def receiptOf(v: Voucher): Data = Receipt(v.id, v.beneficiary).toData

  /** The seed of the second family of a test, Alice's second genesis UTxO. */
  val secondSeed: TransactionInput = Input(genesisHash, 1)

  /** A UTxO of Bob's in the genesis with a token of another policy, for the junk token tests. */
  val junkInput: TransactionInput = Input(genesisHash, 12)

  /** The token of [[junkInput]]. */
  val junk: AssetName = AssetName(ByteString.fromString("junk"))

  /** A `Tombstone` family with tag parameters `p` whose App is a voucher treasury of the authority
    * `authorityVk`, created by Alice and funded with `Funded` from her, and Bob's clients over it.
    *
    * @param traced
    *   whether Index and Minter carry error traces; the second family of a test runs without, so
    *   a transaction of both families fits
    * @param exclude
    *   Alice's UTxOs that creating and funding must leave alone, a later seed among them
    * @param referenced
    *   whether Index and Minter sit in reference UTxOs at Bob's address, which Alice deploys first,
    *   so a transaction of two families fits
    */
  class Treasury(
      val provider: Emulator,
      p: IndexParams,
      traced: Boolean,
      authorityVk: ByteString,
      exclude: Set[TransactionInput],
      referenced: Boolean = false
  ):
    private def bare(evaluator: PlutusScriptEvaluator): SmttOffchain =
      if traced then offchain(p, evaluator) else SmttOffchain(env, evaluator, p)

    /** The reference UTxOs of Index and Minter, when `referenced`. */
    val refs: Map[ScriptHash, Utxo] =
      if !referenced then Map.empty
      else
        val scripts = Seq(bare(noEval).indexScript, bare(noEval).minterScript)
        val tx = scripts
          .foldLeft(TxBuilder(env))((b, s) =>
            b.output(TransactionOutput(Bob.address, Value.ada(20), None, Some(ScriptRef(s))))
          )
          .complete(utxosOf(provider, Alice) -- exclude - bare(noEval).seedInput, Alice.address)
          .sign(Alice.signer)
          .transaction
        submitOk(provider, tx)
        scripts.map { s =>
          val index = tx.body.value.outputs.indexWhere(_.value.scriptRef.contains(ScriptRef(s)))
          s.scriptHash -> Utxo(TransactionInput(tx.id, index), tx.body.value.outputs(index).value)
        }.toMap

    /** The steps that run Index and Minter, from [[refs]] when it holds them. */
    val steps: ScriptSteps = ScriptSteps(refs)

    /** The off-chain API of the family with `evaluator`. */
    def builder(evaluator: PlutusScriptEvaluator): SmttOffchain =
      bare(evaluator).copy(scriptRefs = refs)

    /** The costed off-chain API of the family. */
    val o: SmttOffchain = builder(costing)

    /** The off-chain API of the family that skips the scripts, so failing transactions build. */
    val uncosted: SmttOffchain = builder(quarterEval)

    /** The treasury, with error traces. */
    val script: Script.PlutusV3 =
      VoucherContract.applied(VoucherParams(o.policyId, authorityVk)).withErrorTraces.script

    /** The enterprise address of the treasury. */
    val treasuryAt: Address = VoucherClient.treasuryAddress(env.network, script)

    private def alice: Utxos = utxosOf(provider, Alice) -- exclude

    submitOk(provider, o.create(alice, script, None, Alice.address, Alice.signer))
    submitOk(
      provider,
      TxBuilder(env)
        .payTo(treasuryAt, Value.lovelace(Funded), VoucherClient.FundsDatum)
        .complete(alice, Alice.address)
        .sign(Alice.signer)
        .transaction
    )

    /** Bob's client of the family. */
    val client: SmttClient =
      SmttClient(provider, o, script, Bob.address, Bob.signer, verified = true)

    /** Bob's voucher client. */
    val vouchers: VoucherClient = VoucherClient(client)

    /** The address of `v` in this family. */
    def kOf(v: Voucher): ByteString = VoucherClient.addressOf(o.policyId, v)

    /** The authority's signature of `v` for this family. */
    def signed(v: Voucher): ByteString = VoucherClient.sign(o.policyId, v, authorityKey)

    /** The honest redemption of `v` in this family. */
    def honest(v: Voucher): RedeemShape =
      VoucherTest.honest(v).copy(signature = signed(v), k = kOf(v), paidDatum = Some(kOf(v).toData))

    /** The UTxOs of the treasury that hold no token of the family. */
    def freeTreasury: Utxos = utxosAt(provider, treasuryAt).filter((_, out) =>
      !out.value.assets.assets.contains(o.policyId)
    )

    /** The redemption of `shape`, sponsored by Bob, built without running the scripts, with the
      * steps `more` of the caller after its own.
      */
    def redeemTx(
        shape: RedeemShape,
        evaluator: PlutusScriptEvaluator = quarterEval,
        more: TxBuilder => TxBuilder = identity
    ): Transaction =
      val interval = ok(client.intervalOf(shape.k).await())
      val redeemer =
        shape.redeemer.getOrElse(VoucherRedeemer.Redeem(shape.voucher, shape.signature).toData)
      val spent =
        (if shape.treasuryInputs then freeTreasury.toSeq.map(Utxo(_)) else Seq.empty) ++
          shape.alongside
      val extra: TxBuilder => TxBuilder = b =>
        val inputs = spent.foldLeft(b)((acc, u) => acc.spend(u, redeemer, script))
        val paid = shape.paidDatum.fold(
          inputs.payTo(shape.paidAt, Value.lovelace(shape.paid))
        )(d => inputs.payTo(shape.paidAt, Value.lovelace(shape.paid), d))
        val kept =
          if !shape.treasuryInputs then paid
          else
            paid.payTo(
              shape.keptAt.getOrElse(treasuryAt),
              Value.lovelace(shape.kept),
              VoucherClient.FundsDatum
            )
        more(shape.validTo.fold(kept)(kept.validTo))
      shape.receipt match
        case None =>
          builder(evaluator).add(
            utxosOf(provider, Bob),
            interval,
            shape.k,
            script,
            shape.receiptDatum,
            redeemer,
            Bob.address,
            Bob.signer,
            extra = extra
          )
        case Some(receipt) =>
          extra(
            addSteps(shape.k, shape.receiptDatum, redeemer, Some(receipt))(
              TxBuilder(env, evaluator)
            )
          )
            .complete(utxosOf(provider, Bob), Bob.address)
            .sign(Bob.signer)
            .transaction

    /** The steps of an add of `k` in this family, as [[SmttOffchain.add]] builds them, for a
      * transaction that also adds in another family, or with the receipt `receipt` makes of the
      * chunk tag's value (the tag and 2 ADA) in place of the honest one.
      */
    def addSteps(
        k: ByteString,
        receiptDatum: Data,
        redeemer: Data,
        receipt: Option[Value => TransactionOutput] = None
    ): TxBuilder => TxBuilder =
      b =>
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
          def holding(n: AssetName) =
            outputs.indexWhere(_.value.assets.assets.get(o.policyId).exists(_.contains(n)))
          MinterAction
            .Add(
              k,
              BigInt(tx.body.value.inputs.toSeq.indexOf(interval.input)),
              BigInt(outputs.indexWhere(_.address == interval.output.address)),
              BigInt(holding(name))
            )
            .toData
        val referencing = steps.referencing(b, o.indexScript, o.minterScript)
        val spent =
          steps.spend(referencing, interval, (_: Transaction) => ().toData, o.indexScript)
        val minted =
          steps.mint(spent, o.minterScript, Map(name -> 1L), mintRedeemer).output(written)
        val receiptAdded = receipt.fold(
          minted.payTo(treasuryAt, Value.asset(o.policyId, name, 1L), receiptDatum)
        )(r => minted.output(r(Value.asset(o.policyId, name, 1L, Coin.ada(2)))))
        receiptAdded
          .withdrawRewards(
            StakeAddress(env.network, StakePayload.Script(script.scriptHash)),
            Coin.zero,
            TwoArgumentPlutusScriptWitness.attached(script, redeemer)
          )

    /** The reclaim of [[voucher]]'s receipt paid to `payee`, built without running the scripts. */
    def reclaimTx(
        payee: Address = beneficiary,
        tag: Option[Data] = Some(kOf(voucher).toData),
        extra: TxBuilder => TxBuilder = identity
    ): Transaction =
      val receipt = ok(client.lookupRaw(kOf(voucher)).await()).get
      val coin = Value(receipt.output.value.coin)
      val paid: TxBuilder => TxBuilder =
        b => tag.fold(b.payTo(payee, coin))(d => b.payTo(payee, coin, d))
      uncosted.burn(
        utxosOf(provider, Bob),
        receipt,
        script,
        VoucherRedeemer.Reclaim(kOf(voucher)).toData,
        Bob.address,
        Bob.signer,
        extra = paid.andThen(extra)
      )

  /** The emulator of a test, the first family on it, and how to make a second one.
    *
    * @param fakeReceipt
    *   whether the genesis holds a receipt of [[voucher]] at the treasury with a datum hash
    *   instead of an inline receipt, which only a forged ledger state can have
    * @param junkToken
    *   whether Bob holds [[junk]] from the genesis
    * @param tracedMinter
    *   whether the first family's Index and Minter carry error traces; a transaction of both
    *   families that must reach a treasury's message fits only without them. [[FirstPolicy]] is
    *   the traced family's, so `fakeReceipt` needs them
    * @param referenced
    *   whether the first family's Index and Minter sit in reference UTxOs, so a transaction of both
    *   families fits
    */
  case class Setup(
      fakeReceipt: Boolean = false,
      junkToken: Boolean = false,
      tracedMinter: Boolean = true,
      referenced: Boolean = false
  ):
    private val p = params(burn = Burn.Tombstone)

    private val firstAt = VoucherClient.treasuryAddress(
      env.network,
      VoucherContract.applied(VoucherParams(FirstPolicy, authority)).withErrorTraces.script
    )

    private val fakeInput = Input(genesisHash, 9)

    private val fakeOutput = TransactionOutput.Shelley(
      firstAt,
      Value.asset(FirstPolicy, chunk(kOf(voucher)), 1L, Coin.ada(2)),
      Some(DatumOption.Inline(VoucherClient.FundsDatum).dataHash)
    )

    /** The emulator. */
    val provider: Emulator = newProvider(
      (if fakeReceipt then Map(fakeInput -> fakeOutput) else Map.empty) ++
        (if junkToken then
           Map(
             junkInput -> Output(
               Bob.address,
               Value.asset(InitTest.foreignPolicy, junk, 1L, Coin.ada(5))
             )
           )
         else Map.empty)
    )

    /** The first family of the authority's key, traced unless told otherwise. */
    val first: Treasury =
      Treasury(provider, p, traced = tracedMinter, authority, Set(secondSeed), referenced)

    /** A second family on the same emulator, seeded by [[secondSeed]], of `authorityVk`, with Index
      * and Minter in reference UTxOs when `referenced`.
      */
    def second(authorityVk: ByteString = authority, referenced: Boolean = false): Treasury =
      Treasury(
        provider,
        IndexParams.of(secondSeed, FamilyRules(4, Burn.Tombstone)),
        traced = false,
        authorityVk,
        Set.empty,
        referenced
      )

    /** The costed off-chain API of the first family. */
    val o: SmttOffchain = first.o

    /** The uncosted off-chain API of the first family. */
    val uncosted: SmttOffchain = first.uncosted

    /** The first treasury. */
    val script: Script.PlutusV3 = first.script

    /** The enterprise address of the first treasury. */
    val treasuryAt: Address = first.treasuryAt

    /** Bob's client of the first family. */
    val client: SmttClient = first.client

    /** Bob's voucher client of the first family. */
    val vouchers: VoucherClient = first.vouchers

    /** The treasury's script with a staking part of someone else. */
    val stakedTreasury: Address = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Script(script.scriptHash),
      ShelleyDelegationPart.Script(o.policyId)
    )

    /** The beneficiary's key with a staking part that is not the beneficiary's. */
    val stakedBeneficiary: Address = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Key(AddrKeyHash.fromByteString(voucher.beneficiary.hash)),
      ShelleyDelegationPart.Script(o.policyId)
    )

    /** The free UTxOs of the first treasury. */
    def freeTreasury: Utxos = first.freeTreasury

    /** A redemption in the first family: see [[Treasury.redeemTx]]. */
    def redeemTx(
        shape: RedeemShape,
        evaluator: PlutusScriptEvaluator = quarterEval,
        more: TxBuilder => TxBuilder = identity
    ): Transaction = first.redeemTx(shape, evaluator, more)

    /** A reclaim in the first family: see [[Treasury.reclaimTx]]. */
    def reclaimTx(
        payee: Address = beneficiary,
        tag: Option[Data] = Some(kOf(voucher).toData),
        extra: TxBuilder => TxBuilder = identity
    ): Transaction = first.reclaimTx(payee, tag, extra)

    /** The reclaim of the forged receipt of [[voucher]], built by hand: [[SmttOffchain.burn]]
      * spends only a chunk with an inline datum.
      */
    def fakeReclaimTx: Transaction =
      val k = kOf(voucher)
      val redeemer = VoucherRedeemer.Reclaim(k).toData
      def burn(tx: Transaction): Data =
        MinterAction.Burn(k, BigInt(tx.body.value.inputs.toSeq.indexOf(fakeInput)), 0, 0).toData
      TxBuilder(env, quarterEval)
        .spend(
          Utxo(fakeInput, fakeOutput),
          ThreeArgumentPlutusScriptWitness
            .attached(script, redeemer, Datum.DatumValue(VoucherClient.FundsDatum))
        )
        .mint(uncosted.minterScript, Map(chunk(k) -> -1L), burn)
        .withdrawRewards(
          StakeAddress(env.network, StakePayload.Script(script.scriptHash)),
          Coin.zero,
          TwoArgumentPlutusScriptWitness.attached(script, redeemer)
        )
        .payTo(beneficiary, Value(fakeOutput.value.coin))
        .complete(utxosOf(provider, Bob), Bob.address)
        .sign(Bob.signer)
        .transaction
