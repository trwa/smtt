package smtt.offchain

import scalus.cardano.address.{
  Address,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart,
  StakePayload
}
import scalus.cardano.ledger.*
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.cardano.txbuilder.{TransactionSigner, TxBuilder}
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data.toData
import scalus.uplc.builtin.{ByteString, Data}
import smtt.onchain.*
import smtt.{IndexContract, MinterContract}

/** The transactions of one tag family: its Index, from [[params]], and its
  * Minter, applied to Index's policy id, threshold and burn mode.
  *
  * It builds on any family without verifying it: use [[SmttClient]], which verifies it first.
  *
  * @param env
  *   the network and its protocol parameters
  * @param evaluator
  *   the script evaluator the builder costs the scripts with
  * @param params
  *   the parameters of Index, which fix both policy ids
  * @param indexCompiled
  *   Index before its parameters; the tests pass one with error traces
  * @param minterCompiled
  *   Minter before its parameters; the tests pass one with error traces
  * @param scriptRefs
  *   UTxOs that carry Index, Minter or an app as a reference script, by script hash: a transaction
  *   reads such a script from its UTxO instead of carrying it, which makes it smaller
  */
case class SmttOffchain(
    env: CardanoInfo,
    evaluator: PlutusScriptEvaluator,
    params: IndexParams,
    indexCompiled: PlutusV3[Data => Data => Unit] = IndexContract.compiled,
    minterCompiled: PlutusV3[Data => Data => Unit] = MinterContract.compiled,
    scriptRefs: Map[ScriptHash, Utxo] = Map.empty
) extends FamilyScripts:
  private val steps = ScriptSteps(scriptRefs)

  /** The `Init` transaction: spends the seed, mints the two root boundaries to one interval at
    * [[intervalAddress]] with an empty pool and `app`'s hash, and registers the stake
    * credential of `app`, which its certify purpose witnesses, unless `registered`.
    *
    * @param utxos
    *   the sponsor's UTxOs, the seed among them
    * @param app
    *   App, the application contract every chunk tag of the family is born in
    * @param intervalStake
    *   the staking part of the interval address, fixed from now on
    * @param registered
    *   whether anyone registered [[appAccount]] already: [[SmttClient.create]] reads it
    * @throws IllegalArgumentException
    *   when the threshold is below 4 or above [[SmttOffchain.maxThreshold]], the seed is not
    *   among `utxos`, or no other UTxO of the sponsor is left for the collateral
    */
  def create(
      utxos: Utxos,
      app: Script.PlutusV3,
      intervalStake: Option[StakePayload],
      sponsor: Address,
      signer: TransactionSigner,
      registered: Boolean = false
  ): Transaction =
    require(params.rules.threshold >= 4, "Init: threshold below 4")
    require(
      params.rules.threshold <= SmttOffchain.maxThreshold,
      s"Init: threshold above maxThreshold (${SmttOffchain.maxThreshold})"
    )
    require(
      Outputs.collateralBesides(seedInput, utxos, sponsor),
      "create: no UTxO for collateral besides the seed"
    )
    val init = initSteps(utxos, app, intervalAddress(intervalStake))
    val witness = steps.witness(app, ().toData)
    (if registered then init else init.registerStake(appAccount(app), witness))
      .complete(utxos, sponsor)
      .sign(signer)
      .transaction

  /** The `Add` transaction of the raw 32 byte name `k`: spends `interval` under Index, mints the
    * tag of `k` under Minter to `app` with `chunkDatum`, writes the interval back with `k` in its
    * pool and its lovelace topped up to the new min-ADA, and withdraws `appRewards` from `app`'s
    * stake credential with `appRedeemer`, so App runs and decides; the withdrawal goes to the
    * sponsor's change, and App's rule must not want it to be zero. The sponsor's key, when its
    * address has one, and `requiredSigners` are the required signers: Plutus V3 shows a validator
    * only those, so an App that wants another key's signature names it in `requiredSigners`, and
    * `signer` must hold it.
    *
    * The tag checks only the chunk's payment credential, and this builder writes the chunk at App's
    * enterprise address; another sponsor may give it a staking part of their own (a pointer too)
    * and stake its min-ADA. An App that cares requires the staking part it wants on the chunk
    * output.
    *
    * @param utxos
    *   the sponsor's UTxOs, which pay the fee and any top-up
    * @param interval
    *   the interval UTxO whose range holds `k`
    * @param k
    *   the name, 32 bytes
    * @param app
    *   App, named in the interval datum
    * @param chunkDatum
    *   the inline datum of the new chunk at App
    * @param appRedeemer
    *   the redeemer of App's withdrawal
    * @param requiredSigners
    *   the keys App wants to see besides the sponsor's
    * @param extra
    *   more steps of the caller, applied before balancing: what App wants besides the add itself
    * @param appRewards
    *   the whole reward balance of [[appAccount]], the only amount the ledger withdraws
    * @throws IllegalArgumentException
    *   when `k` is not 32 bytes, or `interval` holds no inline interval datum
    */
  def add(
      utxos: Utxos,
      interval: Utxo,
      k: ByteString,
      app: Script.PlutusV3,
      chunkDatum: Data,
      appRedeemer: Data,
      sponsor: Address,
      signer: TransactionSigner,
      requiredSigners: Set[AddrKeyHash] = Set.empty,
      extra: TxBuilder => TxBuilder = identity,
      appRewards: Coin = Coin.zero
  ): Transaction =
    require(k.size == Names.Width.toInt, "Name: wrong length")
    val name = AssetName(Names.chunkName(k))
    val old = Outputs.datumOf(interval)
    val datum = IntervalDatum(Pool.insert(k, old.names), old.app, old.minter).toData
    val written = Outputs.rewritten(interval, datum, env, lower = false)
    val chunkAddress = ShelleyAddress(
      env.network,
      ShelleyPaymentPart.Script(app.scriptHash),
      ShelleyDelegationPart.Null
    )
    def redeemer(tx: Transaction): Data =
      val inputIndex = tx.body.value.inputs.toSeq.indexOf(interval.input)
      require(inputIndex >= 0, s"add: ${interval.input} is not an input")
      val intervalOut = intervalIndex(tx, interval.output.address, None)
      val chunkOut = Outputs.holderIndex(tx, policyId, chunkAddress, Some(name))
      MinterAction.Add(k, BigInt(inputIndex), BigInt(intervalOut), BigInt(chunkOut)).toData
    val referenced =
      steps.referencing(TxBuilder(env, evaluator), indexScript, minterScript, app)
    val built = steps
      .mint(
        steps.spend(referenced, interval, _ => ().toData, indexScript),
        minterScript,
        Map(name -> 1L),
        redeemer
      )
      .output(written)
      .payTo(chunkAddress, Value.asset(policyId, name, 1L), chunkDatum)
      .withdrawRewards(
        appAccount(app),
        appRewards,
        steps.witness(app, appRedeemer)
      )
    signedBy(extra(built), sponsor, requiredSigners)
      .complete(utxos, sponsor)
      .sign(signer)
      .transaction

  /** The `Split` transaction of the full `interval` `[lo, hi]`: spends it, mints under Index the
    * boundaries
    * `m` and `m + 1` with `m = (lo + hi) / 2`, and writes the halves `[lo, m]` and `[m + 1, hi]`
    * at its address with its pool partitioned at `m`. The right half gets its min-ADA and the left
    * half the rest of the input's lovelace, or its own min-ADA when that is more. Anyone may split
    * a full interval, so only the sponsor signs.
    *
    * @param utxos
    *   the sponsor's UTxOs, which pay the fee and any top-up
    * @param interval
    *   the interval UTxO to split, its pool full
    * @throws IllegalArgumentException
    *   when `interval` does not hold exactly two boundary tokens of Index, holds no inline
    *   interval datum, or its pool is not full
    */
  def split(
      utxos: Utxos,
      interval: Utxo,
      sponsor: Address,
      signer: TransactionSigner
  ): Transaction =
    val names = interval.output.value.assets.assets.get(indexId).toSeq.flatMap(_.keys).map(_.bytes)
    require(
      names.size == 2 && names.forall(Names.isName),
      s"split: ${interval.input} is not an interval: it must hold exactly two boundary tokens"
    )
    val old = Outputs.datumOf(interval)
    require(old.names.length == params.rules.threshold, "Split: pool not full")
    val (lo, hi) = names.map(n => BigInt(1, n.bytes)).sorted match
      case Seq(lo, hi) => (lo, hi)
      case other => throw IllegalArgumentException(s"split: ${other.size} boundaries, not two")
    val m = (lo + hi) / 2
    val address = interval.output.address
    val (left, right) = Outputs.halves(interval, indexId, lo, m, hi, env)
    def redeemer(tx: Transaction): Data =
      val inputIndex = tx.body.value.inputs.toSeq.indexOf(interval.input)
      require(inputIndex >= 0, s"split: ${interval.input} is not an input")
      IndexAction
        .Split(
          BigInt(inputIndex),
          BigInt(intervalIndex(tx, address, Some(boundary(lo)))),
          BigInt(intervalIndex(tx, address, Some(boundary(hi))))
        )
        .toData
    val referenced = steps.referencing(TxBuilder(env, evaluator), indexScript)
    val spent = steps.spend(referenced, interval, _ => ().toData, indexScript)
    steps
      .mint(spent, indexScript, Map(boundary(m) -> 1L, boundary(m + 1) -> 1L), redeemer)
      .output(left)
      .output(right)
      .complete(utxos, sponsor)
      .sign(signer)
      .transaction

  /** The `Burn` transaction of the tag `chunk` holds: spends `chunk` from `app` with
    * `appRedeemer`, burns the tag under Minter and withdraws `appRewards` (as in [[add]]) from
    * `app`'s stake credential with the same redeemer, so the app that holds the tag
    * authorizes the burn. The chunk's lovelace goes to `payee` in an output of its own, or to
    * `sponsor` with the change when there is no payee. The sponsor's key, when its address has
    * one, and `requiredSigners` are the required signers. In a [[smtt.onchain.Burn.Recycle]]
    * family it also spends `interval` under Index and writes it back without `k` in its pool, its
    * lovelace lowered to the new min-ADA; the difference goes to the sponsor's change.
    *
    * @param utxos
    *   the sponsor's UTxOs, which pay the fee
    * @param chunk
    *   the UTxO at `app` that holds the chunk tag
    * @param app
    *   the app the chunk lives in
    * @param appRedeemer
    *   the redeemer of the app's spend and of its withdrawal
    * @param payee
    *   who receives the chunk's lovelace, when not the sponsor
    * @param requiredSigners
    *   the keys the app wants to see besides the sponsor's
    * @param extra
    *   more steps of the caller, applied before balancing: what the app wants besides the
    *   burn itself
    * @param appRewards
    *   the whole reward balance of [[appAccount]], the only amount the ledger withdraws
    * @param interval
    *   the interval UTxO whose range holds the address of the tag: given exactly in a
    *   [[smtt.onchain.Burn.Recycle]] family
    * @throws IllegalArgumentException
    *   when `chunk` holds anything but one tag of Minter, or `interval` is not given
    *   exactly in a [[smtt.onchain.Burn.Recycle]] family
    */
  def burn(
      utxos: Utxos,
      chunk: Utxo,
      app: Script.PlutusV3,
      appRedeemer: Data,
      sponsor: Address,
      signer: TransactionSigner,
      payee: Option[Address] = None,
      requiredSigners: Set[AddrKeyHash] = Set.empty,
      extra: TxBuilder => TxBuilder = identity,
      appRewards: Coin = Coin.zero,
      interval: Option[Utxo] = None
  ): Transaction =
    require(
      interval.isDefined == (params.rules.burn == Burn.Recycle),
      s"burn: the interval is given exactly in a Recycle family, this one is ${params.rules.burn}"
    )
    val tokens = chunk.output.value.assets.assets.get(policyId).toSeq.flatMap(_.toSeq)
    require(
      tokens.size == 1 && tokens.forall((n, q) => q == 1L && Names.isName(n.bytes)),
      s"burn: ${chunk.input} must hold exactly one tag of the policy"
    )
    val name = tokens.head._1
    val k = name.bytes
    def redeemer(tx: Transaction): Data =
      val inputs = tx.body.value.inputs.toSeq
      val index = inputs.indexOf(chunk.input)
      require(index >= 0, s"burn: ${chunk.input} is not an input")
      val (intervalIn, intervalOut) = interval.fold((0, 0)) { u =>
        (inputs.indexOf(u.input), intervalIndex(tx, u.output.address, None))
      }
      MinterAction.Burn(k, BigInt(index), BigInt(intervalIn), BigInt(intervalOut)).toData
    val scripts = Seq(minterScript, app) ++ interval.map(_ => indexScript)
    val referenced = steps.referencing(TxBuilder(env, evaluator), scripts*)
    val chunkSpent = steps.spend(referenced, chunk, _ => appRedeemer, app)
    val spent = interval.fold(chunkSpent) { u =>
      steps.spend(chunkSpent, u, _ => ().toData, indexScript).output(Outputs.recycled(u, k, env))
    }
    val built = steps
      .mint(spent, minterScript, Map(name -> -1L), redeemer)
      .withdrawRewards(
        appAccount(app),
        appRewards,
        steps.witness(app, appRedeemer)
      )
    val paid = payee.fold(built)(to => built.payTo(to, Value(chunk.output.value.coin)))
    signedBy(extra(paid), sponsor, requiredSigners)
      .complete(utxos, sponsor)
      .sign(signer)
      .transaction

  /** `steps` with the sponsor's key, when it has one, and `others` as required signers. */
  private def signedBy(steps: TxBuilder, sponsor: Address, others: Set[AddrKeyHash]): TxBuilder =
    steps.requireSignatures(others ++ Outputs.sponsorKey(sponsor))

  /** The asset name of the boundary at address `n`. */
  private def boundary(n: BigInt): AssetName = AssetName(Names.boundaryName(n))

  /** The steps of `Init` before balancing and the registration: the seed, the mint under Index, the
    * interval, whose datum names App and Minter.
    */
  private def initSteps(utxos: Utxos, app: Script.PlutusV3, address: Address): TxBuilder =
    val seed = utxos
      .get(seedInput)
      .getOrElse(throw IllegalArgumentException(s"create: seed $seedInput not among the utxos"))
    def redeemer(tx: Transaction): Data =
      IndexAction.Init(BigInt(intervalIndex(tx, address, None))).toData
    val referenced = steps.referencing(TxBuilder(env, evaluator), indexScript, app)
    steps
      .mint(referenced.spend(Utxo(seedInput, seed)), indexScript, rootTokens, redeemer)
      .payTo(
        address,
        Value.assets(Map(indexId -> rootTokens)),
        IntervalDatum(OnchainList.Nil, app.scriptHash, policyId)
      )

  /** The index of the output at `address` that holds the boundary `name` of Index, or any. */
  private def intervalIndex(tx: Transaction, address: Address, name: Option[AssetName]): Int =
    Outputs.holderIndex(tx, indexId, address, name)

/** The limits every family shares. */
object SmttOffchain:
  /** The largest threshold `create` accepts: every full pool must still take its last add and
    * then split.
    *
    * Measured with the protocol parameters of Scalus 1.5.0's `CardanoInfo.mainnet` (max
    * transaction size 16384 bytes, max execution units 16,500,000 memory and 10,000,000,000
    * steps) on the release scripts (Index 2300 bytes, Minter 1880, attached as witnesses), a full
    * root with names spread over the space and a sponsor paying from one UTxO. The size binds
    * everywhere:
    *
    *   - the full-pool split, which carries Index alone, fits up to 387 (16356 bytes; 388 gives
    *     16390), at 4,194,803 memory and 1,209,410,363 steps;
    *   - the add that fills a pool carries Index, Minter and App, and fits only up to 299 with the
    *     example App (272 with its traced build): a family of a higher threshold could get an
    *     interval stuck, its last add never fitting while a split needs a full pool;
    *   - a `Recycle` burn of a name in a full pool fits up to 303 with the example App (276
    *     traced).
    *
    * 256 leaves about 1.4 KB on the add (14909 bytes), 1.6 KB on a `Recycle` burn (14769) and
    * 4.4 KB on the split (11902) with the example App, for extra inputs and a larger App; reference
    * scripts free the bytes of Index and Minter.
    */
  val maxThreshold: BigInt = BigInt(256)
