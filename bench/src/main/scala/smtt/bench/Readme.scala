package smtt.bench

import smtt.bench.Docs.wrapped

/** The blocks "costs" and "comparison" of `README.md`, every number in them
  * read from the measurements, so the README never says what the data does not. Both are
  * subsections (`###`): "comparison" closes the README's section on the linked list, which
  * describes the baseline, and "costs" opens its section "Benchmarks".
  */
object Readme:
  private def ada(lovelace: Double): String = f"${lovelace / 1e6}%.2f"

  private def picture(name: String, alt: String): String =
    s"""<picture>
       |  <source media="(prefers-color-scheme: dark)" srcset="docs/img/$name-dark.svg">
       |  <img alt="$alt" src="docs/img/$name-light.svg">
       |</picture>""".stripMargin

  /** The text of the block "costs" and the text of the block "comparison", from `r`. */
  def sections(r: Results): Map[String, String] =
    val ops = r.measured.ops
    def fee(name: String) = ops.find(_.name.startsWith(name)).get.stats.fee.toDouble
    val (big, usual) = ops.partition(_.name.contains(s"${Costs.Max}"))
    val usualFees = usual.map(_.stats.fee.toDouble)
    val names = r.names
    val mixed = r.runs.find(_._1.name.startsWith("Inserts mixed")).get._2
    val spread = r.runs.head._2
    def run(rs: Seq[Run], d: Design) = rs.find(_.design == d).get
    def count(rs: Seq[Run], d: Design, row: String) = f"${Report.value(run(rs, d), row)}%.0f"
    val insertRow = "of which an insert or split lost to another"
    val crossRow = "of which a data write and an insert or split collided"
    val totalRow = "Rejected: input already spent"
    val perKey = "Fee per inserted key, splits included (ADA)"
    val smttFees =
      r.runs.flatMap(_._2).filter(_.design != Design.LinkedList).map(Report.value(_, perKey))
    val listFee = Report.value(run(spread, Design.LinkedList), perKey)
    val crossing = r.searches
      .filter(_._2 == 4)
      .sortBy(_._1)
      .find((n, _, s) => 2 * s.fetches < Lookups.listRequests(n))
      .map(_._1)
      .get
    val (t4, t32, list) = (Design.Smtt(4), Design.Smtt(32), Design.LinkedList)
    val lookupsAlt =
      "Line chart on log scales of the requests to find where a key goes: SMTT grows " +
        "with the logarithm of the keys, the list linearly"
    val costs = Seq(
      "### Costs",
      wrapped(
        "Measured on the Scalus emulator with the mainnet protocol parameters that Scalus 1.5.0 ships, " +
          "with every script read from a reference UTxO deployed once, as on mainnet, and the example " +
          "contract as App. [docs/benchmarks.md](docs/benchmarks.md) has every number, the pool sizes, the " +
          "method, the same operations with the scripts attached to each transaction, and what deploying " +
          "the scripts costs; the raw numbers are in [docs/benchmarks.csv](docs/benchmarks.csv)."
      ),
      picture(
        "fees",
        s"Bar chart of the fee of each SMTT operation with reference scripts, from ${ada(usualFees.min)} " +
          s"to ${ada(big.map(_.stats.fee.toDouble).max)} ADA"
      ),
      wrapped(
        s"With reference scripts most operations cost ${ada(usualFees.min)} to ${ada(usualFees.max)} ADA; " +
          s"the add and the split of a pool near ${Costs.Max} addresses cost ${ada(fee("Add, the one"))} and " +
          s"${ada(fee(s"Split, full pool of ${Costs.Max}"))} ADA, because the pool travels in the transaction."
      ),
      picture(
        "name-cost",
        s"Bar chart of the ADA a used name keeps locked: ${ada(names.tombstone(32))} in SMTT with the " +
          s"tombstone, ${ada(names.withoutTombstone(32))} without it, ${ada(names.node.toDouble)} in a linked list"
      ),
      wrapped(
        "With the tombstone, a used name keeps only its 32 bytes in a pool and its share of the interval " +
          s"locked (here at threshold 32; ${ada(names.tombstone(4))} ADA at threshold 4, " +
          s"${ada(names.tombstone(Costs.Max))} ADA at ${Costs.Max}), against a whole UTxO without it or in a " +
          "linked list."
      )
    )
    val comparison = Seq(
      "### Measured against the list",
      wrapped(
        "The same workloads " +
          s"(${Compare.Keys} spread inserts, ${Compare.Keys} clustered inserts, ${Compare.Keys} inserts " +
          s"mixed with ${Compare.Keys} data writes, in batches of ${Workloads.Batch} built from one " +
          "snapshot) run on both, with reference scripts. The full tables and the same runs with the " +
          "scripts attached are in " +
          "[docs/comparison.md](docs/comparison.md)."
      ),
      picture("lookups", lookupsAlt),
      wrapped(
        "Modeled, not measured on a chain, and with no off-chain index for the list: finding where a " +
          "key goes costs SMTT lookups by asset that grow with the logarithm of the keys, and the list a " +
          s"listing of every node, cheaper below about ${"%,d".format(crossing)} keys; the list points " +
          "past 10,000 keys are beyond what Scalus's Blockfrost provider lists, since it stops at 10,000 UTxOs."
      ),
      picture(
        "contention",
        "Bar chart of the rejections of the mixed workload, by the kinds that collided, for SMTT at " +
          "threshold 4 and the linked list"
      ),
      wrapped(
        s"The mixed workload (${Compare.Keys} inserts and ${Compare.Keys} data writes, batches of " +
          s"${Workloads.Batch}, SMTT at threshold 4): a data write never collides with an insert in SMTT " +
          s"(${count(mixed, t4, crossRow)} against ${count(mixed, list, crossRow)} in the list), while " +
          "in the list it does when it rewrites the node an insert needs."
      ),
      wrapped(
        s"At threshold 32 SMTT's inserts collide far more: ${count(mixed, t32, insertRow)} insert against " +
          s"insert in the mixed workload against ${count(mixed, list, insertRow)} in the list, and " +
          s"${count(spread, t32, totalRow)} against ${count(spread, list, totalRow)} rejections in the " +
          s"spread inserts, since ${Compare.Keys} keys fill only a few intervals; at threshold 4 it is " +
          s"${count(mixed, t4, insertRow)} and ${count(spread, t4, totalRow)}. The list is also cheaper per " +
          f"insert (${listFee / 1e6}%.2f ADA against ${smttFees.min / 1e6}%.2f to ${smttFees.max / 1e6}%.2f " +
          "ADA for SMTT, splits included). What SMTT brings, measured here: data writes never wait for " +
          s"inserts, and a used name stays reserved for ${ada(names.tombstone(32))} ADA at threshold 32 " +
          s"against ${ada(names.node.toDouble)} ADA for a list node; and, modeled, finding where to insert " +
          s"without an indexer stays cheap above about ${"%,d".format(crossing)} keys."
      )
    )
    Map("costs" -> costs, "comparison" -> comparison).map((k, v) =>
      k -> v.mkString("", "\n\n", "\n")
    )
