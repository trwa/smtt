package smtt.bench

import org.scalatest.Assertions.fail
import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.cardano.onchain.plutus.prelude.Option as OnchainOption
import scalus.cardano.onchain.plutus.v3.{TxId, TxOutRef}
import scalus.cardano.txbuilder.TxBuilder
import scalus.patterns.{Element, ElementData}
import scalus.testing.kit.Party.{Alice, Mallory}
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import smtt.bench.Chain.{*, given}

/** The checks of the linked list the comparison measures, each with a valid transaction and a
  * transaction that changes one thing and fails with the check's message: a nonce spent once by
  * the Init, an exact mint, and one list element spent per insert.
  */
class LinkedListBaselineTest extends AnyFunSuite:
  import LinkedListBaselineTest.*

  test("Init, insert and update pass") {
    val list = Baseline()
    list.submitOk(
      list.costed.insert(list.sponsor, list.root, key("b"), node, Alice.address, Alice.signer)
    )
    val b = list.holder(key("b"))
    list.submitOk(list.costed.update(list.sponsor, b, Data.I(7), Alice.address, Alice.signer))
    assert(list.costed.elementOf(list.holder(key("b"))).data == ElementData.Node(Data.I(7)))
  }

  test("a second Init fails: the nonce is spent") {
    val list = Baseline()
    val second = TxBuilder(env, uncosted)
      .mint(list.costed.script, Map(list.costed.rootName -> 1L), list.initRedeemer)
      .payTo(
        list.costed.address,
        Value.asset(list.costed.policyId, list.costed.rootName, 1L),
        rootDatum
      )
      .complete(list.mallory, Mallory.address)
      .sign(Mallory.signer)
      .transaction
    list.submitFails(second, "List: nonce not spent")
  }

  test("an insert that mints a second token fails") {
    val list = Baseline()
    val evil = list.costed.nodeName(key("evil"))
    list.submitFails(
      list.attack(list.root, key("a"), Map(evil -> 1L))(
        _.payTo(Mallory.address, Value.asset(list.costed.policyId, evil, 1L))
      ),
      "List: wrong tokens minted"
    )
    list.submitOk(list.attack(list.root, key("a"))())
  }

  test("an insert that spends a second list element fails") {
    val list = Baseline()
    list.submitOk(
      list.costed.insert(list.sponsor, list.root, key("c"), node, Alice.address, Alice.signer)
    )
    list.submitOk(
      list.costed.insert(list.sponsor, list.root, key("a"), node, Alice.address, Alice.signer)
    )
    val c = list.holder(key("c"))
    list.submitFails(
      list.attack(list.holder(key("a")), key("b"))(
        _.spend(c, ListAction.Structural.toData, list.uncostedBuilder.script)
          .payTo(Mallory.address, c.output.value)
      ),
      "List: not exactly one list element spent"
    )
    list.submitOk(list.attack(list.holder(key("a")), key("b"))())
  }

object LinkedListBaselineTest:
  /** The root key and the node prefix of the list, as in the comparison. */
  val rootKey: ByteString = ByteString.fromHex("00")

  /** See [[rootKey]]. */
  val prefix: ByteString = ByteString.fromHex("01")

  /** The node key of `label`. */
  def key(label: String): ByteString = ByteString.fromString(label)

  /** The data of every new node. */
  val node: Data = Data.I(0)

  /** The datum of an empty root. */
  val rootDatum: Data = Element(ElementData.Root(().toData), OnchainOption.None).toData

  /** Alice holds the nonce and the funds of the list, Mallory the attacker's funds. */
  def genesisUtxos: Utxos = funds(Alice, 0, 4, 10_000) ++ funds(Mallory, 4, 2, 10_000)

  /** The list with error traces, created by Alice from the nonce. */
  class Baseline:
    /** The chain of the test. */
    val provider: Emulator = emulator(genesisUtxos)

    private val params =
      ListParams(TxOutRef(TxId(genesisHash), BigInt(0)), rootKey, prefix, BigInt(1))

    private val traced = LinkedListContract.compiled.withErrorTraces

    /** The builder that costs the scripts. */
    val costed: LinkedListBuilder = LinkedListBuilder(env, costing, params, traced)

    /** The builder that skips them, so a refused transaction is built. */
    val uncostedBuilder: LinkedListBuilder = LinkedListBuilder(env, uncosted, params, traced)

    /** The policy of the list. */
    val policyId: PolicyId = costed.policyId

    submitOk(costed.init(sponsor, Alice.address, Alice.signer))

    /** The UTxOs that hold the token `name` of the list. */
    def holders(name: AssetName): Seq[Utxo] = provider.utxos.toSeq
      .filter((_, out) => out.value.assets.assets.get(policyId).exists(_.contains(name)))
      .map(Utxo(_))

    /** The root now. */
    def root: Utxo = holders(costed.rootName).head

    /** The node of `k` now. */
    def holder(k: ByteString): Utxo = holders(costed.nodeName(k)).head

    /** Alice's UTxOs now. */
    def sponsor: Utxos = utxosAt(provider, Alice.address)

    /** Mallory's UTxOs now. */
    def mallory: Utxos = utxosAt(provider, Mallory.address)

    /** The transaction is accepted. */
    def submitOk(tx: Transaction): Unit =
      submit(provider, tx).left.foreach(e => fail(s"submit failed: $e"))

    /** The transaction is refused and the refusal holds `message`. */
    def submitFails(tx: Transaction, message: String): Unit = submit(provider, tx) match
      case Left(e)  => if !e.toString.contains(message) then fail(s"expected '$message' in: $e")
      case Right(_) => fail(s"expected a refusal with '$message', but the transaction passed")

    /** The redeemer of an `Init` whose root is the first output at the list address. */
    def initRedeemer(tx: Transaction): Data =
      ListAction
        .Init(BigInt(tx.body.value.outputs.indexWhere(_.value.address == costed.address)))
        .toData

    /** Mallory's insert of `k` after `anchor`, built without running the scripts, with
      * `extraMint` and the steps `more` besides: the honest insert when both are empty.
      */
    def attack(anchor: Utxo, k: ByteString, extraMint: Map[AssetName, Long] = Map.empty)(
        more: TxBuilder => TxBuilder = identity
    ): Transaction =
      val old = costed.elementOf(anchor)
      val name = costed.nodeName(k)
      val anchorName = costed.listToken(anchor)
      def at(tx: Transaction, n: AssetName): BigInt = BigInt(
        tx.body.value.outputs.indexWhere { out =>
          out.value.value.assets.assets.get(policyId).exists(_.contains(n)) &&
          out.value.address == costed.address
        }
      )
      def redeemer(tx: Transaction): Data =
        ListAction.Insert(k, at(tx, anchorName), at(tx, name)).toData
      val steps = TxBuilder(env, uncosted)
        .spend(anchor, redeemer, costed.script)
        .mint(costed.script, Map(name -> 1L) ++ extraMint, redeemer)
        .payTo(
          costed.address,
          anchor.output.value + Value.ada(1),
          old.copy(link = OnchainOption.Some(k))
        )
        .payTo(
          costed.address,
          Value.asset(policyId, name, 1L),
          Element(ElementData.Node(node), old.link)
        )
      more(steps).complete(mallory, Mallory.address).sign(Mallory.signer).transaction
