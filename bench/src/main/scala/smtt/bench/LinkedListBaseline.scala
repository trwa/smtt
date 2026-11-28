// Adapted from the linked list example of Scalus 1.5.0
// (scalus-examples/jvm/src/main/scala/scalus/examples/linkedlist/LinkedListValidator.scala),
// Copyright the Scalus authors, licensed under the Apache License 2.0. With the checks of the Aiken
// version of Anastasia Labs (Anastasia-Labs/aiken-design-patterns,
// lib/aiken-design-patterns/linked-list.ak, MIT): a nonce at init, an exact mint, one list element
// spent per insert.
package smtt.bench

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*
import scalus.patterns.LinkedList
import scalus.uplc.builtin.Builtins.appendByteString

/** The parameters of the baseline list.
  *
  * @param nonce
  *   the UTxO the `Init` transaction spends, so the list is created once under its policy
  * @param rootKey
  *   the asset name of the root token; it does not start with `prefix`
  * @param prefix
  *   the first bytes of every node token's asset name
  * @param prefixLen
  *   the length of `prefix`
  */
case class ListParams(nonce: TxOutRef, rootKey: ByteString, prefix: ByteString, prefixLen: BigInt)
    derives FromData,
      ToData

/** The redeemer of the baseline list, for its mint and its spends.
  *
  *   - `Init(rootOut)`: creates the empty list, the root is output `rootOut`.
  *   - `Insert(key, anchorOut, nodeOut)`: mints the node token of `key`; the one list element spent
  *     is the anchor, written back as output `anchorOut`; the new node is output `nodeOut`.
  *   - `Update(elementIn, elementOut)`: a spend that rewrites the data of one element.
  *   - `Structural`: a spend inside a transaction that mints under the policy.
  */
enum ListAction derives FromData, ToData:
  case Init(rootOut: BigInt)
  case Insert(key: ByteString, anchorOut: BigInt, nodeOut: BigInt)
  case Update(elementIn: BigInt, elementOut: BigInt)
  case Structural

/** An ordered linked list on Scalus's `LinkedList` helper, with the checks of the Aiken version:
  * the baseline. One script is the policy of the list tokens and the address of the elements.
  *
  * It covers what the workloads use (create, insert in order, rewrite an element's data); the
  * removal branches of the example are left out, since a registry of names used once never removes
  * one. As in the example, a data update needs no signature: an application adds its own.
  */
@Compile
object LinkedListBaseline extends DataParameterizedValidator:

  /** `Init` and `Insert`, each with an exact mint; the spend actions fail here. */
  override inline def mint(param: Data, redeemer: Data, policyId: PolicyId, tx: TxInfo): Unit =
    val p = param.to[ListParams]
    redeemer.to[ListAction] match
      case ListAction.Init(rootOut)                   => init(p, rootOut, policyId, tx)
      case ListAction.Insert(key, anchorOut, nodeOut) =>
        insert(p, key, anchorOut, nodeOut, policyId, tx)
      case _ => fail("List: not a mint action")

  /** An update rewrites the own element's data; any other spend needs a mint under the policy,
    * which then checks the whole transaction.
    */
  override inline def spend(
      param: Data,
      datum: Option[Data],
      redeemer: Data,
      tx: TxInfo,
      ownRef: TxOutRef
  ): Unit =
    val p = param.to[ListParams]
    val ownInput = tx.findInputOrFail(ownRef, "List: own input not found")
    val (policyId, _) = ownInput.resolved.value.withoutLovelace.toSortedMap
      .singleOrFail("List: own input holds no list token")
    redeemer.to[ListAction] match
      case ListAction.Update(elementIn, elementOut) =>
        require(tx.inputs.at(elementIn).outRef === ownRef, "List: update of another input")
        LinkedList.validateElementUpdate(
          elementIn,
          elementOut,
          ownRef,
          tx.inputs,
          tx.outputs,
          tx.mint,
          policyId,
          p.rootKey,
          p.prefix,
          p.prefixLen
        )
      case _ => LinkedList.requireListTokensMintedOrBurned(policyId, tx.mint)

  /** Spends the nonce and mints exactly the root token, to an empty root. */
  def init(p: ListParams, rootOut: BigInt, policyId: PolicyId, tx: TxInfo): Unit =
    val _ = tx.findInputOrFail(p.nonce, "List: nonce not spent")
    require(tx.mint.hasOnly(policyId, p.rootKey, 1), "List: wrong tokens minted")
    LinkedList.init(tx.outputs.at(rootOut), tx.mint, policyId, p.rootKey)

  /** Mints exactly the node token of `key`, with exactly one list element among all the inputs:
    * the anchor.
    */
  def insert(
      p: ListParams,
      key: ByteString,
      anchorOut: BigInt,
      nodeOut: BigInt,
      policyId: PolicyId,
      tx: TxInfo
  ): Unit =
    require(
      tx.mint.hasOnly(policyId, appendByteString(p.prefix, key), 1),
      "List: wrong tokens minted"
    )
    val anchor = tx.inputs.findUniqueOrFail(
      input => !input.resolved.value.tokens(policyId).isEmpty,
      "List: not exactly one list element spent"
    )
    LinkedList.insert(
      anchor,
      tx.outputs.at(anchorOut),
      tx.outputs.at(nodeOut),
      tx.mint,
      policyId,
      p.rootKey,
      p.prefix,
      p.prefixLen
    )
