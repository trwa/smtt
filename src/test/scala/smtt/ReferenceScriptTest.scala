package smtt

import scala.util.Try

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.TxBuilder
import scalus.testing.kit.Party.{Alice, Bob, Charles}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import scalus.utils.await
import smtt.ClientTest.ok
import smtt.TagFixture.{*, given}
import smtt.example.voucher.onchain.VoucherParams
import smtt.example.voucher.{VoucherClient, VoucherContract, VoucherTest}
import smtt.offchain.{AppAuth, SmttClient, SmttOffchain}
import smtt.onchain.Burn

class ReferenceScriptTest extends AnyFunSuite:
  import ReferenceScriptTest.*

  test("with the scripts in reference UTxOs, create, add, split and burn attach no script") {
    val provider = newProvider()
    val base = offchain(params(burn = Burn.Tombstone), costing)
    val v = contractOf(base).script
    val refs = deployed(provider, Seq(base.indexScript, base.minterScript, v))
    val o = base.copy(scriptRefs = refs)
    val create = o.create(utxosOf(provider, Alice), v, None, Alice.address, Alice.signer)
    submitOk(provider, create)
    val client = SmttClient(provider, o, v, Alice.address, Alice.signer, verified = true)
    (1 to 5).foreach { i =>
      val added = client.addRaw(address(i), ().toData, AppAuth(().toData)).await()
      assert(added.isRight, added)
    }
    val burned = client.burnRaw(address(1), AppAuth(().toData)).await()
    assert(burned.isRight, burned)
    val txs = create +: provider.appliedTxLog.map(_.tx).filter(_.body.value.mint.nonEmpty).drop(1)
    assert(txs.size == 8, "create, five adds, one split, one burn")
    txs.foreach { tx =>
      assert(tx.witnessSet.plutusV3Scripts.toMap.isEmpty, tx.id)
      assert(tx.body.value.referenceInputs.toSet.nonEmpty, tx.id)
    }
  }

  test(
    "an add that references its scripts is smaller by their bytes, less three reference inputs"
  ) {
    val provider = newProvider()
    val base = offchain(params(burn = Burn.Tombstone), costing)
    val v = contractOf(base).script
    val refs = deployed(provider, Seq(base.indexScript, base.minterScript, v))
    submitOk(provider, base.create(utxosOf(provider, Alice), v, None, Alice.address, Alice.signer))
    val interval =
      ok(
        SmttClient(provider, base, v, Alice.address, Alice.signer, verified = true)
          .intervalOf(address(1))
          .await()
      )
    def add(o: SmttOffchain) =
      o.add(
        utxosOf(provider, Alice),
        interval,
        address(1),
        v,
        ().toData,
        ().toData,
        Alice.address,
        Alice.signer
      )
    val attached = add(base)
    val referenced = add(base.copy(scriptRefs = refs))
    val scripts = base.indexScript.script.size + base.minterScript.script.size + v.script.size
    val saved = attached.toCbor.length - referenced.toCbor.length
    assert(saved > scripts - 3 * 40 && saved < scripts, s"$saved of $scripts")
    submitOk(provider, referenced)
  }

  test("a voucher redemption with the treasury in a reference UTxO attaches no script") {
    val provider = newProvider()
    val base = offchain(params(burn = Burn.Tombstone), costing)
    val treasury =
      VoucherContract
        .applied(VoucherParams(base.policyId, VoucherTest.authority))
        .withErrorTraces
        .script
    val refs = deployed(provider, Seq(base.indexScript, base.minterScript, treasury))
    val o = base.copy(scriptRefs = refs)
    submitOk(
      provider,
      o.create(utxosOf(provider, Alice), treasury, None, Alice.address, Alice.signer)
    )
    submitOk(
      provider,
      TxBuilder(env)
        .payTo(
          VoucherClient.treasuryAddress(env.network, treasury),
          Value.ada(100),
          VoucherClient.FundsDatum
        )
        .complete(utxosOf(provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction
    )
    val client = SmttClient(provider, o, treasury, Bob.address, Bob.signer, verified = true)
    val vouchers = VoucherClient(client)
    val v = VoucherTest.voucher.copy(beneficiary = PubKeyHash(Charles.addrKeyHash))
    val result =
      vouchers.redeem(v, VoucherClient.sign(o.policyId, v, VoucherTest.authorityKey)).await()
    assert(result.isRight, result)
    assert(provider.appliedTxLog.last.tx.witnessSet.plutusV3Scripts.toMap.isEmpty)
    assert(vouchers.reclaim(v).await().isRight)
    assert(provider.appliedTxLog.last.tx.witnessSet.plutusV3Scripts.toMap.isEmpty)
  }

  test("a reference UTxO with another script, or with none, never lets the transaction pass") {
    val provider = newProvider()
    val base = offchain(params(burn = Burn.Tombstone), costing)
    val v = contractOf(base).script
    val refs = deployed(provider, Seq(base.indexScript, base.minterScript, v))
    val plain = Utxo(utxosOf(provider, Bob).find((_, out) => out.scriptRef.isEmpty).get)
    def create(o: SmttOffchain) =
      o.create(utxosOf(provider, Alice), v, None, Alice.address, Alice.signer)
    def refused(o: SmttOffchain): Boolean =
      Try(create(o)).fold(_ => true, tx => provider.submit(tx).await().isLeft)
    val b = base.indexScript.scriptHash
    assert(refused(base.copy(scriptRefs = Map(b -> refs(v.scriptHash)))))
    assert(refused(base.copy(scriptRefs = Map(b -> refs(base.minterScript.scriptHash)))))
    assert(refused(base.copy(scriptRefs = Map(b -> plain))))
    assert(refused(base.copy(scriptRefs = Map(v.scriptHash -> refs(b)))))
    assert(refused(base.copy(scriptRefs = Map(v.scriptHash -> plain))))
    submitOk(provider, create(base.copy(scriptRefs = refs)))
  }

object ReferenceScriptTest:
  /** The 32 byte name number `i`, spread over the space. */
  def address(i: Int): ByteString = ByteString.fromArray(Array.fill(32)((i * 40).toByte))

  /** Alice's fourth genesis UTxO pays for the deployment, so the seed stays unspent. */
  private val deployInput = Input(genesisHash, 2)

  /** Deploys each of `scripts` to a reference UTxO at Bob's address, from Alice's
    * [[deployInput]], and returns them by script hash.
    */
  def deployed(provider: Emulator, scripts: Seq[Script.PlutusV3]): Map[ScriptHash, Utxo] =
    val outputs = scripts.map { s =>
      val bare = TransactionOutput(Bob.address, Value.lovelace(0), None, Some(ScriptRef(s)))
      TransactionOutput(Bob.address, Value(minAda(bare)), None, Some(ScriptRef(s)))
    }
    val tx = outputs
      .foldLeft(TxBuilder(env).spend(Utxo(deployInput, utxosOf(provider, Alice)(deployInput))))(
        _.output(_)
      )
      .complete(Map.empty, Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(provider, tx)
    scripts.map { s =>
      val index = tx.body.value.outputs.indexWhere(_.value.scriptRef.contains(ScriptRef(s)))
      s.scriptHash -> Utxo(TransactionInput(tx.id, index), outputs(scripts.indexOf(s)))
    }.toMap

  private def minAda(out: TransactionOutput): Coin =
    scalus.cardano.ledger.utils.MinCoinSizedTransactionOutput
      .computeMinAda(Sized(out), env.protocolParams)
