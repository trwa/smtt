package smtt.attack

import java.time.Instant

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{Address, StakeAddress, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.crypto.ed25519.JvmEd25519Signer
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{Builtins, ByteString, Data}
import scalus.utils.await
import smtt.AddTest.{chunk, datumOf}
import smtt.BurnTest.lovelaceOf
import smtt.ClientTest.ok
import smtt.TagFixture.{*, given}
import smtt.example.voucher.VoucherClient
import smtt.example.voucher.VoucherTest.*
import smtt.example.voucher.onchain.{Receipt, Voucher, VoucherRedeemer}
import smtt.offchain.{SmttError, SmttOffchain}
import smtt.onchain.{Burn, FamilyRules, IndexParams, IntervalDatum, MinterAction, Pool}

/** Attacks on the voucher treasury: re-encodings, shared payments across treasuries, redeemers
  * that disagree, receipts in the wrong place.
  */
class VoucherAttackTest extends AnyFunSuite:
  import VoucherAttackTest.*

  test("a voucher re-encoded with an extra field fails the signature, and the pool after use") {
    val s = Setup()
    val longer = VoucherRedeemer.Redeem(voucher, signed(voucher)).toData match
      case Data.Constr(tag, OnchainList.Cons(Data.Constr(vTag, fields), rest)) =>
        Data.Constr(tag, OnchainList.Cons(Data.Constr(vTag, fields :+ Data.I(7)), rest))
      case other => other
    val variant = honest(voucher).copy(redeemer = Some(longer))
    submitFails(s.provider, s.redeemTx(variant), "Voucher: bad signature")
    submitOk(s.provider, s.redeemTx(honest(voucher)))
    submitFails(s.provider, s.redeemTx(variant), "Add: address already minted")
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == Amount)
  }

  test("a signature over another encoding of the same voucher fails") {
    val s = Setup()
    val extended = voucher.toData match
      case Data.Constr(tag, fields) => Data.Constr(tag, fields :+ Data.I(7))
      case other                    => other
    val bytes = Builtins.serialiseData(
      Data.Constr(BigInt(0), OnchainList.from(Seq(Data.B(s.o.policyId), extended)))
    )
    val signature = JvmEd25519Signer.sign(authorityKey, bytes)
    submitFails(
      s.provider,
      s.redeemTx(honest(voucher).copy(signature = signature)),
      "Voucher: bad signature"
    )
  }

  test("a voucher naming the treasury's hash as beneficiary is not paid by the treasury itself") {
    val s = Setup()
    val self = voucher.copy(beneficiary = PubKeyHash(s.script.scriptHash))
    val shape = honest(self).copy(
      paidAt = s.treasuryAt,
      paidDatum = Some(kOf(self).toData),
      kept = Funded - Amount
    )
    submitFails(s.provider, s.redeemTx(shape), "Voucher: beneficiary underpaid")
  }

  test("spend redeemers naming a richer voucher do not raise the withdrawal's allowance") {
    val s = Setup()
    val richer = voucher.copy(id = ByteString.fromString("rich"), amount = BigInt(Amount * 3))
    val richRedeemer = VoucherRedeemer.Redeem(richer, signed(richer)).toData
    val free = s.freeTreasury.toSeq.map(Utxo(_))
    val shape = honest(voucher).copy(treasuryInputs = false, paid = Amount * 3)
    val raid: TxBuilder => TxBuilder = b =>
      free
        .foldLeft(b)((acc, u) => acc.spend(u, richRedeemer, s.script))
        .payTo(s.treasuryAt, Value.lovelace(Funded - Amount * 3), VoucherClient.FundsDatum)
    submitFails(s.provider, s.redeemTx(shape, more = raid), "Voucher: treasury overspent")
  }

  test("two vouchers in one transaction: a second chunk tag beside the first fails") {
    val s = Setup()
    val second = voucher.copy(id = ByteString.fromString("v-2"))
    val k2 = kOf(second)
    val interval = ok(s.client.intervalOf(k2).await())
    def addSecond(tx: Transaction): Data =
      val outputs = tx.body.value.outputs.map(_.value)
      MinterAction
        .Add(
          k2,
          BigInt(tx.body.value.inputs.toSeq.indexOf(interval.input)),
          BigInt(outputs.indexWhere(_.address == interval.output.address)),
          BigInt(
            outputs.indexWhere(
              _.value.assets.assets.get(s.o.policyId).exists(_.contains(chunk(k2)))
            )
          )
        )
        .toData
    val both: TxBuilder => TxBuilder = b =>
      b.mint(s.uncosted.minterScript, Map(chunk(k2) -> 1L), addSecond)
        .payTo(
          s.treasuryAt,
          Value.asset(s.o.policyId, chunk(k2), 1L),
          Receipt(second.id, second.beneficiary).toData
        )
        .payTo(paidTo(second), Value.lovelace(Amount), k2.toData)
    submitFails(s.provider, s.redeemTx(honest(voucher), more = both), "Add: wrong tokens minted")
  }

  test("a parasitic family naming the treasury as App cannot add into it beside a redemption") {
    val s = Setup(referenced = true)
    val parasite =
      SmttOffchain(env, quarterEval, IndexParams.of(secondSeed, FamilyRules(4, Burn.Tombstone)))
    val alice = utxosOf(s.provider, Alice)
    submitOk(
      s.provider,
      parasite.create(alice, s.script, None, Alice.address, Alice.signer, registered = true)
    )
    val root = Utxo(utxosAt(s.provider, parasite.intervalAddress(None)).head)
    val k = kOf(voucher.copy(id = ByteString.fromString("parasite")))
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
        .payTo(s.treasuryAt, Value.asset(parasite.policyId, name, 1L), k.toData)
    submitFails(
      s.provider,
      s.redeemTx(honest(voucher), evalFor(8), more),
      "Voucher: treasury overspent"
    )
    submitOk(s.provider, s.redeemTx(honest(voucher)))
  }

  test("one payment cannot serve a redemption in one treasury and a reclaim in another") {
    val s = Setup(tracedMinter = false)
    val t2 = s.second(referenced = true)
    assert(t2.vouchers.redeem(voucher, t2.signed(voucher)).await().isRight)
    val receipt = ok(t2.client.lookupRaw(t2.kOf(voucher)).await()).get
    val reclaim = VoucherRedeemer.Reclaim(t2.kOf(voucher)).toData
    val receiptCoin = receipt.output.value.coin.value
    def burn(tx: Transaction): Data =
      MinterAction
        .Burn(t2.kOf(voucher), BigInt(tx.body.value.inputs.toSeq.indexOf(receipt.input)), 0, 0)
        .toData
    val more: TxBuilder => TxBuilder = b =>
      t2.steps
        .mint(
          t2.steps.referencing(b, t2.o.minterScript).spend(receipt, reclaim, t2.script),
          t2.o.minterScript,
          Map(chunk(t2.kOf(voucher)) -> -1L),
          burn
        )
        .withdrawRewards(
          StakeAddress(env.network, StakePayload.Script(t2.script.scriptHash)),
          Coin.zero,
          TwoArgumentPlutusScriptWitness.attached(t2.script, reclaim)
        )
    val shared = s.first.honest(voucher).copy(paid = Amount + receiptCoin)
    submitFails(
      s.provider,
      s.redeemTx(shared, evalFor(8), more),
      "Voucher: reclaim not paid to beneficiary"
    )
  }

  test("two treasuries both drained by one shared payment to their common beneficiary fails") {
    val s = Setup(tracedMinter = false)
    val t2 = s.second(referenced = true)
    val r2 = VoucherRedeemer.Redeem(voucher, t2.signed(voucher)).toData
    val free2 = t2.freeTreasury.toSeq.map(Utxo(_))
    val more: TxBuilder => TxBuilder = b =>
      val added =
        t2.addSteps(t2.kOf(voucher), Receipt(voucher.id, voucher.beneficiary).toData, r2)(b)
      free2
        .foldLeft(added)((acc, u) => acc.spend(u, r2, t2.script))
        .payTo(t2.treasuryAt, Value.lovelace(Funded - Amount), VoucherClient.FundsDatum)
    submitFails(
      s.provider,
      s.redeemTx(s.first.honest(voucher), evalFor(8), more),
      "Voucher: beneficiary underpaid"
    )
  }

  test("a receipt at the treasury's script with a staking part of someone else fails") {
    val s = Setup()
    val staked = (value: Value) =>
      TransactionOutput(s.stakedTreasury, value, Receipt(voucher.id, voucher.beneficiary).toData)
    submitFails(s.provider, redemption(s.first, voucher, staked), "Voucher: wrong receipt")
  }

  test("a receipt that carries the treasury's change instead of a funds output fails") {
    val s = Setup()
    val swallowing = (value: Value) =>
      TransactionOutput(
        s.treasuryAt,
        value + Value.lovelace(Funded - Amount),
        Receipt(voucher.id, voucher.beneficiary).toData
      )
    submitFails(
      s.provider,
      redemption(s.first, voucher, swallowing, keep = false),
      "Voucher: treasury overspent"
    )
  }

  test("the redemption built by hand with an honest receipt passes") {
    val s = Setup()
    val plain = (value: Value) =>
      TransactionOutput(s.treasuryAt, value, Receipt(voucher.id, voucher.beneficiary).toData)
    submitOk(s.provider, redemption(s.first, voucher, plain))
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == Amount)
  }

  test("the client refuses a voucher of amount zero or below before spending the sponsor's ADA") {
    val s = Setup()
    val zero = voucher.copy(id = ByteString.fromString("zero"), amount = BigInt(0))
    val negative = voucher.copy(id = ByteString.fromString("negative"), amount = BigInt(-5_000_000))
    Seq(zero, negative).foreach { v =>
      val before = lovelaceOf(utxosOf(s.provider, Bob))
      s.vouchers.redeem(v, signed(v)).await() match
        case Left(SmttError.Refused(reason)) => assert(reason.contains("not positive"))
        case other => fail(s"expected a refusal of amount ${v.amount}, got $other")
      assert(lovelaceOf(utxosOf(s.provider, Bob)) == before)
    }
  }

  test("on-chain a voucher of amount zero takes nothing from the treasury") {
    val s = Setup()
    val zero = voucher.copy(id = ByteString.fromString("zero"), amount = BigInt(0))
    submitFails(
      s.provider,
      s.redeemTx(honest(zero).copy(paid = 2_000_000L, kept = Funded - 1)),
      "Voucher: treasury overspent"
    )
    submitOk(s.provider, s.redeemTx(honest(zero).copy(paid = 2_000_000L, kept = Funded)))
    assert(lovelaceOf(s.freeTreasury) == Funded)
  }

  test("on-chain a voucher of a negative amount makes the treasury gain that amount") {
    val s = Setup()
    val negative = voucher.copy(id = ByteString.fromString("negative"), amount = BigInt(-5_000_000))
    val shape = honest(negative).copy(paid = 2_000_000L)
    submitFails(s.provider, s.redeemTx(shape.copy(kept = Funded)), "Voucher: treasury overspent")
    submitOk(s.provider, s.redeemTx(shape.copy(kept = Funded + 5_000_000L)))
    assert(lovelaceOf(s.freeTreasury) == Funded + 5_000_000L)
  }

object VoucherAttackTest:
  /** A redemption of `v` in `t` built by hand, with the receipt output `receipt` makes of the
    * chunk tag's value (2 ADA and the tag): the honest steps otherwise, the free treasury spent and
    * written back less the amount unless `keep` is false.
    */
  def redemption(
      t: Treasury,
      v: Voucher,
      receipt: Value => TransactionOutput,
      keep: Boolean = true,
      evaluator: PlutusScriptEvaluator = quarterEval
  ): Transaction =
    val k = t.kOf(v)
    val name = chunk(k)
    val redeemer = VoucherRedeemer.Redeem(v, t.signed(v)).toData
    val interval = ok(t.client.intervalOf(k).await())
    val old = datumOf(interval)
    val written = TransactionOutput(
      interval.output.address,
      Value(interval.output.value.coin + Coin.ada(1), interval.output.value.assets),
      IntervalDatum(Pool.insert(k, old.names), old.app, old.minter).toData
    )
    val receiptOut = receipt(Value.asset(t.o.policyId, name, 1L, Coin.ada(2)))
    def mintRedeemer(tx: Transaction): Data =
      val outputs = tx.body.value.outputs.map(_.value)
      MinterAction
        .Add(
          k,
          BigInt(tx.body.value.inputs.toSeq.indexOf(interval.input)),
          BigInt(outputs.indexWhere(_.address == interval.output.address)),
          BigInt(
            outputs.indexWhere(_.value.assets.assets.get(t.o.policyId).exists(_.contains(name)))
          )
        )
        .toData
    val free = t.freeTreasury.toSeq.map(Utxo(_))
    val taken = free.map(_.output.value.coin.value).sum
    val base = TxBuilder(env, evaluator)
      .spend(interval, (_: Transaction) => ().toData, t.uncosted.indexScript)
      .mint(t.uncosted.minterScript, Map(name -> 1L), mintRedeemer)
      .output(written)
      .output(receiptOut)
      .withdrawRewards(
        StakeAddress(env.network, StakePayload.Script(t.script.scriptHash)),
        Coin.zero,
        TwoArgumentPlutusScriptWitness.attached(t.script, redeemer)
      )
    val spent = free.foldLeft(base)((b, u) => b.spend(u, redeemer, t.script))
    val paid = spent.payTo(
      VoucherClient.beneficiaryAddress(env.network, v.beneficiary),
      Value.lovelace(v.amount.toLong),
      k.toData
    )
    val kept =
      if keep then
        paid.payTo(t.treasuryAt, Value.lovelace(taken - v.amount.toLong), VoucherClient.FundsDatum)
      else paid
    kept
      .validTo(Instant.ofEpochMilli(v.validUntil.toLong))
      .complete(utxosOf(t.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction

  /** The enterprise address of `v`'s beneficiary. */
  def paidTo(v: Voucher): Address = VoucherClient.beneficiaryAddress(env.network, v.beneficiary)
