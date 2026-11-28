val scalusVersion = "1.5.0"

ThisBuild / scalaVersion := "3.3.9"

// The coordinates and the POM of Maven Central. sbt-ci-release publishes on a version tag, from the
// GitHub workflow in .github/workflows/release.yml; sbt-dynver derives the version from git.
ThisBuild / organization := "io.github.trwa"
ThisBuild / organizationName := "trwa"
ThisBuild / homepage := Some(url("https://github.com/trwa/smtt"))
ThisBuild / licenses := Seq("Apache-2.0" -> url("https://www.apache.org/licenses/LICENSE-2.0"))
ThisBuild / scmInfo := Some(
  ScmInfo(url("https://github.com/trwa/smtt"), "scm:git:https://github.com/trwa/smtt.git")
)
ThisBuild / developers := List(
  Developer("trwa", "Lorenzo Fanton", "dev@lorenzofanton.it", url("https://github.com/trwa"))
)
ThisBuild / description :=
  "Non-fungible tokens of one family, with names the user chooses, each minted at most once"

// The strict profile: every warning is an error, so a build with a warning does not pass.
ThisBuild / scalacOptions ++= Seq(
  "-Werror",
  "-Wunused:all",
  "-Wvalue-discard",
  "-Wnonunit-statement",
  "-feature",
  "-deprecation",
  "-unchecked"
)

// scalafix reads the SemanticDB of the compiler for OrganizeImports and RemoveUnused.
ThisBuild / semanticdbEnabled := true

// The Scalus compiler plugin compiles @Compile code and compile { ... } to Plutus, in every
// project.
val scalusCompilerPlugin =
  addCompilerPlugin("org.scalus" % "scalus-plugin" % scalusVersion cross CrossVersion.full)

// A ScalaTest assert returns an Assertion, and a test body states several of them, each one a
// non-Unit statement. Only that type is silenced, and only in the tests.
val assertionsAsStatements = Test / scalacOptions +=
  "-Wconf:msg=unused value of type org\\.scalatest\\.(compatible\\.)?Assertion$:s"

lazy val smtt = (project in file("."))
  .enablePlugins(ScalusSbtPlugin)
  .settings(
    scalusCompilerPlugin,
    assertionsAsStatements,
    name := "smtt",
    libraryDependencies ++= Seq(
      "org.scalus" %% "scalus" % scalusVersion,
      // The transaction builder of the off-chain API.
      "org.scalus" %% "scalus-cardano-ledger" % scalusVersion,
      "org.scalus" %% "scalus-testkit" % scalusVersion % Test,
      "org.scalatest" %% "scalatest" % "3.2.20" % Test,
      "org.scalatestplus" %% "scalacheck-1-18" % "3.2.19.0" % Test,
      "org.scalacheck" %% "scalacheck" % "1.19.0" % Test
    ),
    // The floor of statement coverage: raised when coverage rises, never lowered.
    coverageMinimumStmtTotal := 95,
    coverageFailOnMinimum := true,
    // On-chain code lives in a package named `onchain`: the @Compile validators and the data
    // types they read run as UPLC in the emulator tests, where JVM coverage cannot see them, and
    // their coverage is the negative test of every require message instead. Every other file
    // counts toward the floor.
    coverageExcludedPackages := ".*\\.onchain\\..*"
  )

// The measured comparison with the linked list of Scalus and the cost benchmarks. The workloads
// run with `sbt "bench/runMain smtt.bench.Compare"`, never in the gate; the quick tests of the
// baseline run in `task check:strict`. Not published.
lazy val bench = (project in file("bench"))
  .dependsOn(smtt)
  .settings(
    scalusCompilerPlugin,
    assertionsAsStatements,
    name := "smtt-bench",
    publish / skip := true,
    libraryDependencies ++= Seq(
      // scalus.patterns.LinkedList, the baseline.
      "org.scalus" %% "scalus-design-patterns" % scalusVersion,
      // The emulator setup and the parties, which the benchmarks use outside the tests too.
      "org.scalus" %% "scalus-testkit" % scalusVersion,
      "org.scalatest" %% "scalatest" % "3.2.20" % Test
    )
  )

// The voucher example once on the preprod testnet through Blockfrost, `task it:preprod`. It reads
// SMTT_PREPROD_SKEY, SMTT_PREPROD_ADDRESS and SMTT_BLOCKFROST_PREPROD from the environment and is
// cancelled without them. Never in the gate: it spends test ADA and waits for blocks. Not
// published.
lazy val integration = (project in file("integration"))
  .dependsOn(smtt)
  .settings(
    assertionsAsStatements,
    name := "smtt-integration",
    publish / skip := true,
    libraryDependencies += "org.scalatest" %% "scalatest" % "3.2.20" % Test
  )
