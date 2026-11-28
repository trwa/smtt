package smtt.bench

import scala.annotation.tailrec

import scalus.cardano.ledger.{Transaction, Utxo}
import scalus.cardano.node.NodeSubmitError
import scalus.uplc.builtin.ByteString
import smtt.bench.Chain.submit

/** The cost of one accepted transaction.
  *
  * @param fee
  *   the fee, in lovelace
  * @param memory
  *   the script memory of all its redeemers
  * @param steps
  *   the script steps of all its redeemers
  * @param size
  *   its size in bytes, signed
  */
case class TxStats(fee: Long, memory: Long, steps: Long, size: Int)

/** See [[TxStats]]. */
object TxStats:
  /** The cost of `tx`. */
  def of(tx: Transaction): TxStats =
    val units = tx.witnessSet.redeemers.map(_.value.totalExUnits)
    TxStats(
      tx.body.value.fee.value,
      units.fold(0L)(_.memory),
      units.fold(0L)(_.steps),
      tx.toCbor.length
    )

/** The measured run of one workload on one design.
  *
  * @param accepted
  *   every accepted transaction, with what it did
  * @param rejected
  *   the transactions refused because another transaction of their batch had spent one of their
  *   inputs, by the kind of the refused one and the kind of the one that spent the input
  * @param lookups
  *   the queries made to find where the keys go, over every attempt
  * @param inserted
  *   the keys added
  * @param written
  *   the data writes done
  * @param locked
  *   the lovelace the structure holds at the end, preloaded keys included
  * @param keys
  *   the keys in the structure at the end, preloaded keys included
  * @param timeline
  *   after each batch: the operations done so far and the rejections so far
  */
case class Run(
    design: Design,
    workload: Workload,
    scripts: Scripts,
    accepted: Seq[(Kind, TxStats)],
    rejected: Map[(Kind, Kind), Int],
    lookups: Lookup,
    inserted: Int,
    written: Int,
    locked: Locked,
    keys: Int,
    timeline: Seq[(Int, Int)]
)

/** Runs a workload on a design, a batch at a time: every operation of a batch is built from the
  * same snapshot of the chain, then all are submitted in order. An operation whose transaction is
  * refused because one of its inputs is already spent is built again in the next batch, from the
  * chain then; any other refusal stops the run.
  */
object Runner:
  /** The batches after which a run is stopped as stuck. */
  val MaxBatches: Int = 100_000

  /** The state between two batches. */
  private case class State(
      pending: Vector[Op],
      present: Vector[ByteString],
      done: Int,
      accepted: Vector[(Kind, TxStats)],
      rejected: Map[(Kind, Kind), Int],
      lookups: Lookup,
      batches: Int,
      timeline: Vector[(Int, Int)]
  )

  /** Runs `workload` on a fresh structure of `design`, with its scripts as `scripts` says. */
  def run(design: Design, workload: Workload, scripts: Scripts = Scripts.Referenced): Run =
    val structure = Structure(design, scripts)
    val preloaded = loop(structure, start(workload.preload.map(Op.Insert(_)), Vector.empty), 1)
    val end = loop(structure, start(workload.ops, preloaded.present), workload.batch)
    val ops = workload.ops
    Run(
      design,
      workload,
      scripts,
      end.accepted,
      end.rejected,
      end.lookups,
      ops.count { case _: Op.Insert => true; case _ => false },
      ops.count { case _: Op.Write => true; case _ => false },
      structure.locked,
      end.present.size,
      end.timeline
    )

  private def start(ops: Seq[Op], present: Vector[ByteString]): State =
    State(ops.toVector, present, 0, Vector.empty, Map.empty, Lookup.none, 0, Vector.empty)

  @tailrec
  private def loop(s: Structure, st: State, batch: Int): State =
    if st.pending.isEmpty then st
    else
      if st.batches >= MaxBatches then throw IllegalStateException("the run is stuck")
      val ops = st.pending.take(batch)
      val fees = s.feeInputs
      if fees.size < ops.size then throw IllegalStateException(s"${fees.size} fee inputs only")
      val plans = ops.zip(fees).map((op, fee) => plan(s, op, st.present, fee))
      val answers = plans.map(p => submit(s.provider, p.tx))
      answers.foreach {
        case Left(_: NodeSubmitError.UtxoNotAvailable) | Right(_) => ()
        case Left(e) => throw IllegalStateException(s"refused, not for a spent input: $e")
      }
      val settled = ops.zip(plans).zip(answers).map { case ((op, p), a) => (op, p, a.isRight) }
      val finished = settled.filter((_, p, ok) => ok && p.completes).map(_._1)
      val retried = settled.filterNot((_, p, ok) => ok && p.completes).map(_._1)
      val rejected = conflicts(settled.map((_, p, ok) => (p, ok))).foldLeft(st.rejected) {
        (m, pair) => m.updated(pair, m.getOrElse(pair, 0) + 1)
      }
      val done = st.done + finished.size
      val next = st.copy(
        pending = retried ++ st.pending.drop(ops.size),
        present = st.present ++ finished.collect { case Op.Insert(k) => k },
        done = done,
        accepted = st.accepted ++ settled.filter(_._3).map((_, p, _) => (p.kind, TxStats.of(p.tx))),
        rejected = rejected,
        lookups = plans.foldLeft(st.lookups)(_ + _.lookup),
        batches = st.batches + 1,
        timeline = st.timeline :+ (done, rejected.values.sum)
      )
      loop(s, next, batch)

  /** For each refused plan of a batch, in submission order, its kind and the kind of the accepted
    * plan before it that spent one of its inputs.
    */
  private def conflicts(batch: Seq[(Plan, Boolean)]): Seq[(Kind, Kind)] =
    val spentBy =
      batch.filter(_._2).flatMap((p, _) => p.tx.body.value.inputs.toSeq.map(_ -> p.kind)).toMap
    batch.filterNot(_._2).map { (p, _) =>
      val winner = p.tx.body.value.inputs.toSeq.flatMap(spentBy.get).headOption
      (p.kind, winner.getOrElse(throw IllegalStateException("a refused input no plan spent")))
    }

  /** The transaction of `op` from the chain now, paid from `fee`. */
  private def plan(s: Structure, op: Op, present: Vector[ByteString], fee: Utxo): Plan =
    op match
      case Op.Insert(k)          => s.insert(k, Map(fee.input -> fee.output))
      case Op.Write(pick, value) =>
        val k = present((pick * present.size).toInt.min(present.size - 1))
        s.write(k, value, Map(fee.input -> fee.output))
