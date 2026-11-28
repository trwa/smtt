package smtt.bench

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ExecutionContext, Future}

import scalus.cardano.ledger.*
import scalus.cardano.node.{Emulator, UtxoQuery, UtxoSource}
import scalus.cardano.onchain.plutus.v3.{PubKeyHash, TxId, TxOutRef}
import scalus.cardano.txbuilder.TxBuilder
import scalus.testing.kit.Party.Alice
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import scalus.utils.await
import smtt.bench.Chain.{*, given}
import smtt.example.RamContract
import smtt.example.onchain.RamParams
import smtt.offchain.{IntervalTree, ScriptSteps, SmttOffchain}
import smtt.onchain.{Burn, FamilyRules, IndexParams, IntervalDatum, Names}

/** A design under comparison. */
enum Design:
  /** SMTT with pools of at most `threshold` addresses. */
  case Smtt(threshold: Int)

  /** The linked list of `scalus.patterns`. */
  case LinkedList

  /** The title of the design in the tables. */
  def label: String = this match
    case Smtt(t)    => s"SMTT (threshold $t)"
    case LinkedList => "Linked list"

  /** The design in the CSV: no spaces. */
  def id: String = this match
    case Smtt(t)    => s"smtt-$t"
    case LinkedList => "list"

/** What a transaction of a workload does. */
enum Kind:
  /** Adds a key: an SMTT `Add` or a list `Insert`. */
  case Insert

  /** Splits a full SMTT interval, so the add that follows it fits. */
  case Split

  /** Rewrites the data of an existing key. */
  case Write

/** What it costs to find where a key goes.
  *
  * @param queries
  *   provider queries (one asset lookup, or one listing of an address)
  * @param requests
  *   the HTTP requests Blockfrost needs for them: two per asset lookup, and one per page of 100
  *   UTxOs for a listing (the last page is not full), as Scalus's `BlockfrostProvider` asks
  * @param utxosRead
  *   the UTxOs the answers hold
  */
case class Lookup(queries: Int, requests: Int, utxosRead: Int):
  /** Both costs together. */
  def +(other: Lookup): Lookup =
    Lookup(queries + other.queries, requests + other.requests, utxosRead + other.utxosRead)

/** See [[Lookup]]. */
object Lookup:
  /** No query. */
  val none: Lookup = Lookup(0, 0, 0)

/** The transaction an operation turned into.
  *
  * @param completes
  *   whether the operation is done once the transaction is accepted: a split is not, the add that
  *   follows it is
  * @param lookup
  *   the queries made to find where the key goes, for an insert
  */
case class Plan(tx: Transaction, kind: Kind, completes: Boolean, lookup: Lookup)

/** The lovelace a structure holds: the shared part (the intervals, or the list root) and the part
  * of each key (the chunks, or the nodes).
  */
case class Locked(shared: Long, sharedUtxos: Int, entries: Long, entryUtxos: Int)

/** One structure on its own emulator: Alice creates it and pays every transaction, each from the
  * one UTxO it is given, so the transactions of a batch never share a fee input.
  */
trait Structure:
  /** The chain of the structure. */
  val provider: Emulator

  /** The transaction that adds `k`, built from the chain now and paid from `fee`. */
  def insert(k: ByteString, fee: Utxos): Plan

  /** The transaction that writes `value` as the data of the existing key `k`. */
  def write(k: ByteString, value: BigInt, fee: Utxos): Plan

  /** The lovelace the structure holds now. */
  def locked: Locked

  /** Alice's UTxOs now, in a fixed order: the fee inputs of a batch. */
  def feeInputs: Seq[Utxo] = utxosAt(provider, Alice.address).map(Utxo(_)).toSeq.sortBy(_.input)

  /** The one UTxO that holds `name` of `policy` now, counting the query in `lookup` when given. */
  protected def holder(policy: PolicyId, name: AssetName, lookup: Option[Counter] = None): Utxo =
    val found = provider.findUtxos(UtxoQuery(UtxoSource.FromAsset(policy, name))).await()
    val utxos = found.fold(e => throw IllegalStateException(e.toString), identity)
    lookup.foreach(_.record(Lookup(1, 2, utxos.size)))
    utxos.map(Utxo(_)).toSeq match
      case Seq(u) => u
      case other  => throw IllegalStateException(s"${other.size} UTxOs hold $name")

/** Builds the structure of a design on a fresh emulator. */
object Structure:
  /** Alice's funds: the nonce and the fee inputs of a batch, with room to spare. */
  val Funds: Utxos = funds(Alice, 0, Workloads.Batch + 6, 100_000)

  /** The one-shot UTxO both designs spend to create their structure. */
  val Nonce: TxOutRef = TxOutRef(TxId(genesisHash), BigInt(0))

  /** A fresh structure of `design`, its transactions carrying their scripts as `scripts` says. */
  def apply(design: Design, scripts: Scripts): Structure = design match
    case Design.Smtt(t)    => SmttStructure(t, scripts)
    case Design.LinkedList => ListStructure(scripts)

  /** Alice's genesis UTxO that pays for the deployment of the reference scripts: the last one, so
    * the nonce stays unspent.
    */
  val DeployInput: TransactionInput = genesis(Funds.size - 1)

  /** The reference UTxOs of `scripts` on `provider` when they are [[Scripts.Referenced]]. */
  def deployed(
      provider: Emulator,
      mode: Scripts,
      scripts: Script.PlutusV3*
  ): Map[ScriptHash, Utxo] =
    if mode == Scripts.Referenced then deploy(provider, scripts, DeployInput)._2 else Map.empty

/** A running sum of the lookups of one plan. */
final class Counter:
  private val queries = AtomicInteger(0)
  private val requests = AtomicInteger(0)
  private val utxos = AtomicInteger(0)

  /** Adds `l`. */
  def record(l: Lookup): Unit =
    val _ =
      (queries.addAndGet(l.queries), requests.addAndGet(l.requests), utxos.addAndGet(l.utxosRead))

  /** The sum so far. */
  def total: Lookup = Lookup(queries.get, requests.get, utxos.get)

/** An SMTT family whose App is the example app with Alice as admin. Burnable, so the cost of a
  * burn can be read on the same family.
  */
final class SmttStructure(threshold: Int, scripts: Scripts) extends Structure:
  override val provider: Emulator = emulator(Structure.Funds)

  private val bare =
    SmttOffchain(
      env,
      costing,
      IndexParams(Structure.Nonce, FamilyRules(threshold, Burn.Tombstone))
    )

  /** App, the example contract. */
  val app: Script.PlutusV3 =
    RamContract.applied(RamParams(bare.policyId, PubKeyHash(Alice.addrKeyHash))).script

  /** The reference UTxOs of Index, Minter and App, when the scripts are referenced. */
  val refs: Map[ScriptHash, Utxo] =
    Structure.deployed(provider, scripts, bare.indexScript, bare.minterScript, app)

  private val steps = ScriptSteps(refs)

  /** The transactions of the family, with the release scripts. */
  val offchain: SmttOffchain = bare.copy(scriptRefs = refs)

  /** The `Init` transaction of the family. */
  val created: Transaction =
    offchain.create(utxosAt(provider, Alice.address), app, None, Alice.address, Alice.signer)
  submitOk(provider, created)

  private given ExecutionContext = provider.executionContext

  override def insert(k: ByteString, fee: Utxos): Plan =
    val counter = Counter()
    def byLower(lo: BigInt): Future[Option[Utxo]] =
      Future.successful(
        Some(holder(offchain.indexId, AssetName(Names.boundaryName(lo)), Some(counter)))
      )
    val interval =
      IntervalTree.findInterval(offchain.indexId, IntervalTree.numberOf(k), byLower).await()
    val pool = interval.output.inlineDatum.get.to[IntervalDatum].names
    if pool.length >= BigInt(threshold) then
      Plan(
        offchain.split(fee, interval, Alice.address, Alice.signer),
        Kind.Split,
        false,
        counter.total
      )
    else
      val tx =
        offchain.add(fee, interval, k, app, Data.I(0), ().toData, Alice.address, Alice.signer)
      Plan(tx, Kind.Insert, true, counter.total)

  override def write(k: ByteString, value: BigInt, fee: Utxos): Plan =
    val chunk = holder(offchain.policyId, AssetName(Names.chunkName(k)))
    val tx = steps
      .spend(steps.referencing(TxBuilder(env, costing), app), chunk, _ => ().toData, app)
      .output(writtenBack(chunk, Data.I(value)))
      .requireSignatures(Set(Alice.addrKeyHash))
      .complete(fee, Alice.address)
      .sign(Alice.signer)
      .transaction
    Plan(tx, Kind.Write, true, Lookup.none)

  override def locked: Locked =
    val family = Set(offchain.indexId, offchain.policyId)
    val held = provider.utxos.values.filter(out => family.exists(out.value.assets.assets.contains))
    val (intervals, chunks) = held.partition(_.address == offchain.intervalAddress(None))
    Locked(
      intervals.map(_.value.coin.value).sum,
      intervals.size,
      chunks.map(_.value.coin.value).sum,
      chunks.size
    )

/** A linked list, created by Alice from the nonce. */
final class ListStructure(scripts: Scripts) extends Structure:
  override val provider: Emulator = emulator(Structure.Funds)

  private val bare = LinkedListBuilder(
    env,
    costing,
    ListParams(Structure.Nonce, ByteString.fromHex("00"), ByteString.fromHex("01"), BigInt(1))
  )

  /** The transactions of the list, with the release script, referenced when `scripts` says so. */
  val list: LinkedListBuilder =
    bare.copy(scriptRef = Structure.deployed(provider, scripts, bare.script).get(bare.policyId))

  /** The `Init` transaction of the list. */
  val created: Transaction =
    list.init(utxosAt(provider, Alice.address), Alice.address, Alice.signer)
  submitOk(provider, created)

  /** The key of the list node of the workload key `k`: its first 31 bytes. A node's asset name is
    * the one byte prefix and the key, and the ledger caps an asset name at 32 bytes.
    */
  private def keyOf(k: ByteString): ByteString = ByteString.fromArray(k.bytes.take(31))

  override def insert(key: ByteString, fee: Utxos): Plan =
    val k = keyOf(key)
    val listing = utxosAt(provider, list.address).map(Utxo(_))
    val lookup = Lookup(1, Lookups.pages(listing.size), listing.size)
    val anchor = list.anchorFor(listing, k)
    Plan(
      list.insert(fee, anchor, k, Data.I(0), Alice.address, Alice.signer),
      Kind.Insert,
      true,
      lookup
    )

  override def write(key: ByteString, value: BigInt, fee: Utxos): Plan =
    val node = holder(list.policyId, list.nodeName(keyOf(key)))
    Plan(
      list.update(fee, node, Data.I(value), Alice.address, Alice.signer),
      Kind.Write,
      true,
      Lookup.none
    )

  override def locked: Locked =
    val held = provider.utxos.values.filter(_.value.assets.assets.contains(list.policyId)).toSeq
    val (roots, nodes) =
      held.partition(_.value.assets.assets(list.policyId).contains(list.rootName))
    Locked(
      roots.map(_.value.coin.value).sum,
      roots.size,
      nodes.map(_.value.coin.value).sum,
      nodes.size
    )
