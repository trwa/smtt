package smtt

import scalus.cardano.blueprint.{Blueprint, Contract}
import scalus.compiler.Options
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import smtt.onchain.{IndexAction, IndexParams, IndexValidator}

/** The compiled Index and its blueprint. */
object IndexContract extends Contract:
  private given Options = Options.release

  /** Index before its parameters: applied to the `IndexParams` as `Data`. */
  lazy val compiled: PlutusV3[Data => Data => Unit] =
    SerialOptimizer.serial(PlutusV3.compile(IndexValidator.validate))

  /** The CIP-57 blueprint: parameters `IndexParams`, mint redeemer `IndexAction`. */
  lazy val blueprint: Blueprint = Blueprint.plutusV3[IndexParams, IndexAction](
    title = "SMTT index",
    description = "The SMTT Index: interval UTxOs with two boundary tokens and a " +
      "pool, created by Init and divided by Split.",
    version = "0.1.0",
    license = Some("Apache-2.0"),
    compiled = MinterContract.typed[IndexParams](compiled)
  )
