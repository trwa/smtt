package smtt

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.StakePayload
import scalus.cardano.ledger.*
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.cardano.txbuilder.TxBuilder
import scalus.testing.kit.Party.Alice
import scalus.uplc.builtin.Data
import scalus.uplc.builtin.Data.toData
import smtt.AddTest.{bobContract, foreignMint, junk, pipe, pool}
import smtt.TagFixture.{*, given}
import smtt.onchain.{Burn, IntervalDatum, Names}

/** Index's spend outside a mint under Index: the one interval of the transaction is written back
  * with only its pool changed. Every test runs on a family whose Init named the foreign policy as
  * its tag policy, the one policy beside which Index lets an interval go without running Minter.
  */
class IntervalIdentityTest extends AnyFunSuite:
  import IntervalIdentityTest.*

  test("the foreign policy may change the pool alone: the one-change baseline passes") {
    val f = Foreign()
    submitOk(f.provider, f.rewrite(Seq(f.root), Seq(f.same(f.root, pool(1, 2)))))
  }

  test("an interval written back naming another tag policy fails") {
    val f = Foreign()
    val renamed = f.datum.copy(minter = f.o.policyId).toData
    submitFails(f.provider, f.rewrite(Seq(f.root), Seq(f.withDatum(f.root, renamed))), Changed)
  }

  test("an interval written back naming another contract fails") {
    val f = Foreign()
    val renamed = f.datum.copy(app = bobContract(f.o).scriptHash).toData
    submitFails(f.provider, f.rewrite(Seq(f.root), Seq(f.withDatum(f.root, renamed))), Changed)
  }

  test("an interval written back with a field appended to its datum fails") {
    val f = Foreign()
    val appended = f.datum.toData match
      case Data.Constr(tag, fields) => Data.Constr(tag, fields :+ Data.I(7))
      case other                    => other
    submitFails(f.provider, f.rewrite(Seq(f.root), Seq(f.withDatum(f.root, appended))), Changed)
  }

  test("an interval written back at another staking part fails") {
    val f = Foreign()
    val moved = f.o.intervalAddress(Some(StakePayload.Script(InitTest.foreignPolicy)))
    val out = Output(moved, f.root.output.value, f.datum.toData)
    submitFails(f.provider, f.rewrite(Seq(f.root), Seq(out)), Changed)
  }

  test("an interval written back to another payment address fails") {
    val f = Foreign()
    val out = Output(Alice.address, f.root.output.value, f.datum.toData)
    submitFails(f.provider, f.rewrite(Seq(f.root), Seq(out)), Changed)
  }

  test("an interval written back as two UTxOs, one boundary each, fails") {
    val f = Foreign()
    val coin = f.root.output.value.coin.value / 2
    val outs = Seq(BigInt(0), Names.MaxAddress).map { n =>
      Output(f.root.output.address, Value.lovelace(coin) + f.boundary(n), f.datum.toData)
    }
    submitFails(f.provider, f.rewrite(Seq(f.root), outs), Changed)
  }

  test("two intervals spent beside the foreign policy fail, though each comes back the same") {
    val f = Foreign()
    val (left, right) = f.split()
    val outs = Seq(left, right).map(u => f.same(u, AddTest.datumOf(u).names))
    submitFails(f.provider, f.rewrite(Seq(left, right), outs), Changed)
  }

object IntervalIdentityTest:
  /** The message of Index's rule. */
  val Changed: String = "Index: interval changed beyond its pool"

  /** A created family of mode `Tombstone` whose Init named the foreign policy as its tag policy
    * and the example App as its contract.
    */
  final class Foreign:
    val provider: scalus.cardano.node.Emulator = newProvider()
    private val p = params(Burn.Tombstone)
    val o: smtt.offchain.SmttOffchain = offchain(p, costing)
    private val uncosted = offchain(p, noEval)

    /** The datum the Init wrote. */
    val datum: IntervalDatum =
      IntervalDatum(OnchainList.Nil, contractOf(o).script.scriptHash, InitTest.foreignPolicy)

    submitOk(
      provider,
      InitTest.initTx(
        provider,
        uncosted,
        InitTest.honest(uncosted).copy(datum = Some(datum.toData))
      )
    )

    /** The interval whose lower boundary is `n`. */
    def holder(n: BigInt): Utxo = AddTest.intervalWithLower(provider, o, n)

    /** The root interval. */
    def root: Utxo = holder(BigInt(0))

    /** One boundary token of Index. */
    def boundary(n: BigInt): Value = Value.asset(o.indexId, InitTest.boundary(n), 1L)

    /** `interval` written back with `d` as its datum, the rest unchanged. */
    def withDatum(interval: Utxo, d: Data): TransactionOutput =
      Output(interval.output.address, interval.output.value, d)

    /** `interval` written back with the pool `names`, the rest unchanged. */
    def same(
        interval: Utxo,
        names: OnchainList[scalus.uplc.builtin.ByteString]
    ): TransactionOutput =
      withDatum(interval, AddTest.datumOf(interval).copy(names = names).toData)

    /** A transaction that spends `ins` under Index, writes `outs`, and mints only a junk token of
      * the foreign policy, which Alice's signature authorizes.
      */
    def rewrite(ins: Seq[Utxo], outs: Seq[TransactionOutput]): Transaction =
      val spent = ins.foldLeft(TxBuilder(env, quarterEval))((b, u) =>
        b.spend(u, (_: Transaction) => ().toData, o.indexScript)
      )
      outs
        .foldLeft(spent)(_.output(_))
        .pipe(foreignMint)
        .payTo(Alice.address, Value.asset(InitTest.foreignPolicy, junk, 1L))
        .complete(utxosOf(provider, Alice), Alice.address)
        .sign(Alice.signer)
        .transaction

    /** Fills the root's pool through the foreign policy and splits it under Index: the two halves.
      */
    def split(): (Utxo, Utxo) =
      submitOk(provider, rewrite(Seq(root), Seq(same(root, pool(1, 2, 3, 4)))))
      submitOk(provider, o.split(utxosOf(provider, Alice), root, Alice.address, Alice.signer))
      (root, holder(Names.MaxAddress / 2 + 1))
