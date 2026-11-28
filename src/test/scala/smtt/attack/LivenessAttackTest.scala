package smtt.attack

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.ledger.*
import scalus.cardano.txbuilder.TxBuilder
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import scalus.utils.await
import smtt.AddTest.{addr, datumOf, fakedSetup, intervalOf, intervalWithLower, pool}
import smtt.BurnTest.lovelaceOf
import smtt.ClientTest
import smtt.ClientTest.{chunkDatum, ok}
import smtt.InitTest
import smtt.SplitTest
import smtt.TagFixture.{*, given}
import smtt.example.voucher.VoucherClient
import smtt.example.voucher.VoucherTest.*
import smtt.example.voucher.onchain.{Receipt, Voucher, VoucherRedeemer}

/** Griefing and liveness: what an attacker can make expensive or slow without breaking an
  * invariant. Each test documents the behavior as it is.
  */
class LivenessAttackTest extends AnyFunSuite:
  import LivenessAttackTest.*

  test("front-running: Bob registers App's stake credential first, and create still succeeds") {
    val (provider, o, _) = createSetup()
    val v = contractOf(o).script
    submitOk(provider, MinterAttackTest.registration(provider, v))
    val client = ClientTest.clientOf(provider, o)
    assert(client.create(None).await().isRight)
    assert(client.addRaw(addr(5), chunkDatum, ClientTest.auth).await().isRight)
    assert(datumOf(intervalOf(provider, o)).names == pool(5))
  }

  test("an add still works when App's reward account holds a balance") {
    val (provider, o, _) = createSetup()
    val _ = created(provider, o)
    val v = contractOf(o).script
    provider.addRewards(Credential.ScriptHash(v.scriptHash), Coin.ada(500))
    val before = lovelaceOf(utxosOf(provider, Alice))
    val client = ClientTest.clientOf(provider, o)
    assert(client.addRaw(addr(5), chunkDatum, ClientTest.auth).await().isRight)
    assert(provider.getDelegation(Credential.ScriptHash(v.scriptHash)).rewards == Coin.zero)
    assert(lovelaceOf(utxosOf(provider, Alice)) > before + Coin.ada(495).value)
  }

  test("a redemption and a reclaim still work when the treasury's reward account holds a balance") {
    val s = Setup()
    val treasury = Credential.ScriptHash(s.script.scriptHash)
    s.provider.addRewards(treasury, Coin.ada(500))
    val beforeRedeem = lovelaceOf(utxosOf(s.provider, Bob))
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    assert(lovelaceOf(utxosAt(s.provider, beneficiary)) == Amount)
    assert(lovelaceOf(utxosOf(s.provider, Bob)) > beforeRedeem + Coin.ada(495).value)
    s.provider.addRewards(treasury, Coin.ada(7))
    val beforeReclaim = lovelaceOf(utxosOf(s.provider, Bob))
    assert(s.vouchers.reclaim(voucher).await().isRight)
    assert(s.provider.getDelegation(treasury).rewards == Coin.zero)
    assert(lovelaceOf(utxosOf(s.provider, Bob)) > beforeReclaim + Coin.ada(6).value)
  }

  test("anyone may reclaim a receipt, and with it consolidate the treasury under a redemption") {
    val s = Setup()
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    val second = voucher.copy(id = ByteString.fromString("v-2"))
    val snapshot = s.redeemTx(honest(second))
    val receipt = ok(s.client.lookupRaw(kOf(voucher)).await()).get
    val free = s.freeTreasury.toSeq.map(Utxo(_))
    val taken = free.map(_.output.value.coin.value).sum
    val consolidate: TxBuilder => TxBuilder = b =>
      free
        .foldLeft(b)((acc, u) => acc.spend(u, ().toData, s.script))
        .payTo(beneficiary, Value(receipt.output.value.coin), kOf(voucher).toData)
        .payTo(s.treasuryAt, Value.lovelace(taken), VoucherClient.FundsDatum)
    val grief = s.uncosted.burn(
      utxosOf(s.provider, Alice),
      receipt,
      s.script,
      VoucherRedeemer.Reclaim(kOf(voucher)).toData,
      Alice.address,
      Alice.signer,
      extra = consolidate
    )
    submitOk(s.provider, grief)
    assert(lovelaceOf(s.freeTreasury) == taken)
    submitFails(s.provider, snapshot, "UtxoNotAvailable")
    assert(s.vouchers.redeem(second, signed(second)).await().isRight)
  }

  test("a receipt given a reference script and a junk token is refused, so no reclaim costs more") {
    val s = Setup(junkToken = true)
    val heavy = voucher.copy(id = ByteString.fromString("heavy"))
    val unrelated = contractOf(s.o).script
    submitFails(
      s.provider,
      VoucherAttackTest.redemption(s.first, heavy, loaded(s, heavy, unrelated)),
      "Voucher: wrong receipt"
    )
  }

  test("a receipt carrying Minter as its reference script is refused") {
    val s = Setup()
    val scripted = (value: Value) =>
      TransactionOutput.Babbage(
        s.treasuryAt,
        value,
        Some(DatumOption.Inline(Receipt(voucher.id, voucher.beneficiary).toData)),
        Some(ScriptRef(s.uncosted.minterScript))
      )
    submitFails(
      s.provider,
      VoucherAttackTest.redemption(s.first, voucher, scripted),
      "Voucher: wrong receipt"
    )
    assert(s.vouchers.redeem(voucher, signed(voucher)).await().isRight)
    assert(s.vouchers.reclaim(voucher).await().isRight)
    assert(s.client.lookupRaw(kOf(voucher)).await() == Right(None))
  }

  test("any split sweeps the junk sent to Index's address: an interval alone is protected") {
    val (provider, _, uncosted) = fakedSetup(Seq(SplitTest.full))
    val lock = TxBuilder(env, noEval)
      .payTo(uncosted.intervalAddress(None), Value.ada(5), ())
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(provider, lock)
    val junk = Utxo(
      utxosAt(provider, uncosted.intervalAddress(None))
        .find((_, out) => !out.value.assets.assets.contains(uncosted.indexId))
        .get
    )
    val interval = intervalWithLower(provider, uncosted, BigInt(100))
    val honest = SplitTest.honest(uncosted, interval)
    val shape =
      honest.copy(right = SplitTest.withCoin(honest.right, Coin.ada(2)), alongside = Seq(junk))
    val before = lovelaceOf(utxosOf(provider, Bob))
    submitOk(provider, SplitTest.splitTx(provider, uncosted, interval, shape, Bob))
    assert(provider.utxos.get(junk.input).isEmpty)
    assert(lovelaceOf(utxosOf(provider, Bob)) > before)
  }

object LivenessAttackTest:
  /** The receipt of `v` loaded by its redeemer: 40 ADA, a junk token and `script` as its reference
    * script.
    */
  def loaded(s: Setup, v: Voucher, script: Script.PlutusV3): Value => TransactionOutput =
    value =>
      TransactionOutput.Babbage(
        s.treasuryAt,
        Value(Coin.ada(40), value.assets) + Value.asset(InitTest.foreignPolicy, junk, 1L),
        Some(DatumOption.Inline(Receipt(v.id, v.beneficiary).toData)),
        Some(ScriptRef(script))
      )
