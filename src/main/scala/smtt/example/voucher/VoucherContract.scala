package smtt.example.voucher

import scalus.compiler.Options
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import scalus.uplc.builtin.Data.toData
import smtt.SerialOptimizer
import smtt.example.voucher.onchain.{VoucherParams, VoucherTreasury}

/** The compiled voucher treasury, and its application to parameters. */
object VoucherContract:
  private given Options = Options.release

  /** The treasury before its parameters: applied to the `VoucherParams` as `Data`. */
  lazy val compiled: PlutusV3[Data => Data => Unit] =
    SerialOptimizer.serial(PlutusV3.compile(VoucherTreasury.validate))

  /** The treasury for one parameter set: the script whose hash is its address and its stake
    * credential.
    */
  def applied(p: VoucherParams): PlutusV3[Data => Unit] = compiled(p.toData)
