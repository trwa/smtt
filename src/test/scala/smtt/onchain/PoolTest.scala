package smtt.onchain

import org.scalacheck.Gen
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks
import scalus.cardano.onchain.plutus.prelude.List as PList
import scalus.uplc.builtin.ByteString

class PoolTest extends AnyFunSuite, ScalaCheckPropertyChecks:

  private val genKey: Gen[ByteString] =
    Gen.listOfN(32, Gen.choose(0, 255)).map(bs => ByteString.fromArray(bs.map(_.toByte).toArray))

  private def ord(a: ByteString, b: ByteString): Boolean = BigInt(1, a.bytes) < BigInt(1, b.bytes)

  private val genPool: Gen[Vector[ByteString]] =
    Gen.listOf(genKey).map(_.distinct.sortWith(ord).toVector)

  private def toPList(v: Seq[ByteString]): PList[ByteString] = PList.from(v)
  private def toSeq(l: PList[ByteString]): Vector[ByteString] = l.toScalaList.toVector

  /** Whether `pool` is strictly ascending, so it holds no duplicate. */
  private def strictlyAscending(pool: Seq[ByteString]): Boolean =
    pool.zip(pool.drop(1)).forall(ord)

  test("insert keeps strict order and adds exactly one element") {
    forAll(genPool, genKey) { (pool, k) =>
      whenever(!pool.contains(k)) {
        val out = Pool.insert(k, toPList(pool))
        assert(strictlyAscending(toSeq(out)))
        assert(toSeq(out) == (pool :+ k).sortWith(ord))
      }
    }
  }

  test("remove takes out exactly the element given and keeps strict order (property)") {
    val genPoolAndMember = genPool.suchThat(_.nonEmpty).flatMap(p => Gen.oneOf(p).map(m => (p, m)))
    forAll(genPoolAndMember) { (pool, k) =>
      val out = Pool.remove(k, toPList(pool))
      assert(strictlyAscending(toSeq(out)))
      assert(toSeq(out) == pool.filterNot(_ == k))
    }
  }

  test("partition halves concatenate back and respect the bound") {
    forAll(genPool, genKey) { (pool, m) =>
      val (l, r) = Pool.partition(m, toPList(pool))
      assert(toSeq(l) ++ toSeq(r) == pool)
      assert(toSeq(l).forall(e => !ord(m, e)))
      assert(toSeq(r).forall(e => ord(m, e)))
    }
  }

  test("partition puts an element equal to m on the left (property)") {
    val genPoolAndMember = genPool.suchThat(_.nonEmpty).flatMap(p => Gen.oneOf(p).map(m => (p, m)))
    forAll(genPoolAndMember) { (pool, m) =>
      val (l, r) = Pool.partition(m, toPList(pool))
      assert(toSeq(l).contains(m) && !toSeq(r).contains(m))
      assert(toSeq(l) ++ toSeq(r) == pool)
    }
  }

  test("partition with m equal to the first element of [a, b]") {
    val a = ByteString.fromHex("00" * 30 + "01")
    val b = ByteString.fromHex("00" * 30 + "02")
    val (l, r) = Pool.partition(a, toPList(Seq(a, b)))
    assert(toSeq(l) == Vector(a) && toSeq(r) == Vector(b))
  }

  test("insert below the smallest and above the largest element") {
    val a = ByteString.fromHex("00" * 30 + "05")
    val b = ByteString.fromHex("00" * 30 + "09")
    val lo = ByteString.fromHex("00" * 30 + "01")
    val hi = ByteString.fromHex("00" * 30 + "ff")
    assert(toSeq(Pool.insert(lo, toPList(Seq(a, b)))) == Vector(lo, a, b))
    assert(toSeq(Pool.insert(hi, toPList(Seq(a, b)))) == Vector(a, b, hi))
    assert(toSeq(Pool.insert(a, PList.empty[ByteString])) == Vector(a))
  }
