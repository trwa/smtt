package smtt.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*

/** The smallest application on [[SmttApp]], for the tests of the base class: its parameter is the
  * family's policy, and each hook answers `true` exactly when the redeemer it sees is the integer
  * of that hook, so a test reaches every refusal and every path of the base class by its choice
  * of redeemers.
  */
@Compile
object TestApp extends SmttApp[PolicyId]:

  /** The redeemer that lets [[mayCreate]] and [[mayBurn]] answer `true`. */
  inline def Mint: BigInt = BigInt(1)

  /** The spend redeemer that lets [[mayUpdate]] answer `true`. */
  inline def Update: BigInt = BigInt(2)

  /** The spend redeemer that lets [[mayLeave]] answer `true`. */
  inline def Leave: BigInt = BigInt(3)

  /** The spend redeemer that lets [[maySpendOther]] answer `true`. */
  inline def Other: BigInt = BigInt(4)

  inline def decode(params: Data): PolicyId = params.to[PolicyId]

  inline def minter(p: PolicyId): PolicyId = p

  inline def messages: AppMessages = AppMessages(
    certificate = "App: certificate refused",
    mint = "App: wrong tag minted",
    chunkOutput = "App: wrong chunk output",
    chunkInput = "App: wrong chunk input",
    foreignToken = "App: foreign token at the app",
    refused = "App: refused",
    chunkNotKept = "App: chunk not kept",
    chunkTags = "App: chunk holds several tags"
  )

  inline def mayCreate(
      p: PolicyId,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = redeemer.to[BigInt] === Mint

  inline def mayBurn(
      p: PolicyId,
      self: Credential,
      name: ByteString,
      chunk: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = redeemer.to[BigInt] === Mint

  inline def mayUpdate(
      p: PolicyId,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = redeemer.to[BigInt] === Update

  inline def mayLeave(
      p: PolicyId,
      name: ByteString,
      before: TxOut,
      after: TxOut,
      redeemer: Data,
      tx: TxInfo
  ): Boolean = redeemer.to[BigInt] === Leave

  inline def maySpendOther(p: PolicyId, utxo: TxOut, redeemer: Data, tx: TxInfo): Boolean =
    redeemer.to[BigInt] === Other
