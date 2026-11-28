package smtt.offchain

import java.util.concurrent.atomic.AtomicBoolean

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

import scalus.cardano.address.{Address, StakePayload}
import scalus.cardano.ledger.*
import scalus.cardano.node.BlockchainProvider
import scalus.cardano.txbuilder.{TransactionSigner, TxBuilder}
import scalus.uplc.builtin.{ByteString, Data}
import smtt.onchain.{Burn, FamilyRules, IndexParams, Names}

/** The high-level API of one tag family: create it, add, look up and burn keys over any chain
  * provider.
  *
  * A client exists only through [[SmttClient.forNewFamily]], whose [[create]] verifies the family
  * right after its `Init`, and [[SmttClient.attach]], which verifies an existing family before it
  * returns a client (see [[Verification.check]]): a family that does not verify is a
  * [[SmttError.Unverified]] and is never used. Until [[verify]] has succeeded (inside [[create]]
  * or [[SmttClient.attach]]), every add, burn and update returns
  * `SmttError.Unverified(`[[SmttClient.NotVerified]]`)`; lookups stay open.
  *
  * Every transaction is submitted and awaited until confirmed, then until the provider's view of
  * the UTxOs shows it (Blockfrost's lags the ledger for a while), so the next read sees it. A
  * transaction refused because one of its inputs is already spent (`BadInputsUTxO`, which Scalus
  * reports as `UtxoNotAvailable` for the emulator and for a node behind a provider alike) lost a
  * race, or was built on a stale view: the client waits until the view drops that input, reads
  * the chain again and retries, at most `maxAttempts` times. Any other refusal is returned at
  * once. Each wait for the view is bounded by [[SmttClient.Confirmation.catchUp]] and ends without
  * an error: an operation built on a view that never catches up ends in [[SmttError.Conflict]].
  *
  * Every add and burn reads App's stake account first and withdraws its whole reward balance, the
  * only withdrawal the ledger accepts, so a balance that anyone sends there blocks nothing; the
  * sponsor receives it with the change. A balance that arrives between the read and the
  * submission (at an epoch boundary) makes that one submission a [[SmttError.Submit]].
  *
  * Errors are values. Every future this class returns completes successfully, and every failure is
  * a `Left` of [[SmttError]]: a malformed raw address ([[SmttError.InvalidAddress]]), a query the
  * provider answers with an error ([[SmttError.Query]]), a provider future that fails
  * ([[SmttError.Provider]], with the original exception), a chain that is no tree
  * ([[SmttError.Inconsistent]]), a transaction that cannot be built ([[SmttError.Build]]) or is
  * refused ([[SmttError.Submit]], [[SmttError.Conflict]]). Nothing is thrown; only a fatal error of
  * the JVM fails a future. [[SmttError.Refused]] is left to the clients built on this one, for
  * the preconditions of their own.
  *
  * @param sponsor
  *   the address that pays the fees and receives the change; its UTxOs that carry a reference
  *   script, deployed scripts, are never spent
  * @param signer
  *   the keys that sign: the sponsor's, and those of [[AppAuth.signers]]
  * @param confirmation
  *   how long each submission is awaited: Scalus's default of 60 polls 1 s apart suits the
  *   emulator; a network with 20 s blocks, preprod or mainnet, wants a longer bound. Its
  *   [[CatchUp]] bounds each wait for the provider's view
  * @param maxAttempts
  *   how many times one operation is built and sent while it loses the race for an input, before
  *   it gives up with [[SmttError.Conflict]]; [[SmttClient.MaxAttempts]] by default
  * @param verified
  *   whether the family is known to verify already, as for the tests and the benchmarks of this
  *   library, which build the family themselves; `false` by default
  */
class SmttClient private[smtt] (
    /** The chain: the emulator in tests, Blockfrost on a network, whose stake accounts the
      * adapters of [[StakeAccounts.apply]] read. Another provider mixes in [[StakeAccounts]] or
      * adds a [[StakeAccounts.Source]], or App's account is read as not registered.
      */
    val provider: BlockchainProvider,
    /** The transaction builders of the family. */
    val offchain: SmttOffchain,
    /** App, named in the interval datums, parameterized by Minter's policy id. */
    val app: Script.PlutusV3,
    sponsor: Address,
    signer: TransactionSigner,
    confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
    maxAttempts: Int = SmttClient.MaxAttempts,
    verified: Boolean = false
):
  private given ExecutionContext = provider.executionContext

  import Submission.Outcome.Done

  private val submission = Submission(provider, sponsor, offchain, confirmation, maxAttempts)
  import submission.{retried, sent}

  private val trusted = AtomicBoolean(verified)

  private val reads = ChainReads(provider, offchain)
  import reads.{chunkOf, holderOf, liveInterval, rewardsOf}

  private val adds = Adds(offchain, app, sponsor, signer, reads, submission)

  /** Creates the family: the `Init` of [[SmttOffchain.create]] over the sponsor's UTxOs, the seed
    * among them, registering App's stake credential unless it is registered already, which anyone
    * may do first.
    *
    * The registration is read before the build: when someone registers App between the read and
    * the submission, or Blockfrost's account index lags a registration, the ledger refuses the
    * second registration as a [[SmttError.Submit]], and a second call reads it and succeeds.
    *
    * Once confirmed, the family is verified as [[SmttClient.attach]] does.
    *
    * @param intervalStake
    *   the staking part of the interval address, fixed from now on
    * @return
    *   the hash of the `Init`, or an [[SmttError]]: [[SmttError.Build]] when the seed is not the
    *   sponsor's or the threshold is out of range, [[SmttError.Unverified]] when the family read
    *   back does not verify
    */
  def create(
      intervalStake: Option[StakePayload] = None
  ): Future[Either[SmttError, TransactionHash]] =
    settled(retried(rewardsOf(app).flatMap { balance =>
      sent(offchain.create(_, app, intervalStake, sponsor, signer, balance.isDefined))
    }).flatMap {
      case Right(hash) => verify().map(_.map(_ => hash))
      case failed      => Future.successful(failed)
    })

  /** Reads the root interval of the family and checks it with [[Verification.check]].
    *
    * @return
    *   `Right(())`, [[SmttError.Unverified]] with the reason, or another [[SmttError]] when the
    *   chain cannot be read
    */
  def verify(): Future[Either[SmttError, Unit]] =
    settled(holderOf(offchain.indexId, AssetName(Names.boundaryName(BigInt(0)))).map { root =>
      val result = Verification.check(offchain, app, root).left.map(SmttError.Unverified(_))
      if result.isRight then trusted.set(true)
      result
    })

  /** Adds the key `key` at the address [[IntervalTree.addressOf]] of it: see [[addRaw]]. */
  def addKey(
      key: ByteString,
      chunkDatum: Data,
      auth: AppAuth
  ): Future[Either[SmttError, TransactionHash]] =
    addRaw(IntervalTree.addressOf(key), chunkDatum, auth)

  /** Adds the raw 32 byte name `k`: finds its interval, splits it first while its pool is full,
    * then mints the chunk tag of `k` to App with `chunkDatum`.
    *
    * @return
    *   the hash of the add, [[SmttError.AddressTaken]] when `k` is already in its pool, or another
    *   [[SmttError]]
    */
  def addRaw(
      k: ByteString,
      chunkDatum: Data,
      auth: AppAuth
  ): Future[Either[SmttError, TransactionHash]] =
    addRaw(k, chunkDatum, () => Future.successful(Right(auth)))

  /** Adds the raw name `k` as [[addRaw]] does, with the authorization `authorize` gives in each
    * attempt, from the chain as read then: a client whose App's steps spend UTxOs of its own (a
    * treasury) reads them again after a lost race, so a retry never spends what is gone.
    *
    * @return
    *   the results of [[addRaw]], or the error of `authorize`, which ends the operation
    */
  def addRaw(
      k: ByteString,
      chunkDatum: Data,
      authorize: () => Future[Either[SmttError, AppAuth]]
  ): Future[Either[SmttError, TransactionHash]] =
    valid(k)(verifiedOnly(retried(adds.once(k, chunkDatum, authorize))))

  /** The UTxO that holds the chunk tag of `key`'s address, if any: see [[lookupRaw]]. */
  def lookup(key: ByteString): Future[Either[SmttError, Option[Utxo]]] =
    lookupRaw(IntervalTree.addressOf(key))

  /** The UTxO that holds the chunk tag of the raw address `k`, if any: one query by asset. */
  def lookupRaw(k: ByteString): Future[Either[SmttError, Option[Utxo]]] =
    valid(k)(chunkOf(k).map(Right(_)))

  /** Burns the chunk tag of `key`'s address: see [[burnRaw]]. */
  def burn(
      key: ByteString,
      auth: AppAuth,
      payee: Option[Address] = None
  ): Future[Either[SmttError, TransactionHash]] =
    burnRaw(IntervalTree.addressOf(key), auth, payee)

  /** Burns the chunk tag of the raw address `k`, authorized by App with `auth`; the chunk's
    * lovelace goes to `payee`, or to the sponsor. In a [[smtt.onchain.Burn.Tombstone]] family the
    * address stays in its pool, so it can never be added again; in a [[smtt.onchain.Burn.Recycle]]
    * family the burn finds the interval of `k` and takes `k` out of its pool, so a later add can
    * mint it again.
    *
    * @return
    *   the hash of the burn, [[SmttError.Absent]] when no UTxO holds the tag, or another
    *   [[SmttError]]
    */
  def burnRaw(
      k: ByteString,
      auth: AppAuth,
      payee: Option[Address] = None
  ): Future[Either[SmttError, TransactionHash]] =
    valid(k)(verifiedOnly(retried(chunkOf(k).flatMap {
      case None        => Future.successful(Done(Left(SmttError.Absent(k))))
      case Some(chunk) =>
        for
          interval <-
            if offchain.params.rules.burn == Burn.Recycle then liveInterval(k).map(Some(_))
            else Future.successful(None)
          balance <- rewardsOf(app)
          result <- sent(
            offchain.burn(
              _,
              chunk,
              app,
              auth.redeemer,
              sponsor,
              signer,
              payee,
              auth.signers,
              auth.extra,
              balance.getOrElse(Coin.zero),
              interval
            )
          )
        yield result
    })))

  /** Rewrites the chunk of `key`'s address: see [[updateRaw]]. */
  def update(
      key: ByteString,
      auth: AppAuth,
      rewrite: Utxo => Either[SmttError, TxBuilder => TxBuilder]
  ): Future[Either[SmttError, TransactionHash]] =
    updateRaw(IntervalTree.addressOf(key), auth, rewrite)

  /** Writes the piece of state of the raw name `k`: spends its chunk at App, with App's spend
    * authorized by `auth`, and writes it back or moves it with the steps `rewrite` gives for the
    * chunk as read now (see [[ChunkUpdate.transaction]]). The transaction touches no interval.
    * A lost race is retried like the other operations, and `rewrite` runs again on the chunk read
    * then, so a precondition it checks holds for the chunk the transaction spends.
    *
    * @param rewrite
    *   the steps for the chunk read, or the [[SmttError]] (usually [[SmttError.Refused]]) that
    *   ends the operation before anything is built
    * @return
    *   the hash of the update, [[SmttError.Absent]] when no UTxO holds the tag, the error of
    *   `rewrite`, or another [[SmttError]]; App refusing the transaction is [[SmttError.Build]]
    */
  def updateRaw(
      k: ByteString,
      auth: AppAuth,
      rewrite: Utxo => Either[SmttError, TxBuilder => TxBuilder]
  ): Future[Either[SmttError, TransactionHash]] =
    valid(k)(verifiedOnly(retried(chunkOf(k).flatMap {
      case None        => Future.successful(Done(Left(SmttError.Absent(k))))
      case Some(chunk) =>
        rewrite(chunk) match
          case Left(error)  => Future.successful(Done(Left(error)))
          case Right(steps) =>
            sent(
              ChunkUpdate.transaction(offchain, _, chunk, app, auth, steps, sponsor, signer)
            )
    })))

  /** Whether the family's transactions read `script` from a reference UTxO of
    * [[SmttOffchain.scriptRefs]] instead of carrying it.
    */
  def references(script: Script.PlutusV3): Boolean =
    offchain.scriptRefs.contains(script.scriptHash)

  /** The interval that holds the raw address `k` now. */
  def intervalOf(k: ByteString): Future[Either[SmttError, Utxo]] =
    valid(k)(liveInterval(k).map(Right(_)))

  /** `run` settled into an error value when `k` is 32 bytes, [[SmttError.InvalidAddress]]
    * otherwise.
    */
  private def valid[A](k: ByteString)(
      run: => Future[Either[SmttError, A]]
  ): Future[Either[SmttError, A]] =
    if k.size != Names.Width.toInt then Future.successful(Left(SmttError.InvalidAddress(k)))
    else settled(run)

  /** `run` once the client has verified its family, [[SmttError.Unverified]] before. */
  private def verifiedOnly[A](
      run: => Future[Either[SmttError, A]]
  ): Future[Either[SmttError, A]] =
    if trusted.get then run
    else Future.successful(Left(SmttError.Unverified(SmttClient.NotVerified)))

  /** `run` settled into an error value: a [[Stop]] becomes its error, any other failure
    * [[SmttError.Provider]].
    */
  private def settled[A](run: => Future[Either[SmttError, A]]): Future[Either[SmttError, A]] =
    Future.delegate(run).recover {
      case SmttClient.Stop(error) => Left(error)
      case NonFatal(e)            => Left(SmttError.Provider(e))
    }

/** The limits of [[SmttClient]], and the two ways to get a client: for a new family, or attached
  * to an existing one.
  */
object SmttClient:
  /** The client of a new family, to be created with [[SmttClient.create]], which verifies it:
    * its [[SmttOffchain]] from [[smtt.onchain.IndexParams.of]] `seed` and `rules` (Index, then
    * Minter applied to Index's id), then App from `app` applied to Minter's policy id. App needs
    * that id and the id does not depend on App, so this order is the only one.
    *
    * @param app
    *   App as a function of the family's policy id (Minter's), for example
    *   `policy => MyContract.applied(MyParams(policy, ...)).script`
    * @param scriptRefs
    *   the reference UTxOs of Index, Minter and App, as in [[SmttOffchain.scriptRefs]]
    */
  def forNewFamily(
      provider: BlockchainProvider,
      seed: TransactionInput,
      rules: FamilyRules,
      app: PolicyId => Script.PlutusV3,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: Confirmation = Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): SmttClient =
    val offchain = offchainOf(provider, seed, rules, scriptRefs)
    SmttClient(provider, offchain, app(offchain.policyId), sponsor, signer, confirmation)

  /** The client of the existing family of `seed` and `rules` with App from `app`,
    * once it verifies: the same scripts as [[forNewFamily]], then [[SmttClient.verify]] on the
    * chain.
    *
    * @return
    *   the client, [[SmttError.Unverified]] when the family does not verify (it is not the one
    *   these parameters describe, or does not exist), or another [[SmttError]]
    */
  def attach(
      provider: BlockchainProvider,
      seed: TransactionInput,
      rules: FamilyRules,
      app: PolicyId => Script.PlutusV3,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: Confirmation = Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): Future[Either[SmttError, SmttClient]] =
    val client =
      forNewFamily(provider, seed, rules, app, sponsor, signer, confirmation, scriptRefs)
    client.verify().map(_.map(_ => client))(using provider.executionContext)

  /** The release scripts of a family, costed as a submitter does. */
  private def offchainOf(
      provider: BlockchainProvider,
      seed: TransactionInput,
      rules: FamilyRules,
      scriptRefs: Map[ScriptHash, Utxo]
  ): SmttOffchain =
    val env = provider.cardanoInfo
    SmttOffchain(
      env,
      PlutusScriptEvaluator(env, EvaluatorMode.EvaluateAndComputeCost),
      IndexParams.of(seed, rules),
      scriptRefs = scriptRefs
    )

  /** The reason of the [[SmttError.Unverified]] an operation returns before the client verified
    * its family.
    */
  val NotVerified: String =
    "the family is not verified: create it with this client, or attach to it, first"

  /** The default attempts of one operation before it gives up with [[SmttError.Conflict]]. */
  val MaxAttempts: Int = 3

  /** The bound of the wait for a submitted transaction: `attempts` polls `delayMs` milliseconds
    * apart. A transaction not confirmed within it is a [[SmttError.Submit]]. `catchUp` bounds
    * each wait for the provider's view of the UTxOs to catch up with the ledger.
    */
  final case class Confirmation(
      attempts: Int = 60,
      delayMs: Long = 1000L,
      catchUp: CatchUp = CatchUp()
  )

  /** An error that ends an operation early, carried as a failure until the operation settles. */
  final private[offchain] case class Stop(error: SmttError) extends Exception(error.toString)
