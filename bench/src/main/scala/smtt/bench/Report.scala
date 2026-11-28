package smtt.bench

/** The tables of the comparison, from measured runs. */
object Report:
  /** One row of a comparison table: its name, how a run gives its value, how it is printed. */
  private case class Metric(name: String, value: Run => Double, format: Double => String)

  private def ada(lovelace: Double): String = f"${lovelace / 1e6}%.4f"
  private def whole(v: Double): String = f"$v%,.0f"
  private def tenths(v: Double): String = f"$v%,.1f"

  private def mean(run: Run, of: TxStats => Long): Double =
    if run.accepted.isEmpty then 0.0
    else run.accepted.map((_, s) => of(s)).sum.toDouble / run.accepted.size

  private def isWrite(k: Kind): Boolean = k == Kind.Write
  private def structural(k: Kind): Boolean = !isWrite(k)

  /** The rejections of a plan of a kind that `loser` accepts to one that `winner` accepts. */
  private def lost(run: Run, loser: Kind => Boolean, winner: Kind => Boolean): Double =
    run.rejected.collect { case ((l, w), n) if loser(l) && winner(w) => n }.sum.toDouble

  private def perKey(run: Run, total: Double): Double =
    if run.inserted == 0 then 0.0 else total / run.inserted

  private val metrics: Seq[Metric] = Seq(
    Metric("Keys inserted", _.inserted.toDouble, whole),
    Metric("Data writes", _.written.toDouble, whole),
    Metric("Transactions accepted", _.accepted.size.toDouble, whole),
    Metric("Splits among them", _.accepted.count(_._1 == Kind.Split).toDouble, whole),
    Metric("Mean fee per transaction (ADA)", mean(_, _.fee), ada),
    Metric(
      "Fee per inserted key, splits included (ADA)",
      r => perKey(r, r.accepted.filter(_._1 != Kind.Write).map(_._2.fee).sum.toDouble),
      ada
    ),
    Metric("Mean script memory per transaction", mean(_, _.memory), whole),
    Metric("Mean script steps per transaction", mean(_, _.steps), whole),
    Metric("Mean transaction size (bytes)", mean(_, _.size.toLong), whole),
    Metric("Rejected: input already spent", _.rejected.values.sum.toDouble, whole),
    Metric("of which an insert or split lost to another", lost(_, structural, structural), whole),
    Metric(
      "of which a data write and an insert or split collided",
      r => lost(r, isWrite, structural) + lost(r, structural, isWrite),
      whole
    ),
    Metric("of which two data writes collided", lost(_, isWrite, isWrite), whole),
    Metric(
      "Chain queries to find where to insert, per key",
      r => perKey(r, r.lookups.queries),
      tenths
    ),
    Metric(
      "Blockfrost requests to find where to insert, per key",
      r => perKey(r, r.lookups.requests),
      tenths
    ),
    Metric(
      "UTxOs read to find where to insert, per key",
      r => perKey(r, r.lookups.utxosRead),
      tenths
    )
  )

  /** The names of the rows of a comparison table, in order. */
  val MetricNames: Seq[String] = metrics.map(_.name)

  /** The value of every row for `run`. */
  def metrics(run: Run): Seq[(String, Double)] = metrics.map(m => (m.name, m.value(run)))

  /** The value of the row `name` for `run`. */
  def value(run: Run, name: String): Double =
    metrics.find(_.name == name).getOrElse(throw IllegalArgumentException(name)).value(run)

  /** The Markdown table of one workload: a row per metric, a column per run. */
  def comparisonTable(runs: Seq[Run]): String = table(runs, metrics)

  /** The table of one workload with the rows `names` only. */
  def partialTable(runs: Seq[Run], names: Seq[String]): String =
    table(
      runs,
      names.map(n => metrics.find(_.name == n).getOrElse(throw IllegalArgumentException(n)))
    )

  private def table(runs: Seq[Run], rows: Seq[Metric]): String =
    val header = ("Metric" +: runs.map(_.design.label)).mkString("| ", " | ", " |")
    val rule = ("---" +: runs.map(_ => "---:")).mkString("| ", " | ", " |")
    val lines =
      rows.map(m => (m.name +: runs.map(r => m.format(m.value(r)))).mkString("| ", " | ", " |"))
    (header +: rule +: lines).mkString("\n")

  /** The lines of the raw CSV for `runs`: `section,item,series,metric,value`. */
  def comparisonCsv(runs: Seq[Run]): Seq[String] =
    runs.flatMap { r =>
      val series =
        if r.scripts == Scripts.Referenced then r.design.id else s"${r.design.id}-attached"
      val rows = metrics(r).map((name, v) => csv("comparison", r.workload.name, series, name, v))
      val timeline = r.timeline.map((done, lost) =>
        csv("timeline", r.workload.name, series, done.toString, lost)
      )
      rows ++ timeline
    }

  /** One CSV line; the fields hold no comma or quote but in `item` and `metric`, which are quoted.
    */
  def csv(section: String, item: String, series: String, metric: String, value: Double): String =
    s"""$section,"$item",$series,"$metric",$value"""
