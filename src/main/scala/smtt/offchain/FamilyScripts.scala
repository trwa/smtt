package smtt.offchain

import scalus.cardano.address.{
  Address,
  ShelleyAddress,
  ShelleyDelegationPart,
  ShelleyPaymentPart,
  StakeAddress,
  StakePayload
}
import scalus.cardano.ledger.*
import scalus.uplc.PlutusV3
import scalus.uplc.builtin.Data
import scalus.uplc.builtin.Data.toData
import smtt.onchain.*

/** The scripts, policy ids and addresses of one tag family, fixed by its [[params]]: what
  * [[SmttOffchain]] builds its transactions on.
  */
trait FamilyScripts:
  /** The network and its protocol parameters. */
  def env: CardanoInfo

  /** The parameters of Index, which fix both policy ids. */
  def params: IndexParams

  /** Index before its parameters. */
  def indexCompiled: PlutusV3[Data => Data => Unit]

  /** Minter before its parameters. */
  def minterCompiled: PlutusV3[Data => Data => Unit]

  /** The family's Index: the policy of the boundaries and the interval address. */
  val indexScript: Script.PlutusV3 = indexCompiled(params.toData).script

  /** The policy id of Index, the hash of [[indexScript]]. */
  val indexId: PolicyId = indexScript.scriptHash

  /** The parameters of Minter: Index's policy id and the rules of [[params]]. */
  val minterParams: MinterParams = MinterParams(indexId, params.rules)

  /** The family's Minter, the policy of its tags. */
  val minterScript: Script.PlutusV3 = minterCompiled(minterParams.toData).script

  /** The policy id of the family, the hash of [[minterScript]]: the policy of its tags, the one App
    * is parameterized by and every interval datum names.
    */
  val policyId: PolicyId = minterScript.scriptHash

  /** The interval address with the staking part `stake`: the payment part is [[indexScript]]. */
  def intervalAddress(stake: Option[StakePayload]): Address =
    val delegation = stake match
      case Some(StakePayload.Stake(h))  => ShelleyDelegationPart.Key(h)
      case Some(StakePayload.Script(h)) => ShelleyDelegationPart.Script(h)
      case None                         => ShelleyDelegationPart.Null
    ShelleyAddress(env.network, ShelleyPaymentPart.Script(indexId), delegation)

  /** The seed of the family as a ledger input. */
  def seedInput: TransactionInput =
    TransactionInput(TransactionHash.fromByteString(params.seed.id.hash), params.seed.idx.toInt)

  /** The two root boundaries, one each, names of Index. */
  def rootTokens: Map[AssetName, Long] = Map(
    AssetName(Names.boundaryName(BigInt(0))) -> 1L,
    AssetName(Names.boundaryName(Names.MaxAddress)) -> 1L
  )

  /** The stake address of `app`, whose reward purpose authorizes every add and burn. */
  def appAccount(app: Script.PlutusV3): StakeAddress =
    StakeAddress(env.network, StakePayload.Script(app.scriptHash))
