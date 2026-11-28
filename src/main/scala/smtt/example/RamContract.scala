package smtt.example

import scalus.compiler.Options
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import scalus.uplc.builtin.Data.toData
import smtt.SerialOptimizer
import smtt.example.onchain.{RamParams, RamValidator}

/** The compiled example App, and its application to parameters. */
object RamContract:
  private given Options = Options.release

  /** App before its parameters: applied to the `RamParams` as `Data`, then to the script context.
    */
  lazy val compiled: PlutusV3[Data => Data => Unit] =
    SerialOptimizer.serial(PlutusV3.compile(RamValidator.validate))

  /** App for one parameter set: the script whose hash is the stake credential App runs under. */
  def applied(p: RamParams): PlutusV3[Data => Unit] = compiled(p.toData)
