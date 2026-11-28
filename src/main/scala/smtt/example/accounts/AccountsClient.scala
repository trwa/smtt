package smtt.example.accounts

import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

import scalus.cardano.address.{
  Address,
  Network,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart
}
import scalus.cardano.ledger.*
import scalus.cardano.node.BlockchainProvider
import scalus.cardano.onchain.plutus.v3.PubKeyHash
import scalus.cardano.txbuilder.{TransactionSigner, TxBuilder}
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import smtt.example.accounts.onchain.{AccountsParams, AccountsRedeemer}
import smtt.offchain.{AppAuth, ChunkUpdate, IntervalTree, SmttClient, SmttError}
import smtt.onchain.{Burn, FamilyRules}

/** The off-chain side of the accounts contract: open an account, deposit, withdraw, read the
  * balance, close it.
  *
  * Each owner's account is one chunk of the family, at the address of the hash of the owner's
  * key, with its balance in lovelace as the inline datum. A deposit or a withdrawal is an
  * [[smtt.offchain.SmttClient.update]]: it spends that chunk alone and runs only the contract's
  * spend purpose, so the accounts of two owners are updated in parallel, in transactions built
  * from the same snapshot of the chain. Two updates of one account contend for its UTxO, and the
  * client retries the one that loses, on the account as read then.
  *
  * @param client
  *   the client of the tag family whose App is the accounts contract: its sponsor pays the fees,
  *   receives the change (a withdrawal's lovelace, a closed account's lovelace) and pays an open's
  *   min-ADA; its signer holds the sponsor's key and the owner's
  */
class AccountsClient(val client: SmttClient):
  private given ExecutionContext = client.provider.executionContext

  /** The enterprise address of the contract, where every account sits. */
  val accountsAddress: Address =
    AccountsClient.accountsAddress(client.offchain.env.network, client.app)

  /** Opens the account of `owner` with balance zero: adds the address of `owner`'s key, which
    * mints its chunk tag to the contract; the sponsor pays its min-ADA, which stays in the account
    * until it is closed. The owner signs.
    *
    * @return
    *   the hash of the add, [[smtt.offchain.SmttError.AddressTaken]] when `owner` has or had an
    *   account (a closed account is never opened again), or another [[smtt.offchain.SmttError]]
    */
  def open(owner: PubKeyHash): Future[Either[SmttError, TransactionHash]] =
    client.addKey(owner.hash, BigInt(0).toData, AccountsClient.auth(AccountsRedeemer.Open(owner)))

  /** The balance of `owner`'s account, in lovelace.
    *
    * @return
    *   the balance, [[smtt.offchain.SmttError.Absent]] when `owner` has no account, or another
    *   [[smtt.offchain.SmttError]]; the future always completes successfully
    */
  def balance(owner: PubKeyHash): Future[Either[SmttError, BigInt]] =
    client
      .lookup(owner.hash)
      .map(
        _.flatMap(_.toRight(SmttError.Absent(addressOf(owner))).flatMap(AccountsClient.balanceOf))
      )

  /** Deposits `amount` lovelace into `owner`'s account, out of the sponsor's funds.
    *
    * @return
    *   the hash of the deposit, [[smtt.offchain.SmttError.Refused]] when the amount is not
    *   positive, [[smtt.offchain.SmttError.Absent]] when `owner` has no account, or another
    *   [[smtt.offchain.SmttError]] of [[smtt.offchain.SmttClient.update]]; the future always
    *   completes successfully
    */
  def deposit(owner: PubKeyHash, amount: Long): Future[Either[SmttError, TransactionHash]] =
    if amount <= 0 then Future.successful(Left(SmttError.Refused("the amount is not positive")))
    else updated(owner)(b => Right(b + amount))

  /** Withdraws `amount` lovelace from `owner`'s account; they go to the sponsor with the change.
    *
    * @return
    *   the hash of the withdrawal, [[smtt.offchain.SmttError.Refused]] when the amount is not
    *   positive or more than the balance, or the errors of [[deposit]]
    */
  def withdraw(owner: PubKeyHash, amount: Long): Future[Either[SmttError, TransactionHash]] =
    if amount <= 0 then Future.successful(Left(SmttError.Refused("the amount is not positive")))
    else
      updated(owner)(b =>
        if b < amount then Left(SmttError.Refused("the account holds less than the amount"))
        else Right(b - amount)
      )

  /** Closes `owner`'s account: burns its chunk tag, and its whole lovelace, balance and min-ADA,
    * goes to the sponsor. The family is `Tombstone`, so `owner` never opens an account again.
    *
    * @return
    *   the hash of the burn, [[smtt.offchain.SmttError.Absent]] when `owner` has no account, or
    *   another [[smtt.offchain.SmttError]]
    */
  def close(owner: PubKeyHash): Future[Either[SmttError, TransactionHash]] =
    client.burn(owner.hash, AccountsClient.auth(AccountsRedeemer.Close(owner)))

  /** The deposit or withdrawal that writes `account`, the account of `owner`, back with the
    * balance `newBalance`, sponsored by `sponsor` from `utxos` and signed by `signer`: the
    * transaction [[smtt.offchain.SmttClient.update]] sends, as a pure builder. Two owners'
    * transactions built from one snapshot of the chain both go through.
    *
    * @throws IllegalArgumentException
    *   when `account` has no balance datum
    */
  def updateTransaction(
      account: Utxo,
      owner: PubKeyHash,
      newBalance: BigInt,
      utxos: Utxos,
      sponsor: Address,
      signer: TransactionSigner
  ): Transaction =
    val rewrite = AccountsClient
      .rewrite(account, newBalance)
      .fold(e => throw IllegalArgumentException(e.toString), identity)
    ChunkUpdate.transaction(
      client.offchain,
      utxos.filter((_, out) => out.scriptRef.isEmpty),
      account,
      client.app,
      AccountsClient.auth(AccountsRedeemer.Update(owner)),
      rewrite,
      sponsor,
      signer
    )

  /** The address of `owner`'s account in this family. */
  def addressOf(owner: PubKeyHash): ByteString = AccountsClient.addressOf(owner)

  /** Writes `owner`'s account back with the balance `next` makes of the one read. */
  private def updated(
      owner: PubKeyHash
  )(next: BigInt => Either[SmttError, BigInt]): Future[Either[SmttError, TransactionHash]] =
    client.update(
      owner.hash,
      AccountsClient.auth(AccountsRedeemer.Update(owner)),
      account =>
        AccountsClient
          .balanceOf(account)
          .flatMap(next)
          .flatMap(AccountsClient.rewrite(account, _))
    )

/** The addresses of the accounts, and the client of a new family. */
object AccountsClient:
  /** The accounts client of a new `Tombstone` family whose App is the accounts contract, applied to
    * the family's policy id by [[smtt.offchain.SmttClient.forNewFamily]]. The client acts once its
    * [[smtt.offchain.SmttClient.create]] has created and verified the family; another user of the
    * family takes [[attach]] instead.
    */
  def forNewFamily(
      provider: BlockchainProvider,
      seed: TransactionInput,
      threshold: BigInt,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): AccountsClient =
    AccountsClient(
      SmttClient.forNewFamily(
        provider,
        seed,
        FamilyRules(threshold, Burn.Tombstone),
        policy => AccountsContract.applied(AccountsParams(policy)).script,
        sponsor,
        signer,
        confirmation,
        scriptRefs
      )
    )

  /** The accounts client of an existing family of accounts, for a second user: attaches to the
    * family of `seed` and `threshold` with [[smtt.offchain.SmttClient.attach]], which verifies
    * that its Minter and its App are the accounts App's before the client acts.
    *
    * @return
    *   the client, or [[smtt.offchain.SmttError.Unverified]] when no such family of accounts
    *   exists, or another [[smtt.offchain.SmttError]]; the future always completes successfully
    */
  def attach(
      provider: BlockchainProvider,
      seed: TransactionInput,
      threshold: BigInt,
      sponsor: Address,
      signer: TransactionSigner,
      confirmation: SmttClient.Confirmation = SmttClient.Confirmation(),
      scriptRefs: Map[ScriptHash, Utxo] = Map.empty
  ): Future[Either[SmttError, AccountsClient]] =
    SmttClient
      .attach(
        provider,
        seed,
        FamilyRules(threshold, Burn.Tombstone),
        policy => AccountsContract.applied(AccountsParams(policy)).script,
        sponsor,
        signer,
        confirmation,
        scriptRefs
      )
      .map(_.map(AccountsClient(_)))(using provider.executionContext)

  /** What the contract needs for `redeemer`: the redeemer, and the signature of the owner it
    * names.
    */
  def auth(redeemer: AccountsRedeemer): AppAuth =
    val owner = redeemer match
      case AccountsRedeemer.Open(o)   => o
      case AccountsRedeemer.Update(o) => o
      case AccountsRedeemer.Close(o)  => o
    AppAuth(redeemer.toData, signers = Set(AddrKeyHash.fromByteString(owner.hash)))

  /** The steps that write `account` back with the balance `newBalance`: the same address and
    * tokens, its lovelace moved by the difference to the balance it holds now, or
    * [[smtt.offchain.SmttError.Inconsistent]] when it has no balance datum.
    */
  def rewrite(account: Utxo, newBalance: BigInt): Either[SmttError, TxBuilder => TxBuilder] =
    balanceOf(account).map { old =>
      val coin = Coin(account.output.value.coin.value + (newBalance - old).toLong)
      val written = TransactionOutput(
        account.output.address,
        Value(coin, account.output.value.assets),
        newBalance.toData
      )
      _.output(written)
    }

  /** The address of `owner`'s account: the blake2b-256 hash of the key, as the contract computes
    * it.
    */
  def addressOf(owner: PubKeyHash): ByteString = IntervalTree.addressOf(owner.hash)

  /** The enterprise address of `contract` on `network`, where the accounts sit. */
  def accountsAddress(network: Network, contract: Script.PlutusV3): Address =
    ShelleyAddress(
      network,
      ShelleyPaymentPart.Script(contract.scriptHash),
      ShelleyDelegationPart.Null
    )

  /** The balance of `account`, its inline datum, or [[smtt.offchain.SmttError.Inconsistent]]. */
  def balanceOf(account: Utxo): Either[SmttError, BigInt] =
    account.output.inlineDatum.flatMap(d => Try(d.to[BigInt]).toOption) match
      case Some(b) => Right(b)
      case None    => Left(SmttError.Inconsistent(s"${account.input} has no balance datum"))
