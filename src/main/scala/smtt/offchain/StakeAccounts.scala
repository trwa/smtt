package smtt.offchain

import java.util.ServiceLoader

import scala.concurrent.Future
import scala.jdk.CollectionConverters.*

import scalus.cardano.address.StakeAddress
import scalus.cardano.ledger.Coin
import scalus.cardano.node.BlockchainProvider

/** The stake accounts of a chain: whether a stake credential is registered, and its reward
  * balance.
  *
  * The ledger accepts a withdrawal only of an account's whole balance, and a registration only of
  * a credential not yet registered. Anyone can register a contract's credential, and fund its
  * reward account (as the reward account of a stake pool or the return account of a governance
  * deposit), so a transaction that registers it, or withdraws from it, must read the account
  * first. Scalus 1.5's `BlockchainProvider` has no such query, so a provider answers it through
  * this trait: it mixes the trait in, or an adapter reads its accounts (see
  * [[StakeAccounts.apply]]).
  */
trait StakeAccounts:
  /** The reward balance of `account`, or `None` when its credential is not registered. */
  def rewardsOf(account: StakeAddress): Future[Either[SmttError, Option[Coin]]]

/** How the stake accounts of a provider are read. */
object StakeAccounts:
  /** An adapter that reads the stake accounts of the providers of one kind.
    *
    * The core of the client knows no provider but `BlockchainProvider`: each adapter is a class
    * with a constructor without arguments, named in the resource
    * `META-INF/services/smtt.offchain.StakeAccounts$Source`, which [[StakeAccounts.apply]] loads
    * with `java.util.ServiceLoader`. This library ships two, for the emulator
    * ([[emulator.EmulatorAccounts]]) and for Blockfrost ([[blockfrost.BlockfrostAccounts]]). A
    * fat jar that drops or overwrites that resource loses them without an error: concatenate the
    * `META-INF/services` files when assembling one.
    */
  trait Source:
    /** The stake accounts of `provider`, `None` when it is not of this adapter's kind. */
    def accountsOf(provider: BlockchainProvider): Option[StakeAccounts]

  /** The adapters on the class path, loaded once. */
  private lazy val sources: Seq[Source] =
    ServiceLoader.load(classOf[Source], classOf[Source].getClassLoader).asScala.toSeq

  /** The stake accounts of `provider`: its own when it mixes in [[StakeAccounts]], else those of
    * the first adapter of [[Source]] that knows its kind (the emulator's ledger state, the
    * `/accounts` endpoint of Blockfrost). Any other provider reads every account as not
    * registered, the client's behavior before it read accounts: `create` registers App and every
    * add and burn withdraws zero, which holds until someone else registers or funds App.
    */
  def apply(provider: BlockchainProvider): StakeAccounts = provider match
    case accounts: StakeAccounts => accounts
    case _ => sources.view.flatMap(_.accountsOf(provider)).headOption.getOrElse(unregistered)

  /** The accounts of a provider that cannot read them: none is registered. */
  private val unregistered: StakeAccounts = _ => Future.successful(Right(None))
