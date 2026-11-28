package smtt.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

/** The failure messages of the duties [[SmttApp]] carries out itself, chosen by the application
  * so that its refusals read as its own.
  *
  * @param certificate
  *   a certificate other than the registration of App's own stake credential
  * @param mint
  *   a withdrawal from App in a transaction that does not mint or burn exactly one tag of the
  *   family, quantity `1` or `-1`
  * @param chunkOutput
  *   an add whose new tag is not in exactly one output
  * @param chunkInput
  *   a burn whose tag is not in exactly one input
  * @param foreignToken
  *   an output at App's payment credential that holds a token of another policy than the family's
  * @param refused
  *   a hook of the application returned `false` in an add, a burn or the spend of a UTxO that is
  *   not a chunk
  * @param chunkNotKept
  *   a chunk spent without its tag burned did not come back to the same full address with the
  *   same tokens, and the application refused to let it leave or to update it; or a UTxO with
  *   several tags of the family was spent, which is never allowed
  * @param chunkTags
  *   an output at App's payment credential holds more than one tag of the family, in an add, a
  *   burn or the move of a chunk: Minter burns one tag per transaction, so such a UTxO could never
  *   be spent
  */
case class AppMessages(
    certificate: String,
    mint: String,
    chunkOutput: String,
    chunkInput: String,
    foreignToken: String,
    refused: String,
    chunkNotKept: String,
    chunkTags: String
)

/** The base of an App: it does the plumbing and the mandatory duties of App
  * (docs/writing-an-app.md), and leaves the application's rules to the hooks a subclass implements.
  *
  * An App is a `@Compile object` that extends `SmttApp[P]`, where `P` is the type of its
  * parameters, and is compiled with `PlutusV3.compile(App.validate)`. Every method of this class is
  * `inline`, so the Scalus plugin sees the whole validator expanded inside the object, and every
  * call to a hook is resolved there at compile time: there is no dynamic dispatch on-chain.
  *
  * What it does:
  *
  *   - `reward` (every add and burn): finds the one tag minted or burned under [[minter]], quantity
  *     `1` or `-1`; for an add, the one output that holds the new tag, then [[mayCreate]]; for a
  *     burn, the one input that holds it, then [[mayBurn]]; it refuses any output at App's payment
  *     credential that holds a token of another policy, so a parasitic family never adds into App,
  *     and any output there that holds more than one tag of the family.
  *   - `spend`: an input that holds one tag of the family whose tag the transaction burns has no
  *     other rule (the burn runs `reward`); an input whose tag is not burned must come back to one
  *     output at the same full address with the same tokens (any lovelace) and [[mayUpdate]], or
  *     go elsewhere if [[mayLeave]], but never to an output at App's payment credential that
  *     holds another tag of the family; an input with several tags is never spent (Minter burns
  *     one tag per transaction, so they could never all be burned); an input without a tag of the
  *     family is not a chunk, and [[maySpendOther]] decides.
  *   - `certify`: accepts only the registration (with its deposit) of App's stake credential.
  *   - every other purpose fails.
  *
  * The hooks are abstract `inline def`s, so the object writes `inline def` for each. A hook may
  * fail with its own message or return `false`, and then `SmttApp` fails with the matching
  * message of [[messages]]. The traits [[TagsStayAtApp]] and [[HoldsOnlyChunks]] give the usual
  * answers of [[mayLeave]] and [[maySpendOther]].
  *
  * Scalus constraints behind this shape: the class must not extend `DataParameterizedValidator`
  * (the plugin adds a failing body for every purpose the object itself does not define, which
  * clashes with the purposes defined here), and no hook may have a default body here (a non-inline
  * member of a base class is linked as a member of a module that does not exist; an inline one is
  * final and cannot be overridden). `P` is the type of App's parameters, decoded once per run by
  * [[decode]].
  */
abstract class SmttApp[P]:

  /** Decodes App's parameters, usually `params.to[P]`. */
  inline def decode(params: Data): P

  /** The policy id of the family's Minter, from App's parameters. */
  inline def minter(p: P): PolicyId

  /** The messages of the refusals `SmttApp` makes itself. */
  inline def messages: AppMessages

  /** Whether the add of `name` may happen: `chunk` is the one output that holds the new tag, at
    * App's payment credential (Minter checks it, not its staking part), `self` is App's script
    * credential, `redeemer` the redeemer of App's withdrawal.
    */
  inline def mayCreate(
      p: P,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean

  /** Whether the burn of `name` may happen: `chunk` is the input that holds the tag, `self` is
    * App's script credential, `redeemer` the redeemer of App's withdrawal.
    */
  inline def mayBurn(
      p: P,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean

  /** Whether the chunk `before` of `name` may become `after`, which is at the same full address
    * with the same tokens; its lovelace and its datum are the application's to check, so a
    * deposit and a withdrawal from a chunk both come here. `redeemer` is the redeemer of this
    * spend.
    */
  inline def mayUpdate(
      p: P,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean

  /** Whether the tag of `name` may leave App's full address, or change its tokens: `after` is the
    * one output that holds the tag. A change of lovelace alone is an update, never a leave. `false`
    * for most applications ([[TagsStayAtApp]]); `true` only where a tag is meant to travel (a
    * certificate given to its holder).
    */
  inline def mayLeave(
      p: P,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean

  /** Whether `utxo`, at App's address but without a tag of the family, may be spent: App's own
    * funds, or a payment anyone sent there. `false` for an App that holds only chunks
    * ([[HoldsOnlyChunks]]).
    */
  inline def maySpendOther(p: P, utxo: TxOut, redeemer: Data, tx: TxInfo): Boolean

  /** The script of App: decodes the context and runs the purpose. */
  inline def validate(param: Data)(scData: Data): Unit =
    val sc = scData.to[ScriptContext]
    sc.scriptInfo match
      case ScriptInfo.RewardingScript(credential) =>
        reward(decode(param), sc.redeemer, credential, sc.txInfo)
      case ScriptInfo.SpendingScript(txOutRef, _) =>
        spend(decode(param), sc.redeemer, sc.txInfo, txOutRef)
      case ScriptInfo.CertifyingScript(_, cert) => certify(cert)
      case _                                    => fail("SmttApp: purpose refused")

  /** The gate of every add and burn of the family. */
  inline def reward(p: P, redeemer: Data, self: Credential, tx: TxInfo): Unit =
    val policy = minter(p)
    tx.mint.tokens(policy).toList match
      case List.Cons(tag, List.Nil) =>
        if tag._2 === BigInt(1) then
          val chunk = tx.outputs.findUniqueOrFail(
            _.value.hasNft(policy, tag._1),
            messages.chunkOutput
          )
          require(mayCreate(p, self, tag._1, chunk, redeemer, tx), messages.refused)
        else if tag._2 === BigInt(-1) then
          val chunk = tx.inputs
            .findUniqueOrFail(_.resolved.value.hasNft(policy, tag._1), messages.chunkInput)
            .resolved
          require(mayBurn(p, self, tag._1, chunk, redeemer, tx), messages.refused)
        else fail(messages.mint)
      case _ => fail(messages.mint)
    require(SmttApps.holdsNoForeignToken(tx, self, policy), messages.foreignToken)
    require(SmttApps.oneTagPerOutput(tx, self, policy), messages.chunkTags)

  /** The spend of a UTxO at App's address. */
  inline def spend(p: P, redeemer: Data, tx: TxInfo, ownRef: TxOutRef): Unit =
    val policy = minter(p)
    val before = tx.findInputOrFail(ownRef).resolved
    before.value.tokens(policy).toList match
      case List.Nil             => require(maySpendOther(p, before, redeemer, tx), messages.refused)
      case List.Cons(tag, rest) =>
        if rest.isEmpty && tag._2 === BigInt(1) then
          if tx.mint.quantityOf(policy, tag._1) !== BigInt(-1) then
            val after = tx.outputs.findUniqueOrFail(
              _.value.hasNft(policy, tag._1),
              messages.chunkNotKept
            )
            val kept = after.address === before.address &&
              after.value.withoutLovelace === before.value.withoutLovelace
            if kept then
              require(mayUpdate(p, tag._1, before, after, redeemer, tx), messages.chunkNotKept)
            else
              require(
                (after.address.credential !== before.address.credential) ||
                  SmttApps.atMostOneTag(after.value, policy),
                messages.chunkTags
              )
              require(mayLeave(p, tag._1, before, after, redeemer, tx), messages.chunkNotKept)
        else fail(messages.chunkNotKept)

  /** Accepts the registration (with its deposit) of App's stake credential, nothing else: a script
    * runs only for a certificate of its own credential.
    */
  inline def certify(cert: TxCert): Unit =
    cert match
      case TxCert.RegStaking(_, Option.Some(_)) => ()
      case _                                    => fail(messages.certificate)

/** An App whose chunk tags never leave its full address: [[SmttApp.mayLeave]] is `false`. */
trait TagsStayAtApp[P] extends SmttApp[P]:

  /** Always `false`: a tag not burned comes back to App. */
  final override inline def mayLeave(
      p: P,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = false

/** An App that holds nothing but chunks: [[SmttApp.maySpendOther]] is `false`. */
trait HoldsOnlyChunks[P] extends SmttApp[P]:

  /** Always `false`: a UTxO without a tag of the family stays where it is. */
  final override inline def maySpendOther(p: P, utxo: TxOut, redeemer: Data, tx: TxInfo): Boolean =
    false

/** The compiled helpers of [[SmttApp]]: they call no hook, so they need no inlining. */
@Compile
object SmttApps:

  /** Whether every output at the payment credential `self` holds no token but lovelace and those
    * of `policy`.
    */
  def holdsNoForeignToken(tx: TxInfo, self: Credential, policy: PolicyId): Boolean =
    tx.outputs.forall { out =>
      (out.address.credential !== self) ||
      out.value.withoutLovelace.toSortedMap.toList.forall(_._1 === policy)
    }

  /** Whether every output at the payment credential `self` holds at most one token name of
    * `policy`.
    */
  def oneTagPerOutput(tx: TxInfo, self: Credential, policy: PolicyId): Boolean =
    tx.outputs.forall(out => (out.address.credential !== self) || atMostOneTag(out.value, policy))

  /** Whether `value` holds at most one token name of `policy`. */
  def atMostOneTag(value: Value, policy: PolicyId): Boolean =
    value.tokens(policy).toList match
      case List.Cons(_, rest) => rest.isEmpty
      case List.Nil           => true
