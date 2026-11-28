package smtt.example.accounts.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*
import scalus.uplc.builtin.Builtins.blake2b_256
import scalus.uplc.builtin.Data.toData
import smtt.onchain.{AppMessages, HoldsOnlyChunks, Names, SmttApp, TagsStayAtApp}

/** The accounts contract: the App of a `Tombstone` tag family that keeps one
  * account per owner, a distributed map from keys to balances.
  *
  * The account of an owner is the chunk at the address of the hash of the owner's key, at the
  * contract's enterprise address, with its balance in lovelace as the inline datum; its lovelace
  * is the balance plus the min-ADA paid at the open. Opening and closing an account go through
  * the family (an add, a burn) and the contract's withdrawal. A deposit or a withdrawal spends the
  * account alone and runs only the spend purpose: it touches no UTxO another owner needs, so the
  * accounts of two owners are updated in parallel. Only the owner's signature moves an account.
  *
  * The family must be `Tombstone`: a closed account's address stays in its pool, so the owner
  * never opens a second account under the same key.
  *
  * It is written on [[smtt.onchain.SmttApp]], which finds the tag added or burned, refuses foreign
  * tokens at the contract's payment credential, never lets an account's tag leave
  * ([[smtt.onchain.TagsStayAtApp]]), refuses to spend a UTxO without a tag
  * ([[smtt.onchain.HoldsOnlyChunks]]) and accepts only the contract's own registration. A deposit
  * and a withdrawal both keep the account at the same full address with the same tokens, so both
  * are updates ([[mayUpdate]]).
  */
@Compile
object AccountsValidator
    extends SmttApp[AccountsParams],
      TagsStayAtApp[AccountsParams],
      HoldsOnlyChunks[AccountsParams]:

  /** Reads the parameters of the contract. */
  inline def decode(params: Data): AccountsParams = params.to[AccountsParams]

  /** The family whose tags mark the accounts. */
  inline def minter(p: AccountsParams): PolicyId = p.minter

  /** The contract's words for the refusals [[smtt.onchain.SmttApp]] makes. */
  inline def messages: AppMessages = AppMessages(
    certificate = "Accounts: certificate refused",
    mint = "Accounts: wrong tag minted",
    chunkOutput = "Accounts: wrong account",
    chunkInput = "Accounts: wrong tag burned",
    foreignToken = "Accounts: foreign token at the contract",
    refused = "Accounts: not an account",
    chunkNotKept = "Accounts: account not kept",
    chunkTags = "Accounts: account holds several tags"
  )

  /** An add is an open: see [[opens]]. A `Close` or an `Update` redeemer does not authorize it.
    * The amount withdrawn is not read: anyone can make the reward balance more than zero.
    */
  inline def mayCreate(
      p: AccountsParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[AccountsRedeemer] match
      case AccountsRedeemer.Open(owner) =>
        opens(p, Address(self, Option.None), owner, name, chunk, tx)
        true
      case AccountsRedeemer.Close(_)  => fail("Accounts: wrong tag burned")
      case AccountsRedeemer.Update(_) => fail("Accounts: updates take no withdrawal")

  /** A burn is a close: see [[closes]]. An `Open` or an `Update` redeemer does not authorize it. */
  inline def mayBurn(
      p: AccountsParams,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean =
    redeemer.to[AccountsRedeemer] match
      case AccountsRedeemer.Close(owner) =>
        closes(self, owner, name, tx)
        true
      case AccountsRedeemer.Open(_)   => fail("Accounts: wrong tag minted")
      case AccountsRedeemer.Update(_) => fail("Accounts: updates take no withdrawal")

  /** A deposit or a withdrawal: see [[updates]]. */
  inline def mayUpdate(
      p: AccountsParams,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = updates(name, before, after, redeemer, tx)

  /** The address of `owner`'s account: the blake2b-256 hash of the key, 32 bytes. A helper, not
    * private: an inline handler cannot reach a private member once compiled.
    */
  def addressOf(owner: PubKeyHash): ByteString = blake2b_256(owner.hash)

  /** The owner every redeemer names. */
  def ownerOf(r: AccountsRedeemer): PubKeyHash = r match
    case AccountsRedeemer.Open(owner)   => owner
    case AccountsRedeemer.Update(owner) => owner
    case AccountsRedeemer.Close(owner)  => owner

  /** The open of `owner`'s account, whose new tag is `name` in `chunk`: the tag is the one of
    * `owner`'s address, the owner signs, the account sits at `own` with balance zero, no reference
    * script, lovelace and its tag only, and nothing at the contract is lovelace alone.
    */
  def opens(
      p: AccountsParams,
      own: Address,
      owner: PubKeyHash,
      name: ByteString,
      chunk: TxOut,
      tx: TxInfo
  ): Unit =
    require(name === Names.chunkName(addressOf(owner)), "Accounts: wrong tag minted")
    require(tx.isSignedBy(owner), "Accounts: owner did not sign")
    require(
      chunk.address === own &&
        chunk.datum === OutputDatum.OutputDatum(BigInt(0).toData) &&
        chunk.referenceScript.isEmpty &&
        chunk.value.withoutLovelace === Value(p.minter, name, BigInt(1)),
      "Accounts: wrong account"
    )
    require(onlyAccountsAt(tx, own.credential), "Accounts: foreign output at the contract")

  /** The close of `owner`'s account, whose burned tag is `name`: the tag is the one of `owner`'s
    * address, the owner signs, and nothing at the contract is lovelace alone.
    */
  def closes(
      self: Credential,
      owner: PubKeyHash,
      name: ByteString,
      tx: TxInfo
  ): Unit =
    require(name === Names.chunkName(addressOf(owner)), "Accounts: wrong tag burned")
    require(tx.isSignedBy(owner), "Accounts: owner did not sign")
    require(onlyAccountsAt(tx, self), "Accounts: foreign output at the contract")

  /** The update of the account `before`, whose tag is `name`, into `after`, the one output that
    * holds the tag: the account is the one of the owner the redeemer names, the owner signs, and
    * `after` is at the same full address, with the same tokens and no reference script, and its
    * inline balance is not negative and moves exactly as its lovelace does.
    */
  def updates(name: ByteString, before: TxOut, after: TxOut, redeemer: Data, tx: TxInfo): Boolean =
    val owner = ownerOf(redeemer.to[AccountsRedeemer])
    require(name === Names.chunkName(addressOf(owner)), "Accounts: not the owner's account")
    require(tx.isSignedBy(owner), "Accounts: owner did not sign")
    require(
      after.address === before.address &&
        after.referenceScript.isEmpty &&
        after.value.withoutLovelace === before.value.withoutLovelace,
      "Accounts: account not kept"
    )
    val balance = after.datum.inlineOrFail[BigInt]("Accounts: wrong balance")
    val old = before.datum.inlineOrFail[BigInt]("Accounts: wrong balance")
    require(balance >= BigInt(0), "Accounts: negative balance")
    require(
      after.value.getLovelace - before.value.getLovelace === balance - old,
      "Accounts: balance does not match its lovelace"
    )
    true

  /** Whether every output at the payment credential `self` holds a token besides its lovelace:
    * the base class refuses a token of another policy than the family's there, and this refuses
    * lovelace alone, which nobody could spend.
    */
  def onlyAccountsAt(tx: TxInfo, self: Credential): Boolean =
    tx.outputs.forall(out => (out.address.credential !== self) || out.value.withoutLovelace.nonZero)
