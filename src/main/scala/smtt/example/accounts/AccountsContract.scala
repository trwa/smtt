package smtt.example.accounts

import scalus.compiler.Options
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import scalus.uplc.builtin.Data.toData
import smtt.SerialOptimizer
import smtt.example.accounts.onchain.{AccountsParams, AccountsValidator}

/** The compiled accounts contract, and its application to parameters. */
object AccountsContract:
  private given Options = Options.release

  /** The contract before its parameters: applied to the `AccountsParams` as `Data`. */
  lazy val compiled: PlutusV3[Data => Data => Unit] =
    SerialOptimizer.serial(PlutusV3.compile(AccountsValidator.validate))

  /** The contract for one family: the script whose hash is its address and its stake credential. */
  def applied(p: AccountsParams): PlutusV3[Data => Unit] = compiled(p.toData)
