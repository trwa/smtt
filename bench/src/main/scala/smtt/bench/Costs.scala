package smtt.bench

import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Random

import scalus.cardano.address.StakeAddress
import scalus.cardano.ledger.*
import scalus.cardano.node.{
  BlockchainProvider,
  Emulator,
  SubmitError,
  TransactionStatus,
  UtxoQuery,
  UtxoQueryError
}
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.crypto.ed25519.{JvmEd25519Signer, SigningKey}
import scalus.testing.kit.Party.{Alice, Bob, Charles}
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{Builtins, ByteString, Data}
import scalus.utils.await
import smtt.bench.Chain.{*, given}
import smtt.example.RamContract
import smtt.example.onchain.RamParams
import smtt.example.voucher.onchain.{Voucher, VoucherParams}
import smtt.example.voucher.{VoucherClient, VoucherContract}
import smtt.offchain.emulator.EmulatorAccounts
import smtt.offchain.{SmttClient, SmttError, SmttOffchain, StakeAccounts}
import smtt.onchain.{Burn, FamilyRules, IndexParams}

/** The measured cost of one SMTT operation.
  *
  * @param locked
  *   the lovelace the operation locks in the family's UTxOs (intervals, chunks, receipts) and in
  *   deposits, or releases when negative: the min-ADA of the outputs it creates less that of the
  *   inputs it spends
  */
case class OpCost(name: String, stats: TxStats, locked: Long)

/** What a used name costs for good, from the measured constants.
  *
  * @param intervalBase
  *   the lovelace of an interval with an empty pool
  * @param perPoolEntry
  *   the lovelace an address adds to its interval's min-ADA
  * @param chunk
  *   the lovelace of a chunk of the example contract
  * @param node
  *   the mean lovelace of a node of the linked list
  * @param fill
  *   the mean addresses per interval of a large tree, by threshold
  */
case class NameCost(
    intervalBase: Long,
    perPoolEntry: Long,
    chunk: Long,
    node: Long,
    fill: Map[Int, Double]
):
  /** A used name in SMTT with the tombstone: its pool entry and its share of the interval. */
  def tombstone(threshold: Int): Double = perPoolEntry + intervalBase / fill(threshold)

  /** A used name in SMTT whose chunk is never burned: the tombstone and the chunk. */
  def withoutTombstone(threshold: Int): Double = tombstone(threshold) + chunk

/** The operations measured, and the constants of [[NameCost]] they give.
  *
  * @param intervalBase
  *   the lovelace of the root interval right after `Init`, its pool empty
  * @param perPoolEntry
  *   the lovelace one address adds to an interval, over a pool of [[Costs.Max]]
  * @param chunk
  *   the lovelace of a chunk of the example contract
  */
case class Measured(ops: Seq[OpCost], intervalBase: Long, perPoolEntry: Long, chunk: Long)

/** Measures every SMTT operation once, on fresh emulators, with the release scripts. */
object Costs:
  /** The threshold of the family most operations are measured on:
    * [[smtt.offchain.SmttOffchain.maxThreshold]].
    */
  val Max: Int = SmttOffchain.maxThreshold.toInt

  /** A random 32 byte workload key, a name as SMTT takes it. */
  private[bench] def keyFrom(rnd: Random): ByteString =
    ByteString.fromArray(Array.fill[Byte](32)(rnd.nextInt().toByte))

  /** The cost of `Init`, `Add` (empty pool, and the add that fills a pool of [[Max]]), `Split` at
    * [[Max]] and at 4, `Burn`, a voucher redemption and a reclaim, and the constants of
    * [[NameCost]] but the node and the fill.
    */
  def measure(scripts: Scripts): Measured =
    val rnd = Random(11)
    def key(): ByteString = keyFrom(rnd)
    val big = SmttStructure(Max, scripts)
    val base = intervalLovelace(big)
    val init = OpCost(
      "Init, with the registration of App",
      TxStats.of(big.created),
      base + env.protocolParams.stakeAddressDeposit
    )
    val first = applied(big, big.insert(key(), _), "Add, empty pool")
    (2 until Max).foreach(_ => applied(big, big.insert(key(), _), "fill"))
    val filling = applied(big, big.insert(key(), _), s"Add, the one that fills a pool of $Max")
    val perEntry = (intervalLovelace(big) - base) / Max
    val splitMax = applied(big, big.insert(key(), _), s"Split, full pool of $Max")
    val chunk = big.provider.utxos.toSeq.map(Utxo(_)).find(holdsChunk(big, _)).get
    val burn = applied(
      big,
      fee =>
        Plan(
          big.offchain.burn(fee, chunk, big.app, ().toData, Alice.address, Alice.signer),
          Kind.Write,
          true,
          Lookup.none
        ),
      "Burn (the tombstone)"
    )
    val small = SmttStructure(4, scripts)
    (1 to 4).foreach(_ => applied(small, small.insert(key(), _), "fill"))
    val split4 = applied(small, small.insert(key(), _), "Split, full pool of 4")
    val (redeem, reclaim) = vouchers(scripts)
    Measured(
      Seq(init, first, filling, splitMax, split4, burn, redeem, reclaim),
      base,
      perEntry,
      chunk.output.value.coin.value
    )

  /** Each script of the measurements in a reference UTxO: its size in bytes and the lovelace its
    * UTxO locks; and the fee of the transaction that deploys Index, Minter and App together.
    */
  def deployments(): (Seq[(String, Int, Long)], Long) =
    val tag =
      SmttOffchain(env, costing, IndexParams(Structure.Nonce, FamilyRules(Max, Burn.Tombstone)))
    val v = RamContract.applied(RamParams(tag.policyId, PubKeyHash(Alice.addrKeyHash))).script
    val treasury = VoucherContract.applied(VoucherParams(tag.policyId, authority)).script
    val list = ListStructure(Scripts.Attached).list.script
    val sizes = Seq(
      "Index" -> tag.indexScript,
      "Minter" -> tag.minterScript,
      "App, the example contract" -> v,
      "The voucher treasury" -> treasury,
      "The linked list" -> list
    ).map { (name, s) =>
      val out = TransactionOutput(Bob.address, Value.lovelace(0), None, Some(ScriptRef(s)))
      (name, s.script.size, minAdaOf(out).value)
    }
    val (tx, _) = deploy(
      emulator(Structure.Funds),
      Seq(tag.indexScript, tag.minterScript, v),
      Structure.DeployInput
    )
    (sizes, tx.body.value.fee.value)

  /** The lovelace of the intervals of `s` now. */
  private def intervalLovelace(s: SmttStructure): Long = s.locked.shared

  private def holdsChunk(s: SmttStructure, u: Utxo): Boolean =
    u.output.value.assets.assets.get(s.offchain.policyId).exists(_.nonEmpty)

  /** Builds the plan of `build` over one of Alice's UTxOs, submits it and measures it. */
  private def applied(s: SmttStructure, build: Utxos => Plan, name: String): OpCost =
    val before = s.provider.utxos
    val fee = s.feeInputs.head
    val tx = build(Map(fee.input -> fee.output)).tx
    submitOk(s.provider, tx)
    OpCost(name, TxStats.of(tx), lockedBy(tx, before, familyOf(s.offchain)))

  /** The two policies of the family of `o`, Index and Minter. */
  def familyOf(o: SmttOffchain): Set[PolicyId] = Set(o.indexId, o.policyId)

  /** The lovelace of the outputs of `tx` that hold a token of one of `policies`, less that of its
    * inputs that do, resolved in `before`.
    */
  def lockedBy(tx: Transaction, before: Utxos, policies: Set[PolicyId]): Long =
    def holds(out: TransactionOutput) = policies.exists(out.value.assets.assets.contains)
    val created = tx.body.value.outputs.map(_.value).filter(holds).map(_.value.coin.value).sum
    val spent =
      tx.body.value.inputs.toSeq.flatMap(before.get).filter(holds).map(_.value.coin.value).sum
    created - spent

  /** A redemption and the reclaim of its receipt, on a treasury family of [[Max]] that Bob
    * sponsors: the transactions the voucher client submits.
    */
  private def vouchers(scripts: Scripts): (OpCost, OpCost) =
    val provider = emulator(Structure.Funds ++ funds(Bob, Structure.Funds.size, 4, 100_000))
    val bare =
      SmttOffchain(env, costing, IndexParams(Structure.Nonce, FamilyRules(Max, Burn.Tombstone)))
    val treasury = VoucherContract.applied(VoucherParams(bare.policyId, authority)).script
    val refs = Structure.deployed(provider, scripts, bare.indexScript, bare.minterScript, treasury)
    val o = bare.copy(scriptRefs = refs)
    submitOk(
      provider,
      o.create(utxosAt(provider, Alice.address), treasury, None, Alice.address, Alice.signer)
    )
    val fund = scalus.cardano.txbuilder
      .TxBuilder(env)
      .payTo(
        VoucherClient.treasuryAddress(env.network, treasury),
        Value.ada(1_000),
        VoucherClient.FundsDatum
      )
      .complete(utxosAt(provider, Alice.address), Alice.address)
      .sign(Alice.signer)
      .transaction
    submitOk(provider, fund)
    val recording = Recording(provider)
    val client = SmttClient(recording, o, treasury, Bob.address, Bob.signer, verified = true)
    val vouchers = VoucherClient(client)
    val v = Voucher(
      ByteString.fromString("v-1"),
      PubKeyHash(Charles.addrKeyHash),
      BigInt(30_000_000),
      BigInt(env.slotConfig.slotToTime(1000))
    )
    def last(name: String, before: Utxos)(result: Either[?, ?]): OpCost =
      if result.isLeft then throw IllegalStateException(s"$name: $result")
      val tx = recording.submitted.last
      OpCost(name, TxStats.of(tx), lockedBy(tx, before, familyOf(o)))
    val beforeRedeem = provider.utxos
    val redeem = last("Voucher redemption", beforeRedeem)(
      vouchers.redeem(v, VoucherClient.sign(o.policyId, v, authorityKey)).await()
    )
    val beforeReclaim = provider.utxos
    val reclaim = last("Voucher reclaim", beforeReclaim)(vouchers.reclaim(v).await())
    (redeem, reclaim)

/** The key that signs the vouchers of the measurements. */
private val authorityKey: SigningKey =
  SigningKey.unsafeFromByteString(Builtins.blake2b_256(ByteString.fromString("authority")))

/** The authority's verification key, a parameter of the treasury. */
private val authority = JvmEd25519Signer.derivePublicKey(authorityKey)

/** The emulator behind a provider that keeps every transaction submitted to it. */
final class Recording(inner: Emulator) extends BlockchainProvider, StakeAccounts:
  private val log = ConcurrentLinkedQueue[Transaction]()

  /** The transactions submitted so far, in order. */
  def submitted: Seq[Transaction] = log.asScala.toSeq

  override def executionContext: ExecutionContext = inner.executionContext
  override def cardanoInfo: CardanoInfo = inner.cardanoInfo
  override def fetchLatestParams: Future[ProtocolParams] = inner.fetchLatestParams
  override def findUtxos(q: UtxoQuery): Future[Either[UtxoQueryError, Utxos]] = inner.findUtxos(q)
  override def currentSlot: Future[SlotNo] = inner.currentSlot
  override def getDatum(datumHash: DataHash): Future[Option[Data]] = inner.getDatum(datumHash)

  /** The status of `txHash` on the inner provider. */
  override def checkTransaction(txHash: TransactionHash): Future[TransactionStatus] =
    inner.checkTransaction(txHash)
  override def pollForConfirmation(
      txHash: TransactionHash,
      maxAttempts: Int,
      delayMs: Long
  ): Future[TransactionStatus] = inner.pollForConfirmation(txHash, maxAttempts, delayMs)
  override def rewardsOf(account: StakeAddress): Future[Either[SmttError, Option[Coin]]] =
    EmulatorAccounts(inner).rewardsOf(account)
  override def submit(transaction: Transaction): Future[Either[SubmitError, TransactionHash]] =
    val _ = log.add(transaction)
    inner.submit(transaction)
