package smtt.attack

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{StakeAddress, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.txbuilder.{TwoArgumentPlutusScriptWitness, TxBuilder}
import scalus.testing.kit.Party.{Alice, Bob}
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import smtt.AddTest.{addr, chunk, contractAddress, intervalOf, scriptOf, stakeOf}
import smtt.TagFixture.{*, given}
import smtt.example.voucher.VoucherTest
import smtt.onchain.MinterAction

/** The ledger's own rules turned against the family: certificates, withdrawals, reward balances,
  * collateral and reference inputs.
  */
class LedgerAttackTest extends AnyFunSuite:

  test("a DRep registration of App's credential is refused by App") {
    val (provider, o, _) = createSetup()
    val _ = created(provider, o)
    val v = contractOf(o).script
    val tx = TxBuilder(env, noEval)
      .registerDRep(
        Credential.ScriptHash(v.scriptHash),
        None,
        TwoArgumentPlutusScriptWitness.attached(v, ().toData)
      )
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitFails(provider, tx, "Ram: certificate refused")
  }

  Seq("Minter" -> false, "Index" -> true).foreach { (name, bounds) =>
    val message = if bounds then "Index: purpose not supported" else "Minter: purpose not supported"

    test(s"a DRep registration of $name's credential fails") {
      val (provider, o, uncosted) = createSetup()
      val _ = created(provider, o)
      val tx = TxBuilder(env, noEval)
        .registerDRep(
          Credential.ScriptHash(scriptOf(uncosted, bounds).scriptHash),
          None,
          TwoArgumentPlutusScriptWitness.attached(scriptOf(o, bounds), ().toData)
        )
        .complete(utxosOf(provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction
      submitFails(provider, tx, message)
    }

    test(s"a vote delegation of $name's registered credential fails") {
      val (provider, o, uncosted) = createSetup()
      val _ = created(provider, o)
      val stake = stakeOf(uncosted, bounds)
      val register = TxBuilder(env, noEval)
        .registerStake(stake)
        .complete(utxosOf(provider, Bob), Bob.address)
        .sign(Bob.signer)
        .transaction
      submitOk(provider, register)
      val delegate = TxBuilder(env, noEval)
        .delegateVoteToDRep(
          stake,
          DRep.AlwaysAbstain,
          TwoArgumentPlutusScriptWitness.attached(scriptOf(o, bounds), ().toData)
        )
        .complete(utxosOf(provider, Bob), Bob.address)
        .sign(Bob.signer)
        .transaction
      submitFails(provider, delegate, message)
    }
  }

  test("an interval offered as collateral is refused by the ledger") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val v = contractOf(o).script
    val tx = TxBuilder(env, noEval)
      .withdrawRewards(
        StakeAddress(env.network, StakePayload.Script(v.scriptHash)),
        Coin.zero,
        TwoArgumentPlutusScriptWitness.attached(v, ().toData)
      )
      .requireSignature(AddrKeyHash.fromByteString(Alice.addrKeyHash))
      .complete(utxosOf(provider, Alice), Alice.address)
      .transaction
    // The builder refuses a script UTxO as collateral, so the body is changed after it.
    val stolen = Alice.signer.sign(
      tx.withBody(_.copy(collateralInputs = TaggedSortedSet(interval.input)))
    )
    submitFails(provider, stolen, "collateral contains non-VKey addresses")
  }

  test("an add that only references the interval, never spending it, fails") {
    val (provider, o, uncosted) = createSetup()
    val _ = created(provider, o)
    val interval = intervalOf(provider, uncosted)
    val v = contractOf(o).script
    val k = addr(5)
    val tx = TxBuilder(env, quarterEval)
      .references(interval)
      .mint(
        uncosted.minterScript,
        Map(chunk(k) -> 1L),
        (t: Transaction) =>
          val outputs = t.body.value.outputs.map(_.value)
          val chunkOut = outputs.indexWhere(_.value.assets.assets.contains(uncosted.policyId))
          MinterAction.Add(k, BigInt(0), BigInt(chunkOut), BigInt(chunkOut)).toData
      )
      .payTo(
        contractAddress(v),
        Value.asset(uncosted.policyId, chunk(k), 1L),
        ByteString.fromString("chunk").toData
      )
      .withdrawRewards(
        StakeAddress(env.network, StakePayload.Script(v.scriptHash)),
        Coin.zero,
        TwoArgumentPlutusScriptWitness.attached(v, ().toData)
      )
      .requireSignature(AddrKeyHash.fromByteString(Alice.addrKeyHash))
      .complete(utxosOf(provider, Alice), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitFails(provider, tx, "Interval: must hold exactly two boundary tokens")
  }

  test("a vote delegation of the treasury's stake credential is refused") {
    val s = VoucherTest.Setup()
    val tx = TxBuilder(env, quarterEval)
      .delegateVoteToDRep(
        StakeAddress(env.network, StakePayload.Script(s.script.scriptHash)),
        DRep.AlwaysAbstain,
        TwoArgumentPlutusScriptWitness.attached(s.script, ().toData)
      )
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Voucher: certificate refused")
  }

  test("a DRep registration of the treasury's credential is refused") {
    val s = VoucherTest.Setup()
    val tx = TxBuilder(env, quarterEval)
      .registerDRep(
        Credential.ScriptHash(s.script.scriptHash),
        None,
        TwoArgumentPlutusScriptWitness.attached(s.script, ().toData)
      )
      .complete(utxosOf(s.provider, Bob), Bob.address)
      .sign(Bob.signer)
      .transaction
    submitFails(s.provider, tx, "Voucher: certificate refused")
  }
