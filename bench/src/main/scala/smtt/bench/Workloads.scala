package smtt.bench

import scala.util.Random

import scalus.uplc.builtin.ByteString

/** One operation of a workload. */
enum Op:
  /** Adds the 32 byte name `k`. */
  case Insert(k: ByteString)

  /** Rewrites the data of an existing key with `value`: the key at the fraction `pick` of the keys
    * present when the batch is built, so the choice is fixed by the seed and the key exists.
    */
  case Write(pick: Double, value: BigInt)

/** A sequence of operations, built and submitted in batches.
  *
  * @param name
  *   the title of the workload in the tables
  * @param preload
  *   keys added one by one before the measured operations, so writes have keys to write
  * @param ops
  *   the measured operations, in order
  * @param batch
  *   how many operations are built from one snapshot of the chain before any of them is submitted:
  *   independent clients that read at the same time
  */
case class Workload(name: String, preload: Seq[ByteString], ops: Seq[Op], batch: Int)

/** The workloads of the comparison, each fixed by its seed. */
object Workloads:
  /** The operations built from one snapshot of the chain. */
  val Batch: Int = 10

  /** The first byte of every clustered key: the cluster is a 256th of the address space. */
  val ClusterByte: Byte = 0x5a

  /** `n` inserts of keys spread uniformly over the address space. */
  def spread(n: Int, seed: Long = 1): Workload =
    Workload("Spread inserts", Seq.empty, keys(n, seed, cluster = false).map(Op.Insert(_)), Batch)

  /** `n` inserts of keys that share their first byte, [[ClusterByte]]. */
  def clustered(n: Int, seed: Long = 2): Workload =
    Workload("Clustered inserts", Seq.empty, keys(n, seed, cluster = true).map(Op.Insert(_)), Batch)

  /** `n` spread inserts interleaved with `n` data writes on existing keys, after `n / 10` keys
    * (at least one) are added unmeasured, so the first writes have keys to write.
    */
  def mixed(n: Int, seed: Long = 3): Workload =
    val rnd = Random(seed)
    val all = keys(n + math.max(1, n / 10), seed, cluster = false)
    val (preload, inserted) = all.splitAt(all.size - n)
    val ops = inserted.zipWithIndex.flatMap { (k, i) =>
      Seq(Op.Insert(k), Op.Write(rnd.nextDouble(), BigInt(i + 1)))
    }
    Workload("Inserts mixed with data writes", preload, ops, Batch)

  /** The three workloads with `n` inserts each. */
  def all(n: Int): Seq[Workload] = Seq(spread(n), clustered(n), mixed(n))

  /** `n` distinct 32 byte keys from `seed`: uniform, or with the first byte [[ClusterByte]]. */
  private def keys(n: Int, seed: Long, cluster: Boolean): Seq[ByteString] =
    val rnd = Random(seed)
    LazyList
      .continually {
        val bytes = Array.fill[Byte](32)(0)
        rnd.nextBytes(bytes)
        if cluster then bytes(0) = ClusterByte
        ByteString.fromArray(bytes)
      }
      .distinct
      .take(n)
      .toVector
