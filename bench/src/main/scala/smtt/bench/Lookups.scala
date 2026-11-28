package smtt.bench

import java.util.concurrent.atomic.AtomicInteger

import scala.collection.immutable.TreeMap
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Random

import scalus.cardano.ledger.*
import scalus.testing.kit.Party.Alice
import scalus.utils.await
import smtt.bench.Chain.given
import smtt.offchain.IntervalTree
import smtt.onchain.Names

/** The cost of finding where a key goes, as the number of keys grows, on a model of the chain.
  *
  * SMTT: a tree of intervals built in memory from random keys, split at the midpoint when a pool is
  * full exactly as the client does, then searched by the client's own `IntervalTree.findInterval`.
  * The list: one listing of its address, paged by 100 UTxOs as Blockfrost serves it.
  */
object Lookups:
  /** The mean search for a new key in an SMTT tree of `keys` random keys.
    *
    * @param fetches
    *   the mean UTxOs fetched by asset (each two Blockfrost requests)
    * @param maxDepth
    *   the depth of the deepest interval, the root interval at 0
    * @param intervals
    *   the intervals of the tree
    */
  case class SmttSearch(fetches: Double, maxDepth: Int, intervals: Int)

  /** The pages of a listing of `utxos` UTxOs: Blockfrost serves 100 per page, and Scalus asks for
    * pages until one is not full.
    */
  def pages(utxos: Int): Int = utxos / 100 + 1

  /** The Blockfrost requests of one listing of a list of `keys` nodes and its root. */
  def listRequests(keys: Int): Int = pages(keys + 1)

  /** The search of `probes` random keys in a tree of `keys` random keys at `threshold`. */
  def smtt(keys: Int, threshold: Int, probes: Int, seed: Long): SmttSearch =
    val rnd = Random(seed)
    def address(): BigInt = BigInt(248, rnd)
    val tree = (1 to keys).foldLeft(root)((t, _) => added(t, address(), threshold))
    val fetched = AtomicInteger(0)
    given ExecutionContext = ExecutionContext.parasitic
    def byLower(lo: BigInt): Future[Option[Utxo]] =
      val _ = fetched.incrementAndGet()
      Future.successful(tree.get(lo).map(n => utxoOf(lo, n.hi)))
    (1 to probes).foreach(_ => IntervalTree.findInterval(Policy, address(), byLower).await())
    SmttSearch(fetched.get.toDouble / probes, tree.values.map(_.depth).max, tree.size)

  /** An interval of the model: its upper boundary, its pool and its depth. */
  private case class Node(hi: BigInt, pool: Vector[BigInt], depth: Int)

  /** The policy of the model's boundary tokens; any hash serves. */
  private val Policy: PolicyId = ScriptHash.fromHex("00" * 28)

  /** The root interval, empty. */
  private val root: TreeMap[BigInt, Node] = TreeMap(
    BigInt(0) -> Node(Names.MaxAddress, Vector.empty, 0)
  )

  /** `tree` after the add of `k`: the interval of `k` is split while full, as the client does. */
  @scala.annotation.tailrec
  private def added(tree: TreeMap[BigInt, Node], k: BigInt, threshold: Int): TreeMap[BigInt, Node] =
    val (lo, n) = tree.maxBefore(k + 1).get
    if n.pool.size < threshold then tree.updated(lo, n.copy(pool = n.pool :+ k))
    else
      val m = (lo + n.hi) / 2
      val (left, right) = n.pool.partition(_ <= m)
      val split = tree
        .updated(lo, Node(m, left, n.depth + 1))
        .updated(m + 1, Node(n.hi, right, n.depth + 1))
      added(split, k, threshold)

  /** A UTxO of the model holding the boundaries `lo` and `hi`, which is all `findInterval` reads;
    * its address is any one.
    */
  private def utxoOf(lo: BigInt, hi: BigInt): Utxo =
    val tokens = Map(Policy -> Map(boundary(lo) -> 1L, boundary(hi) -> 1L))
    Utxo(
      TransactionInput(TransactionHash.fromHex("00" * 32), 0),
      TransactionOutput(Alice.address, Value.assets(tokens, Coin.zero))
    )

  private def boundary(n: BigInt): AssetName = AssetName(Names.boundaryName(n))
