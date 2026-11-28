package smtt.bench

import scalus.cardano.address.{Address, ShelleyAddress, ShelleyDelegationPart, ShelleyPaymentPart}
import scalus.cardano.ledger.*
import scalus.cardano.onchain.plutus.prelude.Option as OnchainOption
import scalus.cardano.txbuilder.{TransactionSigner, TxBuilder}
import scalus.compiler.Options
import scalus.patterns.{Element, ElementData}
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.ByteString.given
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import smtt.offchain.ScriptSteps

/** The compiled baseline list. */
object LinkedListContract:
  private given Options = Options.release

  /** The baseline before its parameters: applied to the `ListParams` as `Data`. */
  lazy val compiled: PlutusV3[Data => Data => Unit] = PlutusV3.compile(LinkedListBaseline.validate)

/** The transactions of one baseline list, after the off-chain builder of the Scalus example.
  *
  * @param env
  *   the network and its protocol parameters
  * @param evaluator
  *   the script evaluator the builder costs the scripts with
  * @param params
  *   the parameters of the list, which fix its policy id
  * @param compiled
  *   the list script before its parameters; the tests pass one with error traces
  * @param scriptRef
  *   a UTxO that carries the list script as a reference script, which the transactions then read
  *   instead of carrying it
  */
case class LinkedListBuilder(
    env: CardanoInfo,
    evaluator: PlutusScriptEvaluator,
    params: ListParams,
    compiled: PlutusV3[Data => Data => Unit] = LinkedListContract.compiled,
    scriptRef: Option[Utxo] = None
):
  /** The list script: policy and element address at once. */
  val script: Script.PlutusV3 = compiled(params.toData).script

  private val steps = ScriptSteps(scriptRef.map(script.scriptHash -> _).toMap)

  /** A builder with the reference UTxO of the script, when there is one. */
  private def builder: TxBuilder = steps.referencing(TxBuilder(env, evaluator), script)

  /** The policy id of the list tokens. */
  val policyId: PolicyId = script.scriptHash

  /** The address of every element: the script, no staking part. */
  val address: Address =
    ShelleyAddress(env.network, ShelleyPaymentPart.Script(policyId), ShelleyDelegationPart.Null)

  /** The asset name of the node of `key`. */
  def nodeName(key: ByteString): AssetName = AssetName(params.prefix.concat(key))

  /** The asset name of the root. */
  val rootName: AssetName = AssetName(params.rootKey)

  /** The `Init` transaction: spends the nonce, mints the root token to an empty root.
    *
    * @param utxos
    *   the sponsor's UTxOs, the nonce among them
    */
  def init(utxos: Utxos, sponsor: Address, signer: TransactionSigner): Transaction =
    val nonce = TransactionInput(
      TransactionHash.fromByteString(params.nonce.id.hash),
      params.nonce.idx.toInt
    )
    val seed = utxos.getOrElse(nonce, throw IllegalArgumentException(s"init: $nonce not given"))
    def redeemer(tx: Transaction): Data = ListAction.Init(BigInt(holder(tx, rootName))).toData
    steps
      .mint(builder.spend(Utxo(nonce, seed)), script, Map(rootName -> 1L), redeemer)
      .payTo(
        address,
        Value.asset(policyId, rootName, 1L),
        Element(ElementData.Root(().toData), OnchainOption.None).toData
      )
      .complete(utxos, sponsor)
      .sign(signer)
      .transaction

  /** The `Insert` transaction of `key` after `anchor`: spends the anchor, writes it back pointing
    * to the new node (its lovelace topped up to the new min-ADA), and mints the node, which takes
    * the anchor's old link.
    *
    * @param utxos
    *   the sponsor's UTxOs, which pay the fee and the min-ADA
    * @param anchor
    *   the element just before `key`: see [[anchorFor]]
    */
  def insert(
      utxos: Utxos,
      anchor: Utxo,
      key: ByteString,
      data: Data,
      sponsor: Address,
      signer: TransactionSigner
  ): Transaction =
    val old = elementOf(anchor)
    val name = nodeName(key)
    val anchorName = listToken(anchor)
    def redeemer(tx: Transaction): Data =
      ListAction.Insert(key, BigInt(holder(tx, anchorName)), BigInt(holder(tx, name))).toData
    steps
      .mint(steps.spend(builder, anchor, redeemer, script), script, Map(name -> 1L), redeemer)
      .output(Chain.writtenBack(anchor, old.copy(link = OnchainOption.Some(key)).toData))
      .payTo(address, Value.asset(policyId, name, 1L), Element(ElementData.Node(data), old.link))
      .complete(utxos, sponsor)
      .sign(signer)
      .transaction

  /** The update transaction: spends the node `element` and writes it back with `data`, its token
    * and link unchanged.
    */
  def update(
      utxos: Utxos,
      element: Utxo,
      data: Data,
      sponsor: Address,
      signer: TransactionSigner
  ): Transaction =
    val old = elementOf(element)
    val name = listToken(element)
    def redeemer(tx: Transaction): Data =
      val in = tx.body.value.inputs.toSeq.indexOf(element.input)
      ListAction.Update(BigInt(in), BigInt(holder(tx, name))).toData
    steps
      .spend(builder, element, redeemer, script)
      .output(Chain.writtenBack(element, old.copy(data = ElementData.Node(data)).toData))
      .complete(utxos, sponsor)
      .sign(signer)
      .transaction

  /** The anchor of `key` among the `elements` of a valid list (the UTxOs at its address; those
    * without a list token are not elements): the node with the greatest key below `key`, or the
    * root when there is none.
    */
  def anchorFor(elements: Iterable[Utxo], key: ByteString): Utxo =
    val listed = elements.filter(_.output.value.assets.assets.contains(policyId))
    val (roots, nodes) = listed.partition(listToken(_) == rootName)
    val below = nodes.map(u => (keyOf(u), u)).filter((k, _) => Ordering[ByteString].lt(k, key))
    if below.isEmpty then roots.headOption.getOrElse(throw IllegalStateException("no root"))
    else below.maxBy(_._1)._2

  /** The key of the node `u`: its asset name without the prefix. */
  def keyOf(u: Utxo): ByteString =
    ByteString.fromArray(listToken(u).bytes.bytes.drop(params.prefix.size))

  /** The element datum of `u`. */
  def elementOf(u: Utxo): Element = u.output.inlineDatum
    .getOrElse(throw IllegalArgumentException(s"${u.input} has no inline datum"))
    .to[Element]

  /** The one list token `u` holds. */
  def listToken(u: Utxo): AssetName =
    u.output.value.assets.assets
      .get(policyId)
      .flatMap(_.keys.headOption)
      .getOrElse(
        throw IllegalArgumentException(s"${u.input} holds no list token")
      )

  /** The index of the output at [[address]] that holds the list token `name`. */
  private def holder(tx: Transaction, name: AssetName): Int =
    val index = tx.body.value.outputs.indexWhere { out =>
      out.value.address == address &&
      out.value.value.assets.assets.get(policyId).exists(_.contains(name))
    }
    require(index >= 0, s"no output holds $name")
    index
