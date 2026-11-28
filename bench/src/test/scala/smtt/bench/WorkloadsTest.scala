package smtt.bench

import org.scalatest.funsuite.AnyFunSuite
import scalus.uplc.builtin.ByteString

class WorkloadsTest extends AnyFunSuite:
  private val keys = 20

  private val designs = Seq(Design.Smtt(4), Design.LinkedList)

  test("the workloads are fixed by their seeds, with distinct 32 byte keys") {
    Workloads.all(keys).zip(Workloads.all(keys)).foreach((a, b) => assert(a == b))
    Workloads.all(keys).foreach { w =>
      val inserted = w.ops.collect { case Op.Insert(k) => k } ++ w.preload
      assert(inserted.distinct.size == inserted.size, w.name)
      assert(inserted.forall(_.size == 32), w.name)
      assert(w.ops.count { case _: Op.Insert => true; case _ => false } == keys, w.name)
    }
    val clustered = Workloads.clustered(keys).ops.collect { case Op.Insert(k) => k }
    assert(clustered.forall(_.bytes.head == Workloads.ClusterByte))
    assert(Workloads.mixed(keys).ops.count { case _: Op.Write => true; case _ => false } == keys)
  }

  test("the keys the costs are measured with are 32 bytes, like the workloads' keys") {
    val rnd = scala.util.Random(11)
    assert(Seq.fill(5)(Costs.keyFrom(rnd)).forall(_.size == 32))
  }

  test("each workload runs to completion on both designs and reports a row for every metric") {
    for
      w <- Workloads.all(keys)
      d <- designs
    do
      val run = Runner.run(d, w)
      assert(run.inserted == keys, s"${d.label}, ${w.name}")
      assert(
        run.written == w.ops.count { case _: Op.Write => true; case _ => false },
        s"${d.label}, ${w.name}"
      )
      val rows = Report.metrics(run)
      assert(rows.map(_._1) == Report.MetricNames, s"${d.label}, ${w.name}")
      assert(rows.forall((_, v) => v >= 0 && !v.isNaN), s"${d.label}, ${w.name}: $rows")
      assert(run.accepted.nonEmpty && run.lookups.queries > 0)
  }

  test("a batch built from one snapshot loses the inputs another transaction of it spent") {
    val k = (1 to 4).map(i => ByteString.fromArray(Array.fill(32)(i.toByte)))
    val w = Workload("same interval", Seq.empty, k.map(Op.Insert(_)), batch = 4)
    val run = Runner.run(Design.Smtt(4), w)
    assert(run.inserted == 4)
    assert(run.rejected.values.sum >= 3)
  }

  test("the comparison table has a row for every metric and a column for every design") {
    val runs = designs.map(Runner.run(_, Workloads.spread(4)))
    val table = Report.comparisonTable(runs)
    Report.MetricNames.foreach(name => assert(table.contains(s"| $name |"), name))
    designs.foreach(d => assert(table.linesIterator.next().contains(d.label)))
  }

  test("the bisection of SMTT reads a handful of UTxOs where the list reads every one") {
    val smtt = Lookups.smtt(keys = 1000, threshold = 4, probes = 50, seed = 7)
    assert(smtt.fetches >= 1 && smtt.fetches <= smtt.maxDepth + 1)
    assert(Lookups.listRequests(1000) == 11)
    assert(Lookups.listRequests(98) == 1 && Lookups.listRequests(99) == 2)
  }

  test("referenced scripts change the sizes and the fees of a run, not its rejections") {
    val w = Workloads.spread(10)
    designs.foreach { d =>
      val (ref, att) = (Runner.run(d, w, Scripts.Referenced), Runner.run(d, w, Scripts.Attached))
      assert(ref.rejected == att.rejected && ref.accepted.size == att.accepted.size, d.label)
      assert(ref.accepted.map(_._2.size).sum < att.accepted.map(_._2.size).sum, d.label)
      assert(ref.accepted.map(_._2.fee).sum < att.accepted.map(_._2.fee).sum, d.label)
    }
  }

  test("the README splice replaces only the text between the markers of its block") {
    val (a, b) = (Compare.blockBegin("a"), Compare.blockEnd("a"))
    val (c, d) = (Compare.blockBegin("b"), Compare.blockEnd("b"))
    val readme = s"intro\n$a\n\nold\n\n$b\n\n## Next\n$c\n\nkeep\n\n$d\n"
    val spliced = Compare.spliced(readme, "a", "new\n")
    assert(spliced == s"intro\n$a\n\nnew\n\n$b\n\n## Next\n$c\n\nkeep\n\n$d\n")
    assert(Compare.spliced(spliced, "a", "new\n") == spliced)
    assertThrows[IllegalStateException](Compare.spliced("no markers", "a", "new"))
  }
