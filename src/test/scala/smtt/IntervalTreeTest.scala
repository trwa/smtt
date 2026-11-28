package smtt

import java.util.concurrent.atomic.AtomicInteger

import scala.concurrent.{ExecutionContext, Future}

import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks
import scalus.cardano.ledger.*
import scalus.testing.kit.Party.Alice
import scalus.testing.kit.TestUtil.genesisHash
import scalus.uplc.builtin.ByteString
import scalus.utils.await
import smtt.TagFixture.{*, given}
import smtt.offchain.IntervalTree
import smtt.onchain.Names

class IntervalTreeTest extends AnyFunSuite, ScalaCheckPropertyChecks:
  import IntervalTreeTest.{*, given}

  test("addressOf is blake2b-256 of the key, all 32 bytes") {
    val empty = "0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8"
    assert(IntervalTree.addressOf(ByteString.empty).toHex == empty)
    assert(IntervalTree.addressOf(ByteString.fromString("alice")).size == 32)
  }

  test("findInterval finds the live interval of k, one fetch per level crossed") {
    forAll(genTreeAndK, minSuccessful(300)) { (tree, k) =>
      val fetches = AtomicInteger(0)
      val found = IntervalTree
        .findInterval(
          policy,
          k,
          lo =>
            fetches.incrementAndGet(); fetch(tree)(lo)
        )
        .await()
      val (lo, hi) =
        IntervalTree.boundsOf(policy, found).getOrElse(fail(s"${found.input} is not an interval"))
      assert(tree.contains((lo, hi)) && lo <= k && k <= hi)
      assert(fetches.get <= depth(lo, hi) + 1)
    }
  }

  test("findInterval fails when no interval has the lower boundary it computes") {
    val tree = Seq((BigInt(0), Names.MaxAddress / 2))
    val e = intercept[IntervalTree.BrokenTree](
      IntervalTree.findInterval(policy, Names.MaxAddress, fetch(tree)).await()
    )
    assert(e.getMessage.contains("no interval has the lower boundary"))
  }

  test("findInterval fails when the UTxO fetched is not the interval of that lower boundary") {
    val tree = Seq((BigInt(0), Names.MaxAddress))
    val shifted: BigInt => Future[Option[Utxo]] = _ => fetch(Seq((BigInt(1), Names.MaxAddress)))(1)
    val e = intercept[IntervalTree.BrokenTree](
      IntervalTree.findInterval(policy, BigInt(5), shifted).await()
    )
    assert(e.getMessage.contains("not [0, <= "))
    assert(
      IntervalTree.findInterval(policy, BigInt(5), fetch(tree)).await().output.value.coin.value > 0
    )
  }

  test("findInterval fails, without throwing, for an address outside the space") {
    val tree = Seq((BigInt(0), Names.MaxAddress))
    Seq(BigInt(-1), Names.MaxAddress + 1).foreach { k =>
      val future = IntervalTree.findInterval(policy, k, fetch(tree))
      val e = intercept[IllegalArgumentException](future.await())
      assert(e.getMessage.contains("Name: out of range"))
    }
  }

  test("boundsOf reads only a UTxO with exactly two boundary tokens of the policy") {
    val one = utxoOf(Map(boundaryName(0) -> 1L))
    val three = utxoOf(Map(boundaryName(0) -> 1L, boundaryName(5) -> 1L, boundaryName(9) -> 1L))
    val shortBeside =
      utxoOf(Map(boundaryName(0) -> 1L, AssetName(ByteString.fromHex("05" * 31)) -> 1L))
    val twice = utxoOf(Map(boundaryName(0) -> 2L, boundaryName(9) -> 1L))
    Seq(one, three, shortBeside, twice).foreach(u =>
      assert(IntervalTree.boundsOf(policy, u).isEmpty)
    )
    val good = utxoOf(Map(boundaryName(9) -> 1L, boundaryName(0) -> 1L))
    assert(IntervalTree.boundsOf(policy, good).contains((BigInt(0), BigInt(9))))
  }

object IntervalTreeTest:
  given ExecutionContext = ExecutionContext.parasitic

  /** Index of the family of the tests. */
  val policy: PolicyId = offchain(params(), noEval).indexId

  /** The boundary name of address `n`. */
  def boundaryName(n: BigInt): AssetName = AssetName(Names.boundaryName(n))

  /** A UTxO at Alice's address holding `tokens` of the policy. */
  def utxoOf(tokens: Map[AssetName, Long]): Utxo =
    Utxo(
      Input(genesisHash, 0),
      Output(Alice.address, Value.assets(Map(policy -> tokens), Coin.ada(2)))
    )

  /** The interval UTxO of `[lo, hi]`. */
  def intervalUtxo(lo: BigInt, hi: BigInt): Utxo =
    utxoOf(Map(boundaryName(lo) -> 1L, boundaryName(hi) -> 1L))

  /** The fetch by lower boundary over the intervals of `tree`. */
  def fetch(tree: Seq[(BigInt, BigInt)])(lo: BigInt): Future[Option[Utxo]] =
    Future.successful(tree.find(_._1 == lo).map((l, h) => intervalUtxo(l, h)))

  /** The number of midpoint splits from the root to `[lo, hi]`. */
  def depth(lo: BigInt, hi: BigInt): Int = Names.Width.toInt * 8 + 1 - (hi - lo + 1).bitLength

  /** A tree of midpoint splits: from the root, split up to 60 times an interval chosen by the
    * generated choices, often the leftmost or the narrowest so some branches go deep.
    */
  val genTree: Gen[Seq[(BigInt, BigInt)]] =
    Gen.listOfN(60, Gen.choose(0, 1_000_000)).map { choices =>
      choices.foldLeft(Vector((BigInt(0), Names.MaxAddress))) { (tree, choice) =>
        val divisible = tree.filter((lo, hi) => hi - lo >= 3).sortBy((lo, hi) => hi - lo)
        if divisible.isEmpty then tree
        else
          val pick = if choice % 2 == 0 then divisible.head else divisible(choice % divisible.size)
          val (lo, hi) = pick
          val m = (lo + hi) / 2
          tree.filterNot(_ == pick) ++ Seq((lo, m), (m + 1, hi))
      }
    }

  /** A tree and an address: half the time uniform over the space, half the time an edge, `0`,
    * `MaxAddress`, or `lo`, `hi`, `lo - 1` or `hi + 1` of a leaf of the tree, inside the space.
    */
  val genTreeAndK: Gen[(Seq[(BigInt, BigInt)], BigInt)] =
    for
      tree <- genTree
      leaf <- Gen.oneOf(tree)
      edge = Seq(BigInt(0), Names.MaxAddress, leaf._1, leaf._2, leaf._1 - 1, leaf._2 + 1)
        .filter(n => n >= 0 && n <= Names.MaxAddress)
      k <- Gen.oneOf(Gen.choose(BigInt(0), Names.MaxAddress), Gen.oneOf(edge))
    yield (tree, k)
