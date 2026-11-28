package smtt

import java.util.concurrent.atomic.AtomicInteger

import org.scalacheck.{Gen, Shrink}
import org.scalatest.Assertions.fail
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks
import scalus.cardano.address.{ShelleyAddress, ShelleyPaymentPart}
import scalus.cardano.ledger.*
import scalus.cardano.node.Emulator
import scalus.uplc.builtin.ByteString
import scalus.uplc.builtin.Data.toData
import scalus.utils.await
import smtt.ClientTest.{auth, chunkDatum, clientSetup, intervalsOf}
import smtt.TagFixture.*
import smtt.offchain.{IntervalTree, SmttClient, SmttError, SmttOffchain}
import smtt.onchain.{Burn, IntervalDatum, Names}

class InvariantTest extends AnyFunSuite, ScalaCheckPropertyChecks:
  import InvariantTest.*

  Seq(Burn.Disabled, Burn.Tombstone, Burn.Recycle).foreach { mode =>
    test(s"random adds and burns keep the four invariants after every step, in a $mode family") {
      val deepRuns = AtomicInteger(0)
      val splitBurns = AtomicInteger(0)
      val mintedAgain = AtomicInteger(0)
      forAll(genOps, minSuccessful(20)) { ops =>
        val (provider, o, client) = clientSetup(burn = mode)
        checkInvariants(provider, o, Model(mode))
        val (last, deep, burnedInSplit) = ops.foldLeft((Model(mode), false, false)) {
          case ((model, deep, burnedInSplit), op) =>
            val next = model.run(client, op)
            checkInvariants(provider, o, next)
            val intervals = intervalsOf(provider, o).size
            val burned = next.burns > model.burns
            (next, deep || intervals >= 3, burnedInSplit || (burned && intervals >= 2))
        }
        val _ = if deep then deepRuns.incrementAndGet() else 0
        val _ = if burnedInSplit then splitBurns.incrementAndGet() else 0
        val _ = if last.mintedAgain > 0 then mintedAgain.incrementAndGet() else 0
      }
      assert(deepRuns.get > 0, "no run reached three intervals: the property tested no split")
      assert(
        mode == Burn.Disabled || splitBurns.get > 0,
        "no run burned an address of a split interval"
      )
      assert(mode != Burn.Recycle || mintedAgain.get > 0, "no run minted a burned name again")
    }
  }

object InvariantTest:

  /** One step of a random sequence; the indices pick among the addresses of the model then. */
  enum Op:
    case AddNew(k: ByteString)
    case AddAgain(i: Int)
    case AddBurned(i: Int)
    case BurnLive(i: Int)
    case BurnAgain(i: Int)
    case BurnAbsent(k: ByteString)

  /** The lower boundary of the cluster: clustered addresses fall in `[Cluster, Cluster + 2^248)`,
    * a 256th of the space, so their adds split the same branch again and again.
    */
  val Cluster: BigInt = BigInt(0x5a) << 248

  /** An address spread over the whole space. */
  val genSpread: Gen[ByteString] =
    Gen
      .listOfN(Names.Width.toInt, Gen.choose(0, 255))
      .map(bs => ByteString.fromArray(bs.map(_.toByte).toArray))

  /** An address in the cluster. */
  val genClustered: Gen[ByteString] =
    Gen
      .listOfN(31, Gen.choose(0, 255))
      .map(bs => Names.encode(Cluster + BigInt(1, bs.map(_.toByte).toArray)))

  /** A sequence of 6 to 20 steps, mostly adds, so pools fill and split under threshold 4. */
  val genOps: Gen[List[Op]] =
    val index = Gen.choose(0, 1000)
    val op = Gen.frequency(
      3 -> genSpread.map(Op.AddNew(_)),
      3 -> genClustered.map(Op.AddNew(_)),
      1 -> index.map(Op.AddAgain(_)),
      1 -> index.map(Op.AddBurned(_)),
      2 -> index.map(Op.BurnLive(_)),
      1 -> index.map(Op.BurnAgain(_)),
      1 -> genSpread.map(Op.BurnAbsent(_))
    )
    Gen.choose(6, 20).flatMap(n => Gen.listOfN(n, op))

  /** No shrinking: every candidate replays a whole sequence on the emulator, and the failing
    * sequence and step are in the message already.
    */
  given Shrink[List[Op]] = Shrink.shrinkAny

  /** The state the operations so far left, in a family of mode `mode`.
    *
    * @param minted
    *   the addresses ever minted, in order of their first add
    * @param burned
    *   those of them burned and not minted again
    * @param burns
    *   how many burns succeeded
    * @param mintedAgain
    *   how many adds minted a burned address again
    */
  case class Model(
      mode: Burn,
      minted: Vector[ByteString] = Vector.empty,
      burned: Set[ByteString] = Set.empty,
      burns: Int = 0,
      mintedAgain: Int = 0
  ):
    /** The minted addresses not burned. */
    def live: Vector[ByteString] = minted.filterNot(burned)

    /** The addresses the pools hold: every one ever minted, or only the live ones when a burn
      * takes its address out of the pool.
      */
    def pooled: Vector[ByteString] = if mode == Burn.Recycle then live else minted

    /** Runs `op` through `client`, checks its result against the model and returns the next one. */
    def run(client: SmttClient, op: Op): Model = op match
      case Op.AddNew(k)    => add(client, k, op)
      case Op.AddAgain(i)  => pick(minted, i).fold(this)(add(client, _, op))
      case Op.AddBurned(i) => pick(burned.toVector, i).fold(this)(add(client, _, op))
      case Op.BurnLive(i)  =>
        pick(live, i).fold(this) { k =>
          val result = client.burnRaw(k, auth).await()
          if mode == Burn.Disabled then
            assert(result.isLeft, s"$op: $result")
            this
          else
            assert(result.isRight, s"$op: $result")
            copy(burned = burned + k, burns = burns + 1)
        }
      case Op.BurnAgain(i) =>
        pick(burned.toVector, i).fold(this) { k =>
          assert(client.burnRaw(k, auth).await() == Left(SmttError.Absent(k)), op)
          this
        }
      case Op.BurnAbsent(k) =>
        if !minted.contains(k) then
          assert(client.burnRaw(k, auth).await() == Left(SmttError.Absent(k)), op)
        this

    /** The add of `k`: refused while a pool holds it, accepted otherwise. */
    private def add(client: SmttClient, k: ByteString, op: Op): Model =
      val result = client.addRaw(k, chunkDatum, auth).await()
      if pooled.contains(k) then
        assert(result == Left(SmttError.AddressTaken(k)), op)
        this
      else
        assert(result.isRight, s"$op: $result")
        if minted.contains(k) then copy(burned = burned - k, mintedAgain = mintedAgain + 1)
        else copy(minted = minted :+ k)

  /** The element at `i` modulo the size of `xs`, if any. */
  def pick[A](xs: Vector[A], i: Int): Option[A] = Option.when(xs.nonEmpty)(xs(i % xs.size))

  /** The four invariants of the design, on the whole UTxO set of the emulator: Minter's policy
    * holds only the live tags, each once and at App, Index's only the boundaries of the intervals.
    */
  def checkInvariants(provider: Emulator, o: SmttOffchain, model: Model): Unit =
    val v = contractOf(o).script.scriptHash
    def heldUnder(policy: PolicyId) = for
      (input, out) <- provider.utxos.toSeq
      (name, quantity) <- out.value.assets.assets.get(policy).toSeq.flatMap(_.toSeq)
    yield (name, quantity, input, out)
    val held = heldUnder(o.policyId)
    val bounds = heldUnder(o.indexId)
    Seq(held, bounds).foreach(_.groupBy(_._1).foreach { (name, hs) =>
      assert(hs.size == 1 && hs.head._2 == 1L, s"(1) $name is held as $hs")
    })
    val holders = held.groupBy(_._1)
    val chunks = holders.keySet
    val expected = model.live.map(k => AssetName(Names.chunkName(k))).toSet
    assert(chunks == expected, "(1) Minter holds exactly the tags of the live addresses")
    assert(chunks.forall(n => Names.isName(n.bytes)), "(1) every tag name is 32 bytes")
    chunks.foreach { name =>
      holders(name).head._4.address match
        case ShelleyAddress(_, ShelleyPaymentPart.Script(h), _) => assert(h == v, s"(2) $name")
        case other => assert(false, s"(2) $name sits at $other, not at App")
    }
    val intervals = intervalsOf(provider, o).sortBy(_._1)
    assert(intervals.head._1 == 0 && intervals.last._2 == Names.MaxAddress, s"(3) $intervals")
    intervals.zip(intervals.tail).foreach((a, b) => assert(a._2 + 1 == b._1, s"(3) $a then $b"))
    val boundaryHolders = bounds.map(_._3).distinct
    assert(boundaryHolders.size == intervals.size, "(3) every boundary sits in an interval")
    boundaryHolders.foreach { input =>
      val out = provider.utxos(input)
      val (lo, hi) = IntervalTree
        .boundsOf(o.indexId, Utxo(input, out))
        .getOrElse(fail(s"$input holds a boundary but is not an interval"))
      val inRange = model.pooled.filter { k =>
        val n = IntervalTree.numberOf(k)
        lo <= n && n <= hi
      }
      val pool = inRange.sortBy(IntervalTree.numberOf)
      val datum = out.inlineDatum.get
      assert(datum.to[IntervalDatum].names.asScala == pool, s"(3) the pool of [$lo, $hi]")
      assert(datum.to[IntervalDatum].app == v, s"(4) the contract of [$lo, $hi]")
      val canonical = IntervalDatum(onchainList(pool), v, o.policyId).toData
      assert(datum == canonical, s"(4) the datum of [$lo, $hi], naming App and Minter")
      assert(out.value.assets.assets.keySet == Set(o.indexId), s"(3) [$lo, $hi] holds no tag")
      assert(out.address == o.intervalAddress(None), s"(3) the address of [$lo, $hi]")
    }

  /** `xs` as an on-chain list. */
  def onchainList(xs: Seq[ByteString]): scalus.cardano.onchain.plutus.prelude.List[ByteString] =
    scalus.cardano.onchain.plutus.prelude.List(xs*)
