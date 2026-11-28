package smtt.example.registry

import scalus.compiler.Options
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import scalus.uplc.builtin.Data.toData
import smtt.SerialOptimizer
import smtt.example.registry.onchain.*

/** The compiled registry, and its application to parameters. */
object RegistryContract:
  private given Options = Options.release

  /** The registry before its parameters: applied to the `RegistryParams` as `Data`. */
  lazy val compiled: PlutusV3[Data => Data => Unit] =
    SerialOptimizer.serial(PlutusV3.compile(RegistryValidator.validate))

  /** The registry for one parameter set: the script whose hash is its address and its stake
    * credential.
    */
  def applied(p: RegistryParams): PlutusV3[Data => Unit] = compiled(p.toData)
