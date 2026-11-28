package smtt.example.names

import scalus.compiler.Options
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import scalus.uplc.builtin.Data.toData
import smtt.SerialOptimizer
import smtt.example.names.onchain.*

/** The compiled name registry, and its application to parameters. */
object NamesContract:
  private given Options = Options.release

  /** The registry before its parameters: applied to the `NamesParams` as `Data`. */
  lazy val compiled: PlutusV3[Data => Data => Unit] =
    SerialOptimizer.serial(PlutusV3.compile(NameRegistry.validate))

  /** The registry of one family: the script whose hash is its address and its stake credential. */
  def applied(p: NamesParams): PlutusV3[Data => Unit] = compiled(p.toData)
