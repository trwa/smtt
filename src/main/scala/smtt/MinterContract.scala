package smtt

import scalus.cardano.blueprint.{Blueprint, Contract}
import scalus.compiler.Options
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import smtt.onchain.{MinterAction, MinterParams, MinterValidator}

/** The compiled Minter and its blueprint. */
object MinterContract extends Contract:
  private given Options = Options.release

  /** Minter before its parameters: applied to the `MinterParams` as `Data`. */
  lazy val compiled: PlutusV3[Data => Data => Unit] =
    SerialOptimizer.serial(PlutusV3.compile(MinterValidator.validate))

  /** The CIP-57 blueprint: parameters `MinterParams`, mint redeemer `MinterAction`. */
  lazy val blueprint: Blueprint = Blueprint.plutusV3[MinterParams, MinterAction](
    title = "SMTT minter",
    description = "The SMTT Minter: the tags of a family, each minted at most once, born " +
      "in the App; it reads intervals through the boundary tokens of Index.",
    version = "0.1.0",
    license = Some("Apache-2.0"),
    compiled = typed[MinterParams](compiled)
  )

  /** `script` as the blueprint types it: the parameter `P` before the script context. The
    * parameter is applied as Data at the UPLC level; the cast only relabels the phantom type for
    * the schema derivation.
    */
  private[smtt] def typed[P](script: PlutusV3[Data => Data => Unit]): PlutusV3[P => Data => Unit] =
    script.asInstanceOf[PlutusV3[
      P => Data => Unit
    ]] // scalafix:ok DisableSyntax.asInstanceOf; phantom type
