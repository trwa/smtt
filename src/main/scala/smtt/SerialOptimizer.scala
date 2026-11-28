package smtt

import scalus.uplc.transform.Optimizer
import scalus.uplc.{PlutusV3, Term}

/** An optimizer that runs `underlying` on one term at a time.
  *
  * A script applied to its parameters keeps the optimizer of the compiled script it came from, and
  * the optimizer of Scalus 1.5.0 logs into an unsynchronized buffer: two threads that force two
  * applications of one compiled contract at once can fail inside Scalus. Every compiled contract
  * of this library is wrapped with [[SerialOptimizer.serial]], so its applications are safe to
  * build from several threads.
  */
final class SerialOptimizer(underlying: Optimizer) extends Optimizer:

  /** Optimizes `term` while no other thread runs this optimizer. */
  def apply(term: Term): Term = synchronized(underlying(term))

  /** The log of the underlying optimizer. */
  def logs: Seq[String] = synchronized(underlying.logs)

/** The wrapper of compiled contracts. */
object SerialOptimizer:

  /** `script` with its optimizer serialized: every script derived from it, applied to parameters
    * or with error traces, shares the one lock.
    */
  def serial[A](script: PlutusV3[A]): PlutusV3[A] =
    script.copy(optimizer = SerialOptimizer(script.optimizer))
