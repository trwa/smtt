package smtt.example.certificates

import scalus.compiler.Options
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import scalus.uplc.builtin.Data.toData
import smtt.SerialOptimizer
import smtt.example.certificates.onchain.*

/** The compiled issuing contract, and its application to parameters. */
object CertificatesContract:
  private given Options = Options.release

  /** The contract before its parameters: applied to the `CertificatesParams` as `Data`. */
  lazy val compiled: PlutusV3[Data => Data => Unit] =
    SerialOptimizer.serial(PlutusV3.compile(CertificatesValidator.validate))

  /** The contract for one parameter set: the script whose hash is its address and its stake
    * credential.
    */
  def applied(p: CertificatesParams): PlutusV3[Data => Unit] = compiled(p.toData)
