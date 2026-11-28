package smtt.bench

import java.nio.file.{Files, Path}

import smtt.bench.Chain.{emulator, env}

/** Everything one run of [[Compare]] measured.
  *
  * @param runs
  *   the workloads on every design, the scripts in reference UTxOs
  * @param attached
  *   the same, the scripts attached to every transaction
  * @param measured
  *   the SMTT operations, the scripts in reference UTxOs
  * @param measuredAttached
  *   the same, the scripts attached
  * @param deployments
  *   each script in a reference UTxO: its name, its size in bytes, the lovelace its UTxO locks
  * @param deployFee
  *   the fee of the transaction that deploys Index, Minter and App
  * @param searches
  *   the lookups model: keys, threshold, the search
  */
case class Results(
    header: Header,
    runs: Seq[(Workload, Seq[Run])],
    attached: Seq[(Workload, Seq[Run])],
    measured: Measured,
    measuredAttached: Measured,
    deployments: Seq[(String, Int, Long)],
    deployFee: Long,
    searches: Seq[(Int, Int, Lookups.SmttSearch)],
    names: NameCost
)

/** Runs the comparison with the linked list and the cost benchmarks, with the scripts in reference
  * UTxOs and attached, and writes `docs/comparison.md`, `docs/benchmarks.md`, `docs/benchmarks.csv`
  * (the numbers the charts read) and the measured sections of `README.md`. Run with
  * `sbt "bench/runMain smtt.bench.Compare"`; an argument replaces the output directory, and then
  * the README sections go to `readme-sections.md` there instead.
  */
object Compare:
  /** The inserts of every workload. */
  val Keys: Int = 200

  /** The designs of the comparison. */
  val Designs: Seq[Design] = Seq(Design.Smtt(4), Design.Smtt(32), Design.LinkedList)

  /** The thresholds the permanent cost of a name is given for. */
  val Thresholds: Seq[Int] = Seq(4, 32, Costs.Max)

  /** The tree sizes of the lookup model. */
  val Sizes: Seq[Int] = Seq(10, 30, 100, 300, 1_000, 3_000, 10_000, 30_000, 100_000, 300_000)

  /** The keys of the model tree the fill of the intervals is read from. */
  val FillKeys: Int = 100_000

  /** The marker that opens the generated block `name` of `README.md`. */
  def blockBegin(name: String): String = s"<!-- generated:$name:start -->"

  /** The marker that closes the generated block `name` of `README.md`. */
  def blockEnd(name: String): String = s"<!-- generated:$name:end -->"

  /** The Scalus version on the class path. */
  val ScalusVersion: String =
    Option(classOf[scalus.cardano.ledger.Transaction].getPackage.getImplementationVersion)
      .getOrElse("1.5.0")

  /** Measures everything and writes the files. */
  def main(args: Array[String]): Unit =
    val out = Path.of(args.headOption.getOrElse("docs"))
    val emulated = emulator(Map.empty).cardanoInfo.protocolParams
    if emulated != env.protocolParams then
      throw IllegalStateException(
        "the emulator does not run the protocol parameters of the builder"
      )
    val r = measure()
    val files = Seq(
      "comparison.md" -> Docs.comparison(r),
      "benchmarks.md" -> Docs.benchmarks(r),
      "benchmarks.csv" -> Docs.csv(r)
    )
    val _ = Files.createDirectories(out)
    files.foreach((name, text) => println(s"wrote ${Files.writeString(out.resolve(name), text)}"))
    val sections = Readme.sections(r)
    if args.isEmpty then
      val readme = Path.of("README.md")
      val text = sections.foldLeft(Files.readString(readme))((t, kv) => spliced(t, kv._1, kv._2))
      println(s"wrote ${Files.writeString(readme, text)}")
    else
      val text = sections.map((k, v) => s"<!-- $k -->\n\n$v").mkString("\n")
      println(s"wrote ${Files.writeString(out.resolve("readme-sections.md"), text)}")

  /** `readme` with the text of the block `name` replaced by `text`. */
  def spliced(readme: String, name: String, text: String): String =
    val (open, close) = (blockBegin(name), blockEnd(name))
    val begin = readme.indexOf(open)
    val end = readme.indexOf(close)
    if begin < 0 || end < begin then throw IllegalStateException(s"README.md lacks the block $name")
    readme.take(begin + open.length) + "\n\n" + text + "\n" + readme.drop(end)

  /** Every measurement of the files. */
  def measure(): Results =
    def workloads(scripts: Scripts) = Workloads
      .all(Keys)
      .map { w =>
        w -> Designs.map(d => timed(s"${w.name}, ${d.label}, $scripts")(Runner.run(d, w, scripts)))
      }
    val runs = workloads(Scripts.Referenced)
    val attached = workloads(Scripts.Attached)
    val measured = timed("operations, referenced")(Costs.measure(Scripts.Referenced))
    val measuredAttached = timed("operations, attached")(Costs.measure(Scripts.Attached))
    val (deployments, deployFee) = Costs.deployments()
    val searches = timed("lookups") {
      for
        n <- Sizes
        t <- Seq(4, Costs.Max)
      yield (n, t, Lookups.smtt(n, t, probes = 200, seed = n.toLong))
    }
    val fill = Thresholds.map { t =>
      val tree = Lookups.smtt(FillKeys, t, probes = 1, seed = 5)
      t -> FillKeys.toDouble / tree.intervals
    }.toMap
    val spreadList = runs.head._2.find(_.design == Design.LinkedList).get
    val names = NameCost(
      measured.intervalBase,
      measured.perPoolEntry,
      measured.chunk,
      spreadList.locked.entries / spreadList.locked.entryUtxos,
      fill
    )
    Results(
      Header(ScalusVersion),
      runs,
      attached,
      measured,
      measuredAttached,
      deployments,
      deployFee,
      searches,
      names
    )

  /** `body`, with its time printed. */
  private def timed[A](what: String)(body: => A): A =
    val start = System.nanoTime
    val result = body
    println(f"$what: ${(System.nanoTime - start) / 1e9}%.1f s")
    result
