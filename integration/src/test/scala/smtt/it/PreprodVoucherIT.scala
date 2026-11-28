package smtt.it

import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedQueue

import scala.concurrent.duration.{Duration, DurationInt}
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import scala.util.Try

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.address.{
  Address,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart,
  StakeAddress
}
import scalus.cardano.ledger.*
import scalus.cardano.node.{
  BlockchainProvider,
  BlockfrostProvider,
  BlockfrostProviderPlatform,
  NetworkSubmitError,
  NodeSubmitError,
  SubmitError,
  TransactionStatus,
  UtxoQuery,
  UtxoQueryError,
  UtxoSource
}
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{TransactionSigner, TxBuilder}
import scalus.crypto.ed25519.{JvmEd25519Signer, SigningKey}
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{Builtins, ByteString, Data}
import scalus.utils.await
import smtt.example.voucher.*
import smtt.example.voucher.onchain.{Receipt, Voucher, VoucherParams, VoucherRedeemer}
import smtt.offchain.{SmttClient, SmttError, SmttOffchain, StakeAccounts}
import smtt.onchain.{Burn, FamilyRules, IndexParams, MinterAction}

/** The voucher example once on the preprod testnet, through Blockfrost: the only test that talks
  * to a network. It needs the variables of [[PreprodVoucherIT.Live]] and is cancelled without
  * them. It spends test ADA and waits for blocks, so it runs only on demand.
  */
class PreprodVoucherIT extends AnyFunSuite:
  import PreprodVoucherIT.*

  test("on preprod, five vouchers are paid once each, a receipt is reclaimed, all are found") {
    Live.fromEnv(sys.env) match
      case Left(missing) => cancel(missing)
      case Right(live)   => run(live)
  }

  private def run(live: Live): Unit =
    given ExecutionContext = ExecutionContext.global
    val blockfrost = BlockfrostProvider.preprod(live.blockfrostKey).await(Wait)
    val env = blockfrost.cardanoInfo
    val evaluator = PlutusScriptEvaluator(env, EvaluatorMode.EvaluateAndComputeCost)
    val (signer, keyHash) = live.signerAndKeyHash
    val sponsor = live.address
    val ownKey = sponsor match
      case ShelleyAddress(_, ShelleyPaymentPart.Key(h), ShelleyDelegationPart.Null) => h == keyHash
      case _                                                                        => false
    assert(ownKey, "the signing key does not match the enterprise address")

    val start = utxosOf(blockfrost, sponsor)
    val plain = Settling(blockfrost, None)
    val log = Log()
    // The builder takes collateral only among the sponsor's UTxOs that are not inputs already, so
    // the seed must not be the address's only UTxO.
    if start.count((_, out) => out.value.isOnlyAda) < 2 then
      log.step("prepare: a second UTxO at the funded address, for the collateral") {
        plain.submitAndPoll(
          TxBuilder(env)
            .payTo(sponsor, Value.lovelace(Collateral))
            .complete(start, sponsor)
            .sign(signer)
            .transaction,
          ConfirmAttempts,
          ConfirmDelayMs
        )
      }
    val ready = utxosOf(blockfrost, sponsor)
    val seed = ready.filter((_, out) => out.value.isOnlyAda).maxBy(_._2.value.coin.value)._1
    val family = SmttOffchain(
      env,
      evaluator,
      IndexParams.of(seed, FamilyRules(4, Burn.Tombstone))
    )
    val authorityKey = freshKey()
    val authority = JvmEd25519Signer.derivePublicKey(authorityKey)
    val treasury = VoucherContract.applied(VoucherParams(family.policyId, authority)).script
    val chain = Settling(blockfrost, Some(family.policyId))

    log.step("init: the family's root interval, and the treasury's stake registration") {
      chain.submitAndPoll(
        family.create(ready, treasury, None, sponsor, signer),
        ConfirmAttempts,
        ConfirmDelayMs
      )
    }
    val treasuryAddress = VoucherClient.treasuryAddress(env.network, treasury)
    log.step(s"fund: ${Funded / 1_000_000} test ADA to the treasury") {
      chain.submitAndPoll(
        TxBuilder(env)
          .payTo(treasuryAddress, Value.lovelace(Funded), VoucherClient.FundsDatum)
          .complete(utxosOf(chain, sponsor), sponsor)
          .sign(signer)
          .transaction,
        ConfirmAttempts,
        ConfirmDelayMs
      )
    }

    val confirmation = SmttClient.Confirmation(ConfirmAttempts, ConfirmDelayMs)
    val client = SmttClient(chain, family, treasury, sponsor, signer, confirmation)
    client.verify().await(Wait).fold(e => fail(s"verify the family: $e"), identity)
    val vouchers = VoucherClient(client)
    val deadline = BigInt(System.currentTimeMillis() + 2.hours.toMillis)
    val beneficiary = PubKeyHash(keyHash)
    val issued = (1 to 5).map(i =>
      Voucher(ByteString.fromString(s"preprod-$i"), beneficiary, BigInt(Amount), deadline)
    )
    def signed(v: Voucher): ByteString = VoucherClient.sign(family.policyId, v, authorityKey)

    def sentBy(hash: TransactionHash): Transaction =
      chain.sent.asScala.find(_.id == hash).getOrElse(fail(s"${hash.toHex} was not sent"))
    issued.zipWithIndex.foreach { (v, i) =>
      val seen = chain.sent.size
      val hash = expectRight(s"redeem ${i + 1}", vouchers.redeem(v, signed(v)).await(Wait))
      chain.sent.asScala.toSeq.drop(seen).foreach { tx =>
        actionOf(tx, family.policyId) match
          case None if splits(tx, family) =>
            log.record("split: a full interval cut in two", tx.id)
          case Some(_: MinterAction.Add) if tx.id == hash =>
            log.record(s"redeem ${i + 1}: pays $Amount lovelace, mints the receipt", hash)
          case other => fail(s"redeem ${i + 1} sent ${tx.id.toHex}, a ${other}")
      }
      val paid = paidTagged(sentBy(hash), env, v, vouchers).sum
      assert(paid >= Amount, s"redeem ${i + 1} paid $paid lovelace tagged")
    }
    val splitCount = chain.sent.asScala.count(splits(_, family))
    assert(splitCount >= 1, "five adds at threshold 4 split at least once")

    val again = vouchers.redeem(issued(1), signed(issued(1))).await(Wait)
    assert(again == Left(SmttError.AddressTaken(vouchers.addressOf(issued(1)))), again)

    val reclaimed = issued(2)
    val receiptCoin = client
      .lookupRaw(vouchers.addressOf(reclaimed))
      .await(Wait)
      .toOption
      .flatten
      .map(_.output.value.coin.value)
      .getOrElse(fail("the receipt of voucher 3 before its reclaim"))
    val hash = expectRight("reclaim", vouchers.reclaim(reclaimed).await(Wait))
    log.record("reclaim 3: burns the receipt, its lovelace to the beneficiary", hash)
    val returned = paidTagged(sentBy(hash), env, reclaimed, vouchers).sum
    assert(returned >= receiptCoin, s"the reclaim paid $returned of $receiptCoin lovelace tagged")
    val afterReclaim = vouchers.redeem(reclaimed, signed(reclaimed)).await(Wait)
    assert(afterReclaim == Left(SmttError.AddressTaken(vouchers.addressOf(reclaimed))))

    issued.foreach { v =>
      val found = client.lookupRaw(vouchers.addressOf(v)).await(Wait)
      if v == reclaimed then assert(found == Right(None), s"${v.id.toHex} after its reclaim")
      else
        val receipt = found.toOption.flatten
        assert(receipt.exists(_.output.address == treasuryAddress), found)
        assert(receipt.exists(_.output.inlineDatum.contains(Receipt(v.id, beneficiary).toData)))
    }
    val never = issued.head.copy(id = ByteString.fromString("never-issued"))
    assert(client.lookupRaw(vouchers.addressOf(never)).await(Wait) == Right(None))

    val spent = lovelace(start) - lovelace(utxosOf(chain, sponsor))
    log.summary(family.policyId, splitCount, spent)

    val refused = Refusal(chain, client, family, treasury, treasuryAddress, sponsor, signer)
    val (balanceBefore, balanceAfter, refusal) =
      refused.redeemAgain(issued(1), signed(issued(1)), vouchers)
    assert(balanceAfter == balanceBefore, "a refused submission takes no collateral")
    println(s"refused double redemption: $refusal")
    println(s"balance before $balanceBefore, after $balanceAfter lovelace")

  /** The lovelace of the outputs of `tx` at the beneficiary's enterprise address tagged with `v`'s
    * address, as the treasury counts the payment.
    */
  private def paidTagged(
      tx: Transaction,
      env: CardanoInfo,
      v: Voucher,
      vouchers: VoucherClient
  ): Seq[Long] =
    val at = VoucherClient.beneficiaryAddress(env.network, v.beneficiary)
    val tag = DatumOption.Inline(vouchers.addressOf(v).toData)
    tx.body.value.outputs
      .map(_.value)
      .filter(out => out.address == at && out.datumOption.contains(tag))
      .map(_.value.coin.value)

  /** The hash in `result`, or a failure that names `what` and the error. */
  private def expectRight(what: String, result: Either[SmttError, TransactionHash]) =
    result.fold(e => fail(s"$what: $e"), identity)

  /** The UTxOs at `address` now, or a failure. */
  private def utxosOf(provider: BlockchainProvider, address: Address): Utxos =
    provider.findUtxos(address).await(Wait).fold(e => fail(s"reading an address: $e"), identity)

/** The configuration and the helpers of [[PreprodVoucherIT]]. */
object PreprodVoucherIT:
  /** The lovelace the treasury is funded with. */
  val Funded: Long = 20_000_000L

  /** The lovelace of the UTxO the run makes for the collateral, when the address has one UTxO. */
  val Collateral: Long = 10_000_000L

  /** The amount of each voucher. */
  val Amount: Long = 3_000_000L

  /** The bound of each step that waits for the chain. */
  val Wait: Duration = 15.minutes

  /** The attempts of the confirmation poll, a little more than ten minutes of preprod blocks. */
  val ConfirmAttempts: Int = 300

  /** The pause between two attempts of the confirmation poll. */
  val ConfirmDelayMs: Long = 2000

  /** The rounds of queries after a confirmation before the indexes must show it. */
  val SettleRounds: Int = 60

  /** The pause between two rounds of queries. */
  val SettleDelayMs: Long = 3000

  /** What the run needs from the environment. The key and the project id never leave this class:
    * `toString` names only the address, which is public.
    */
  final class Live(skeyHex: String, val address: Address, val blockfrostKey: String):
    /** The signer of the address's key, and the hash of that key. */
    def signerAndKeyHash: (TransactionSigner, AddrKeyHash) =
      val sk = SigningKey.unsafeFromByteString(ByteString.fromHex(skeyHex))
      val vk = JvmEd25519Signer.derivePublicKey(sk)
      (
        TransactionSigner(Set[(ByteString, ByteString)]((sk, vk))),
        AddrKeyHash(Builtins.blake2b_224(vk))
      )

    override def toString: String = "Live(secrets hidden)"

  /** Reads [[Live]] from the environment. */
  object Live:
    /** The variables, by name: the hex Ed25519 seed of an enterprise testnet payment key, its
      * address in bech32, and a Blockfrost project id of preprod.
      */
    val Names: Seq[String] =
      Seq("SMTT_PREPROD_SKEY", "SMTT_PREPROD_ADDRESS", "SMTT_BLOCKFROST_PREPROD")

    /** The configuration, or why the run cannot start: a variable not set, or an address that
      * does not parse. The message names the variables, never their values.
      */
    def fromEnv(env: Map[String, String]): Either[String, Live] =
      Names.map(env.get).map(_.filter(_.nonEmpty)) match
        case Seq(Some(skey), Some(address), Some(key)) =>
          Try(Address.fromBech32(address)).toOption
            .map(Live(skey, _, key))
            .toRight("SMTT_PREPROD_ADDRESS is not a bech32 address, so not run on preprod")
        case _ => Left(s"needs ${Names.mkString(", ")}: not set, so not run on preprod")

  /** A fresh Ed25519 key, the authority of this run only. */
  def freshKey(): SigningKey =
    val bytes = new Array[Byte](32)
    SecureRandom().nextBytes(bytes)
    SigningKey.unsafeFromByteString(ByteString.fromArray(bytes))

  /** Whether `tx` mints under Index of `family`: a split, once the family exists. */
  def splits(tx: Transaction, family: SmttOffchain): Boolean =
    tx.body.value.mint.toSeq.flatMap(_.assets.keys).contains(family.indexId)

  /** The action of Minter in `tx`: the redeemer of its mint under `policy`, if any. */
  def actionOf(tx: Transaction, policy: PolicyId): Option[MinterAction] =
    val index = tx.body.value.mint.toSeq.flatMap(_.assets.keys).indexOf(policy)
    tx.witnessSet.redeemers.toSeq
      .flatMap(_.value.toSeq)
      .find(r => r.tag == RedeemerTag.Mint && r.index == index)
      .flatMap(r => Try(r.data.to[MinterAction]).toOption)

  /** A second redemption of a voucher built without the client's check, so the chain decides:
    * the honest shape of a redemption, for an address its pool already holds.
    */
  final class Refusal(
      chain: BlockchainProvider,
      client: SmttClient,
      family: SmttOffchain,
      treasury: Script.PlutusV3,
      treasuryAddress: Address,
      sponsor: Address,
      signer: TransactionSigner
  ):
    /** Builds the Add of `v` again over the chain now, the scripts not run, a quarter of the
      * budget each, and submits it.
      *
      * @return
      *   the sponsor's lovelace before and after, and the node's answer, which must be a script
      *   failure
      */
    def redeemAgain(
        v: Voucher,
        signature: ByteString,
        vouchers: VoucherClient
    ): (Long, Long, String) =
      val env = chain.cardanoInfo
      val unchecked = family.copy(evaluator =
        PlutusScriptEvaluator.const(
          ExUnits(
            env.protocolParams.maxTxExecutionUnits.memory / 4,
            env.protocolParams.maxTxExecutionUnits.steps / 4
          )
        )
      )
      val k = vouchers.addressOf(v)
      val interval = client.intervalOf(k).await(Wait).fold(e => fail(e.toString), identity)
      val free = read(chain, treasuryAddress).toSeq
        .filter((_, out) => out.value.isOnlyAda && out.inlineDatum.isDefined)
        .map(Utxo(_))
      val redeemer = VoucherRedeemer.Redeem(v, signature).toData
      val taken = free.map(_.output.value.coin.value).sum
      val extra: TxBuilder => TxBuilder = b =>
        free
          .foldLeft(b)((acc, u) => acc.spend(u, redeemer, treasury))
          .payTo(
            VoucherClient.beneficiaryAddress(env.network, v.beneficiary),
            Value.lovelace(v.amount.toLong),
            k.toData
          )
          .payTo(treasuryAddress, Value.lovelace(taken - v.amount.toLong), VoucherClient.FundsDatum)
          .validTo(java.time.Instant.ofEpochMilli(v.validUntil.toLong))
      val utxos = read(chain, sponsor)
      val tx = unchecked.add(
        utxos,
        interval,
        k,
        treasury,
        Receipt(v.id, v.beneficiary).toData,
        redeemer,
        sponsor,
        signer,
        extra = extra
      )
      val answer = chain.submit(tx).await(Wait)
      val after = lovelace(read(chain, sponsor))
      answer match
        case Left(e: NodeSubmitError) if scriptRefused(e) =>
          (lovelace(utxos), after, s"${e.rule}: ${e.message.take(600)}")
        case other => fail(s"expected the node to refuse a script, got $other")

    /** Whether the node refused a script in phase two, whatever name Scalus gave the refusal. */
    private def scriptRefused(e: NodeSubmitError): Boolean = e match
      case _: NodeSubmitError.ScriptFailure    => true
      case _: NodeSubmitError.UtxoNotAvailable => false
      case other => Seq("PlutusFailure", "FailedUnexpectedly").exists(other.message.contains)

  private def read(chain: BlockchainProvider, address: Address): Utxos =
    chain.findUtxos(address).await(Wait).fold(e => fail(s"reading an address: $e"), identity)

  private def fail(message: String): Nothing = org.scalatest.Assertions.fail(message)

  /** The lovelace of `utxos`. */
  def lovelace(utxos: Utxos): Long = utxos.values.map(_.value.coin.value).sum

  /** The transactions of the run with their roles, printed at the end for the demo document. */
  final class Log:
    private val lines = ConcurrentLinkedQueue[(String, TransactionHash)]()

    /** The transactions recorded so far. */
    def size: Int = lines.size

    /** Records the confirmed `hash` with its `role`. */
    def record(role: String, hash: TransactionHash): Unit =
      val _ = lines.add((role, hash))

    /** Runs a submission, fails on its error, and records its hash with `role`. */
    def step(role: String)(submit: => Future[Either[SubmitError, TransactionHash]]): Unit =
      submit.await(Wait).fold(e => org.scalatest.Assertions.fail(s"$role: $e"), record(role, _))

    /** Prints every transaction, the policy id, the splits and the test ADA spent. */
    def summary(policy: PolicyId, splits: Int, spent: Long): Unit =
      println(s"policy id ${policy.toHex}")
      lines.asScala.foreach((role, hash) => println(s"tx ${hash.toHex} $role"))
      println(s"splits $splits, spent $spent lovelace")

  /** Blockfrost with, after each confirmation, a wait until the queries by address, and by asset
    * of the family `policy` when given, show the transaction: its outputs there, its inputs gone,
    * its burned names held by nobody. The client reads right after each submission, and
    * Blockfrost's indexes can lag the confirmation. The confirmation's own bound is the caller's.
    */
  final class Settling(inner: BlockchainProvider, policy: Option[PolicyId])
      extends BlockchainProvider,
        StakeAccounts:
    /** Every transaction confirmed and settled, in order. */
    val sent: ConcurrentLinkedQueue[Transaction] = ConcurrentLinkedQueue()

    def executionContext: ExecutionContext = inner.executionContext
    def cardanoInfo: CardanoInfo = inner.cardanoInfo
    def fetchLatestParams: Future[ProtocolParams] = inner.fetchLatestParams
    def findUtxos(q: UtxoQuery): Future[Either[UtxoQueryError, Utxos]] = inner.findUtxos(q)
    def currentSlot: Future[SlotNo] = inner.currentSlot
    def getDatum(datumHash: DataHash): Future[Option[Data]] = inner.getDatum(datumHash)
    def rewardsOf(account: StakeAddress): Future[Either[SmttError, Option[Coin]]] =
      StakeAccounts(inner).rewardsOf(account)
    def submit(transaction: Transaction): Future[Either[SubmitError, TransactionHash]] =
      inner.submit(transaction)
    override def checkTransaction(txHash: TransactionHash): Future[TransactionStatus] =
      inner.checkTransaction(txHash)
    override def pollForConfirmation(
        txHash: TransactionHash,
        maxAttempts: Int,
        delayMs: Long
    ): Future[TransactionStatus] = inner.pollForConfirmation(txHash, maxAttempts, delayMs)

    override def submitAndPoll(
        transaction: Transaction,
        maxAttempts: Int,
        delayMs: Long
    ): Future[Either[SubmitError, TransactionHash]] =
      given ExecutionContext = executionContext
      inner.submitAndPoll(transaction, maxAttempts, delayMs).flatMap {
        case Right(hash) =>
          settled(transaction, SettleRounds).map { shown =>
            val _ = sent.add(transaction)
            if shown then Right(hash)
            else Left(NetworkSubmitError.ConnectionError(s"${hash.toHex} confirmed, not indexed"))
          }
        case refused => Future.successful(refused)
      }

    private def settled(tx: Transaction, rounds: Int)(using ExecutionContext): Future[Boolean] =
      shown(tx).flatMap {
        case true            => Future.successful(true)
        case _ if rounds > 1 =>
          BlockfrostProviderPlatform
            .delayFuture(SettleDelayMs)
            .flatMap(_ => settled(tx, rounds - 1))
        case _ => Future.successful(false)
      }

    private def shown(tx: Transaction)(using ExecutionContext): Future[Boolean] =
      val outputs = tx.body.value.outputs.map(_.value).zipWithIndex.map { (out, i) =>
        TransactionInput(tx.id, i) -> out
      }
      val spent = tx.body.value.inputs.toSet
      val byAddress = outputs.groupMap(_._2.address)(_._1).toSeq.map { (address, inputs) =>
        inner.findUtxos(address).map {
          case Right(utxos) => inputs.forall(utxos.contains) && spent.forall(!utxos.contains(_))
          case Left(_)      => false
        }
      }
      val held = outputs.flatMap { (input, out) =>
        family(out.value.assets).map { (p, name, _) =>
          holders(p, name).map(_.contains(Set(input)))
        }
      }
      val burned = tx.body.value.mint.toSeq
        .flatMap(m => family(m).collect { case (p, n, q) if q < 0 => (p, n) })
        .map((p, name) => holders(p, name).map(_.contains(Set.empty)))
      Future.sequence(byAddress ++ held ++ burned).map(_.forall(identity))

    /** The tokens of the family in `assets`, none when no family is given. */
    private def family(assets: MultiAsset): Seq[(PolicyId, AssetName, Long)] =
      policy.toSeq.flatMap(p =>
        assets.assets.get(p).toSeq.flatMap(_.toSeq).map((name, q) => (p, name, q))
      )

    private def holders(p: PolicyId, name: AssetName)(using
        ExecutionContext
    ): Future[Option[Set[TransactionInput]]] =
      inner.findUtxos(UtxoQuery(UtxoSource.FromAsset(p, name))).map {
        case Right(utxos)                     => Some(utxos.keySet)
        case Left(UtxoQueryError.NotFound(_)) => Some(Set.empty)
        case Left(_)                          => None
      }
