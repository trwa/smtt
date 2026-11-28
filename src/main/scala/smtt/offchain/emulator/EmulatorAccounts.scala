package smtt.offchain.emulator

import scala.concurrent.Future

import scalus.cardano.node.{BlockchainProvider, EmulatorBase}
import smtt.offchain.StakeAccounts

/** The stake accounts of Scalus's emulator, read from its ledger state. */
object EmulatorAccounts:
  /** The accounts of `emulator`'s ledger state. */
  def apply(emulator: EmulatorBase): StakeAccounts = account =>
    Future.successful(
      Right(emulator.certState.dstate.accounts.get(account.credential).map(_.balance))
    )

/** The adapter that lets [[smtt.offchain.StakeAccounts.apply]] read an emulator. */
final class EmulatorSource extends StakeAccounts.Source:
  /** [[EmulatorAccounts]] of `provider` when it is an emulator. */
  def accountsOf(provider: BlockchainProvider): Option[StakeAccounts] = provider match
    case emulator: EmulatorBase => Some(EmulatorAccounts(emulator))
    case _                      => None
