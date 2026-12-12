# Contributing

This repository enforces its conventions with checks, not with review comments. Every rule below is run by a task, and
the pre-commit hook runs the fast ones on every commit.

## Setup

```sh
mise install          # the JDK, sbt and the tools of the prose gate, at pinned versions
task hooks:install    # once per clone: points git at the versioned hooks in .githooks
task check            # the fast gate, which the pre-commit hook runs
task check:strict     # the definition of done: task check, then the tests with the coverage floor
task fix              # the safe automatic fixes (scalafix, then scalafmt)
```

A change is done when `task check:strict` passes.

Every commit goes through the same gate: the hooks in `.githooks` run it before each commit, and
`.github/workflows/ci.yml` runs `task check:strict` on every push and pull request (the release workflow,
`.github/workflows/release.yml`, runs it before it makes the GitHub Release of a version tag).

## Tasks

| Command | What it runs |
| --- | --- |
| `task check` | The fast gate, which the pre-commit hook runs: the prose gate, scalafmt, the strict compile (every warning is an error), scalafix, and `scripts/check/scala_rules.py` |
| `task check:strict` | The definition of done: `task check`, the quick tests of the bench subproject, then `sbt clean coverage test coverageReport`, which fails under the statement coverage floor in `build.sbt` |
| `task fix` | The safe automatic fixes: scalafix, then scalafmt |
| `task bench` | The cost benchmarks and the comparison with the linked list (`sbt "bench/runMain smtt.bench.Compare"`), which write `docs/benchmarks.md`, `docs/benchmarks.csv`, `docs/comparison.md` and the generated sections of `README.md`; not part of the gate |
| `task it:preprod` | The voucher run on the preprod testnet through Blockfrost (`sbt integration/test`), with `SMTT_PREPROD_SKEY` (the hex Ed25519 seed of an enterprise testnet payment key), `SMTT_PREPROD_ADDRESS` (its address) and `SMTT_BLOCKFROST_PREPROD` (a Blockfrost project id) in the environment; without them the test is cancelled. It spends test ADA; not part of the gate |
| `task charts` | The README charts in `docs/img`, drawn from `docs/benchmarks.csv` with matplotlib; not part of the gate |

## Scala

- The compiler runs with `-Werror` and the warning flags in `build.sbt` (unused code, discarded values, deprecations,
  feature and unchecked warnings): zero warnings are allowed.
- scalafmt formats everything, with a maximum column of 100. `task fix` applies it.
- scalafix runs `OrganizeImports` and `RemoveUnused`, and `DisableSyntax` forbids `var`, `null`, `return`, `while`,
  `asInstanceOf` (outside the one cast that carries a justified suppression) and `finalize`.
- `scripts/check/scala_rules.py` checks what no compiler option covers: a Scaladoc comment on every public symbol, at
  most 400 lines per main file (tests are exempt), `TODO(#<issue>): ...` as the only form of a to-do marker, no banner
  comments (rows of dashes, equals signs and the like), no bare `@nowarn` (it needs a `msg=` or `cat=` filter), and a
  scalafix suppression that names its rule and gives its reason after a semicolon, for example
  `// scalafix:ok DisableSyntax.asInstanceOf; the blueprint is a trusted generated value`.

## On-chain code

- Import the Scalus API with the two imports of the [Scalus guidelines](https://scalus.org/docs):
  `scalus.cardano.onchain.plutus.v3.*` and `scalus.cardano.onchain.plutus.prelude.*`.
- Use the safe API (`hasOnly`, `hasNft`, `hasSameTokensAndAtLeastAda`, `findUniqueOrFail`) instead of hand-written
  searches that can silently pick the wrong element.
- Every `require` has an exact message, and a negative test that changes one thing of a valid transaction and asserts
  that message.
- Compare datums as `Data`, and addresses whole.

## Comments

A comment explains why, never what; the code says what. Commented-out code is deleted, not kept.

## Tests

- Write the test first and see it fail for the expected reason, then write the code.
- Statement coverage stays at or above 95% (`coverageMinimumStmtTotal` in `build.sbt`). The coverage tool cannot see
  code that runs as UPLC, so on-chain code is excluded by where it lives: every `@Compile` validator and the data types
  it reads go in a package named `onchain` (`smtt.onchain`, `smtt.example.onchain`, `smtt.example.voucher.onchain`),
  and `coverageExcludedPackages` leaves out exactly the pattern `.*\.onchain\..*`. On-chain code is covered instead by
  a negative test for every rule. Off-chain code is fully counted, the examples' clients and compiled contracts
  included.
- No coverage pragma (`$COVERAGE-OFF$` and the like) in the code: an exclusion lives in `build.sbt` only, and
  `scripts/check/scala_rules.py` rejects a pragma.
- No skipped test, except a test that needs a live dependency which is not available.

## Prose

Prose (documentation, comments, commit messages) is English. The prose gate runs the following checks:

- cspell, with the project words in `cspell-words.txt`: a real word the dictionaries do not know goes into that file, in
  sorted order (`sort -f`); a typo gets fixed.
- Vale, with the style in `.vale/styles/Prose` (stock phrases of generated text) and repetition checks.
- markdownlint, `.editorconfig` and local link checks.
- No em dash and no en dash anywhere, not in files and not in commit messages: use a comma, a colon, parentheses or "to".

## Commits

- Conventional Commits: `type(scope): description`, with a lowercase description, a header of at most 72 characters and
  body lines of at most 100.
- Stage files by name, never with `git add -A` or `git add .`.
- Never bypass a hook with `--no-verify`.
- A commit message carries no attribution trailer of any tool.

## Thresholds

Never lower a threshold or widen an exclusion to make a check pass. Fix the code, or discuss the rule.
