# SMTT: unique token names for Cardano smart contracts, in Scala

SMTT (State Multi Thread Tokens) is a Scala library on [Scalus](https://scalus.org) for Cardano smart contract state.
It mints NFTs of one family, under one policy, with unique names the user chooses: each name exists at most once, so
a token of the family marks one piece of eUTxO state that a contract and a client both find by its name. Each piece is
its own UTxO, and adds and updates of different pieces run in parallel.

The name says what it generalises. A State Thread Token is one unique token that marks the state of a contract, so
every update of that state goes through one UTxO. SMTT turns the one token into a family of uniquely named tokens, each
marking its own piece of state, each updated on its own thread.

SMTT implements the paper "Secure Distributed State Management in eUTxO Blockchains" (CISOSE DAPPS 2025), with these
changes to its protocol and its minting:

- No State Thread Token. In the paper every mint spends one shared token, so all mints queue behind each other; here
  mints into different parts of the name space share no input.
- App in the datum. The hash of the App is written into the first interval when the family is
  created and copied by every transition. That breaks the dependency between the policy and App, the job the paper's
  shared token did.
- Two policies. Index keeps the structure that makes names unique, and Minter is the family's
  policy, which holds only the tags an application cares about.
- Burn modes. A family is created with one of three: burning is disabled, a burn leaves a tombstone, or a burn
  recycles the name.
- 32-byte names. A tag's name is any 32 bytes, the whole asset name Cardano allows.

## Getting started

SMTT is released as git tags on GitHub ([Releases](https://github.com/trwa/smtt/releases)), not on Maven Central. An
sbt build depends on a tag as a source dependency: sbt clones it and compiles the library with the build, Scalus
coming in as a transitive dependency.

```scala
lazy val smtt = ProjectRef(uri("https://github.com/trwa/smtt.git#v0.1.0"), "smtt")

lazy val root = (project in file(".")).dependsOn(smtt)
```

It needs Scala 3.3 (the LTS line) and Scalus 1.5.0; an App of your own, compiled to Plutus, also needs the Scalus
compiler plugin in your build. `sbt publishLocal` in a clone puts `"io.github.trwa" %% "smtt" % "0.1.0"` in the local
repository instead. To build it from source, [mise](https://mise.jdx.dev) installs the JDK (Temurin 21) and sbt at
pinned versions: `mise install`, then `mise exec -- sbt test`.

A family is created with its App, the script that decides who may add a name and what happens to
each piece of state. App is parameterized by the family's policy id, and that id does not depend on App, so
`SmttClient.forNewFamily` takes App as a function of the id:

```scala
import scalus.uplc.builtin.ByteString
import smtt.offchain.{AppAuth, SmttClient}
import smtt.onchain.{Burn, FamilyRules}

val client = SmttClient.forNewFamily(provider, seed, FamilyRules(threshold = 32, burn = Burn.Tombstone),
  app = policy => MyContract.applied(MyParams(policy)).script, sponsor = sponsor, signer = signer)
val auth    = AppAuth(redeemer = myRedeemer)                   // what App wants to see
val roberto = ByteString.fromString("Roberto")
for                                                                 // each step waits for the last
  _      <- client.create()                                         // the Init, then the family is verified
  _      <- client.addKey(roberto, initialDatum, auth)              // mints the tag of "Roberto" to App
  chunk  <- client.lookup(roberto)                                  // the UTxO that holds it
  burned <- client.burn(roberto, auth)                              // a tombstone: the name stays taken
yield (chunk, burned)
```

Every call returns a `Future[Either[SmttError, ...]]` and every error is a value: adding a name that exists gives
`SmttError.AddressTaken`, burning one that does not gives `SmttError.Absent`. The client works over any Scalus
`BlockchainProvider`, the emulator in tests and Blockfrost on a network, and its core depends on that trait alone. App's
stake account, which Scalus has no query for, is read by an adapter (`smtt.offchain.emulator`,
`smtt.offchain.blockfrost`); another provider plugs in by mixing in `StakeAccounts`, or by adding a
`StakeAccounts.Source` to `META-INF/services`. The adapters are found through that file, so a fat jar must concatenate
the `META-INF/services` files of its dependencies (in sbt-assembly, `MergeStrategy.concat`): without them the client
reads App's stake account as never registered, and an add fails once App holds rewards.

- `seed` is a UTxO of the sponsor that the Init spends, which makes the family unique. On a real network the sponsor
  needs a second UTxO for the collateral: `create` refuses without one.
- Each transaction is submitted and awaited until confirmed, by default with 60 polls 1 s apart; on preprod or mainnet
  pass a longer `SmttClient.Confirmation`. Blockfrost's view of the UTxOs lags the ledger for a while after it reports
  a transaction confirmed, so the client then waits until the view shows the transaction's outputs, and never builds
  on a view older than its own last transaction. A transaction refused because one of its inputs is already spent lost
  a race or was built on a stale view: the client waits until the view drops that input, then builds it again from the
  chain, up to three attempts, after which it returns `SmttError.Conflict`. Each wait reads the view at most 10 times,
  pausing 250 ms, then twice as long after each read up to 8 s (about 40 s in all); the `CatchUp` of the
  `Confirmation` sets another bound.
- With `scriptRefs` the transactions read Index, Minter and App from reference UTxOs instead of carrying them, which makes them
  smaller and cheaper.
- The threshold, from 4 to 256, bounds the pool of an interval: a larger one locks less ADA per name, a smaller one
  splits sooner and lets more adds run in parallel.
- To use a family someone else created, `SmttClient.attach` reads it from the chain and verifies it first (below).

## What it is

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/diagrams/problem-dark.svg">
  <img alt="A transaction Tx updates chunks A and B of App, Tx_m pays App a forged chunk, and Tx' spends it, leaving bad state" src="docs/img/diagrams/problem-light.svg">
</picture>

Fig. 1. Without tags, anyone can pay a forged chunk to App, here B'm beside the real B', and a later Tx' that reads it
corrupts the state, since App cannot tell a forged chunk from a real one.

A family is a set of tags: tokens of one policy, each with a different name, born at the address of the family's App.
An application keeps one piece of state in each tagged UTxO, its datum, and a client finds the piece named `k` by
asking the chain which UTxO holds the tag `k`. Two scripts make a family:

- Index, the script of the intervals, with a mint purpose (Init and Split) and a spend purpose that guards the intervals at its own
  address. Its parameters are the seed, the threshold and the burn mode.
- Minter, whose policy id is the family's. Its mint purpose runs Add and Burn and mints or burns only tags.
  Its parameters are Index's policy id and the same threshold and burn mode.

An interval is a UTxO at Index's address that holds exactly two boundary tokens of Index, `lo` and `hi`, some lovelace, no
reference script, and an inline datum with three fields: the pool (the sorted names already taken in `[lo, hi]`), the
hash of App, and Minter's policy id. Boundary names are 32-byte big-endian numbers. The intervals partition the whole name
space, from `0` to `2^256 - 1`, so every name belongs to exactly one interval, and a name is free when it is not in
its interval's pool.

The operations, as the scripts and the client run them:

- **Init** spends the seed and mints the two root boundaries `0` and `2^256 - 1` under Index, into one interval with an
  empty pool, App's hash and Minter's policy id. The seed can be spent once, so the family is created once. `create` also
  registers App's stake credential in the same transaction.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/diagrams/init-dark.svg">
  <img alt="The seed is spent; Index mints Bound[0] and Bound[n-1] into the root interval [0, n-1] at Index" src="docs/img/diagrams/init-light.svg">
</picture>

Fig. 2. The creation of a family: Index mints the root boundaries only beside the seed, which can be spent once,
into the interval [0, n-1], with n = 2^256, that names App and Minter for good.

- **Add(k)** spends the interval that holds `k`, mints the tag `k` under Minter to App, and writes the interval back with `k`
  inserted in its pool, at the same full address with the same boundaries. It fails when `k` is already in the pool
  and when the pool is full. App authorizes every add: the transaction withdraws from App's stake credential, so App's
  reward purpose runs and decides who may add `k` and with which first datum.

- **Split** cuts a full interval `[lo, hi]` at its midpoint `m` into `[lo, m]` and `[m + 1, hi]`, minting the two new
  boundaries under Index and dividing the pool between them. Anyone may split a full interval, in its own transaction; the
  client splits before an add into a full pool, so callers never ask for it.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/diagrams/create-split-dark.svg">
  <img alt="Tx adds k3, writing back the interval and a chunk of k3 at App; Tx' splits the full interval in two halves" src="docs/img/diagrams/create-split-light.svg">
</picture>

Fig. 3. An add of k3, which Minter checks against the interval's names and App approves, followed by a split of
the full interval, which Index checks and which divides the names between the two halves.

- **Lookup(k)** is no transaction: one query by asset for the tag `k`, with no indexer.

- **Burn(k)** depends on the mode fixed at Init. With `Disabled` it always fails, so a tag, once minted, exists
  forever. With `Tombstone` it burns the tag with the authorization of the contract that holds it, and leaves the
  interval alone: the tag's min-ADA comes back and `k` stays in its pool, so it can never be minted again. With
  `Recycle` it also spends the interval of `k` and writes it back with `k` removed from the pool, so a later add,
  which App authorizes like any other, can mint `k` again.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/diagrams/burn-tombstone-dark.svg">
  <img alt="Tx spends the chunk of k at App and burns Tag[k]; the interval [lo, hi], faded, is not spent and keeps k" src="docs/img/diagrams/burn-tombstone-light.svg">
</picture>

Fig. 4. A burn in a Tombstone family: Minter burns Tag[k] with App's approval and touches no interval, so k stays in
its names and can never be minted again.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/diagrams/burn-recycle-dark.svg">
  <img alt="Tx spends the chunk of k and its interval, burns Tag[k], and writes the interval back without k" src="docs/img/diagrams/burn-recycle-light.svg">
</picture>

Fig. 5. A burn in a Recycle family: the same burn also spends the interval of k and writes it back without k, so a later
add can mint k again.

Writing a value is not one of the operations. A piece of state changes when its UTxO is spent and written back under
App's rules, and that transaction touches no interval, so writes never wait for adds. What happens to a tag after its
birth is App's business: [docs/writing-an-app.md](docs/writing-an-app.md) says what App must do so that the family keeps its
guarantees.

Adds into different intervals spend different UTxOs and run in parallel; only adds into the same interval queue, and a
`Recycle` burn queues with them, since it spends the interval too. A `Tombstone` burn touches no interval. To add `k`,
the client finds its interval without an indexer: the intervals come from midpoint splits of the root, so it walks
down from the root, asking which UTxO holds the lower boundary of each candidate, a number of queries that grows with
the logarithm of the names. A `Recycle` burn finds its interval the same way.

A name is any 32 bytes, and the scripts give it no meaning: "Roberto", padded to 32 bytes, is a name like any other,
with `addRaw`, `lookupRaw` and `burnRaw`. `addKey`, `lookup` and `burn` hash the key with blake2b-256 first. The hash
is there only to balance the tree: names that users choose tend to cluster in a few intervals and force deep splits,
and their hashes spread evenly.

### Verifying a family

Index cannot check on-chain that the Minter named in its datum is Minter applied to Index. A family is correct when its Init is: the
datum's Minter policy id is the hash of Minter applied to Index's id, its App is the expected one, and the threshold and the burn
mode are the ones claimed. After Init nothing can change these, not even the family's creator: Index's spend writes every
interval back with the same `app` and `minter`, and its Split copies both into the two halves. So the client
verifies every family it creates or attaches to, reading the root interval from the chain, refuses one that does not
verify with `SmttError.Unverified`, and refuses every add, burn and update until it has verified. Every family the
client accepts is correct, and nothing after its Init can make it incorrect. A user who reads a family with other tools checks the same things, then checks App itself: that its parameter
is this family's policy id ([docs/writing-an-app.md](docs/writing-an-app.md)).

## SMTT and the ordered linked list

The ordered linked list (the pattern of the Plutonomicon) also gives unique chosen names under one policy: each node
points to the next, and inserting `k` spends the node before it. The paper did not cite it because its authors did not
know it. It would not have fitted their use case anyway: a list's tokens stay bound to the list, since a node is
valid only at the list's address and in its place in the chain of nodes, while they wanted tags free on the chain.

SMTT keeps the uniqueness apart from the data, and that gives three things the list does not have:

- adding a name never touches the state of another name, so writes never wait for adds;
- with `Tombstone`, a used name stays reserved in a pool after its tag is burned, so a registry of names used once
  (nonces, vouchers, identifiers) keeps a few bytes per name locked instead of a UTxO;
- a tag is an ordinary token once minted: its identity is its name, not its place in a structure, so it can leave App
  and is still found by its name wherever it sits.

The list wins elsewhere, and the benchmarks below measure it: an insert costs it less, and its inserts collide less
with each other. The pattern comes from the Plutonomicon. The baseline is an ordered linked list written in Scala on
the `LinkedList` helper of Scalus (`scalus-design-patterns` 1.5.0), with the checks of the Aiken version of Anastasia
Labs ([aiken-design-patterns](https://github.com/Anastasia-Labs/aiken-design-patterns)): the Init consumes a nonce,
every mint is exact, and an insert spends exactly one list element
([LinkedListBaselineTest](bench/src/test/scala/smtt/bench/LinkedListBaselineTest.scala) checks each). Both designs run
as Plutus V3 scripts compiled by Scalus, on the same emulator with the same protocol parameters.

<!-- generated:comparison:start -->

### Measured against the list

The same workloads (200 spread inserts, 200 clustered inserts, 200 inserts mixed with 200 data
writes, in batches of 10 built from one snapshot) run on both, with reference scripts. The full
tables and the same runs with the scripts attached are in [docs/comparison.md](docs/comparison.md).

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/lookups-dark.svg">
  <img alt="Line chart on log scales of the requests to find where a key goes: SMTT grows with the logarithm of the keys, the list linearly" src="docs/img/lookups-light.svg">
</picture>

Modeled, not measured on a chain, and with no off-chain index for the list: finding where a key goes
costs SMTT lookups by asset that grow with the logarithm of the keys, and the list a listing of
every node, cheaper below about 1,000 keys; the list points past 10,000 keys are beyond what
Scalus's Blockfrost provider lists, since it stops at 10,000 UTxOs.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/contention-dark.svg">
  <img alt="Bar chart of the rejections of the mixed workload, by the kinds that collided, for SMTT at threshold 4 and the linked list" src="docs/img/contention-light.svg">
</picture>

The mixed workload (200 inserts and 200 data writes, batches of 10, SMTT at threshold 4): a data
write never collides with an insert in SMTT (0 against 13 in the list), while in the list it does
when it rewrites the node an insert needs.

At threshold 32 SMTT's inserts collide far more: 354 insert against insert in the mixed workload
against 14 in the list, and 658 against 71 rejections in the spread inserts, since 200 keys fill
only a few intervals; at threshold 4 it is 29 and 157. The list is also cheaper per insert (0.25 ADA
against 0.38 to 0.44 ADA for SMTT, splits included). What SMTT brings, measured here: data writes
never wait for inserts, and a used name stays reserved for 0.22 ADA at threshold 32 against 1.38 ADA
for a list node; and, modeled, finding where to insert without an indexer stays cheap above about
1,000 keys.

<!-- generated:comparison:end -->

## Use cases

Each example is an App with its client and its tests, under `src/main/scala/smtt/example/`.

| Example | Burn mode | What it shows |
| --- | --- | --- |
| [Signed vouchers](src/main/scala/smtt/example/voucher/) | `Tombstone` | an authority signs vouchers off-chain and a treasury pays each one at most once, even after its receipt is burned |
| Anti-replay registry | `Tombstone` | a key's owner records each nonce it uses (signed intents, order ids), and a nonce can never be used twice |
| Expiring names | `Recycle` | handles are registered until a deadline; after it anyone may burn one, and it can be registered again |
| Accounts | `Tombstone` | one piece of state per user holds a balance, updated in parallel by its owner |
| Certificates | `Disabled` | an issuer mints a certificate to the subject's wallet, where it stays verifiable by its name |

## Benchmarks

The text and the charts below, like the measurements against the list above, are written by `task bench` from the
measurements on the Scalus emulator.

<!-- generated:costs:start -->

### Costs

Measured on the Scalus emulator with the mainnet protocol parameters that Scalus 1.5.0 ships, with
every script read from a reference UTxO deployed once, as on mainnet, and the example contract as
App. [docs/benchmarks.md](docs/benchmarks.md) has every number, the pool sizes, the method, the same
operations with the scripts attached to each transaction, and what deploying the scripts costs; the
raw numbers are in [docs/benchmarks.csv](docs/benchmarks.csv).

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/fees-dark.svg">
  <img alt="Bar chart of the fee of each SMTT operation with reference scripts, from 0.24 to 0.86 ADA" src="docs/img/fees-light.svg">
</picture>

With reference scripts most operations cost 0.24 to 0.40 ADA; the add and the split of a pool near
256 addresses cost 0.86 and 0.84 ADA, because the pool travels in the transaction.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/img/name-cost-dark.svg">
  <img alt="Bar chart of the ADA a used name keeps locked: 0.22 in SMTT with the tombstone, 1.40 without it, 1.38 in a linked list" src="docs/img/name-cost-light.svg">
</picture>

With the tombstone, a used name keeps only its 32 bytes in a pool and its share of the interval
locked (here at threshold 32; 0.73 ADA at threshold 4, 0.15 ADA at 256), against a whole UTxO
without it or in a linked list.

<!-- generated:costs:end -->

## Security

The scripts are tested transition by transition: every rule has a valid transaction and, for each way to break it,
a transaction that changes one thing and fails with that rule's message. On top of those, the attack suites in
[src/test/scala/smtt/attack/](src/test/scala/smtt/attack/) build the transactions an attacker would send. A selection:

| Attack | What it tries |
| --- | --- |
| [the foreign policy cannot re-pair boundaries into intervals naming Minter to mint twice](src/test/scala/smtt/attack/ForeignPolicyAttackTest.scala) | creates a family whose Init names another tag policy, then rewrites its intervals to name Minter, so that it verifies and a name exists twice |
| [two Inits in one transaction cannot share one interval output](src/test/scala/smtt/attack/MinterAttackTest.scala) | creates two families whose Inits both point at one interval |
| [an add naming the interval output as its chunk output fails](src/test/scala/smtt/attack/MinterAttackTest.scala) | makes one output count as both the new tag and the interval written back |
| [an add authorized by Bob's own registered contract instead of App fails](src/test/scala/smtt/attack/MinterAttackTest.scala) | withdraws from a contract the attacker controls instead of App |
| [an add writing the interval back with a reference script fails](src/test/scala/smtt/attack/MinterAttackTest.scala) | attaches a large script to the interval, so every later add pays for its bytes |
| [an add putting a boundary-shaped token of another policy into the interval fails](src/test/scala/smtt/attack/MinterAttackTest.scala) | writes the interval back holding a third token that looks like a boundary, to confuse the next reader of the interval |
| [a split whose halves swap their pools fails](src/test/scala/smtt/attack/MinterAttackTest.scala) | splits so that each half holds the other's names, which would let them be minted again |
| [an add that only references the interval, never spending it, fails](src/test/scala/smtt/attack/LedgerAttackTest.scala) | reads the interval as a reference input, so its pool never records the name |
| [an interval offered as collateral is refused by the ledger](src/test/scala/smtt/attack/LedgerAttackTest.scala) | puts an interval up as collateral, so that a failing transaction would forfeit it |
| [a DRep registration of App's credential is refused by App](src/test/scala/smtt/attack/LedgerAttackTest.scala) | registers App's script credential as a DRep, a certificate App never meant to allow |
| [front-running: Bob registers App's stake credential first, and create still succeeds](src/test/scala/smtt/attack/LivenessAttackTest.scala) | registers App's stake credential before the family's creator does, to make the Init fail |
| [any split sweeps the junk sent to Index's address: an interval alone is protected](src/test/scala/smtt/attack/LivenessAttackTest.scala) | locks ADA at the intervals' address beside them; only a UTxO with two boundaries is protected, and any split may sweep the rest |
| [a parasitic family naming the treasury as App cannot add into it beside a redemption](src/test/scala/smtt/attack/VoucherAttackTest.scala) | creates a second family with the same App and adds into it in the same transaction as an honest add |
| [two vouchers in one transaction: a second chunk tag beside the first fails](src/test/scala/smtt/attack/VoucherAttackTest.scala) | mints the receipt of a second voucher beside the first, so the second is paid without its own add |
| [one payment cannot serve a redemption in one treasury and a reclaim in another](src/test/scala/smtt/attack/VoucherAttackTest.scala) | counts one output as the payment of two contracts |
| [a signature over another encoding of the same voucher fails](src/test/scala/smtt/attack/VoucherAttackTest.scala) | signs another encoding of the voucher, so that the same voucher would get a second name |

The property tests run random sequences of adds, splits and burns, in all three burn modes, and check four invariants
after every step, for every verified family:

1. At most one UTxO holds a given name at any time. In a `Disabled` or `Tombstone` family, a name that existed never
   exists again.
2. Every live tag sits at App's payment credential. That each tag was born at App in a transaction where App ran,
   and that every burn was authorized by the contract that held the tag, rests on the transition tests above.
3. The live intervals partition the name space, and each pool holds exactly the names currently minted in its interval
   (`Recycle`) or ever minted (`Disabled`, `Tombstone`).
4. The App and the Minter of a family never change after its Init.

The voucher example ran on the preprod testnet through Blockfrost, from the Init to a split, five redemptions and a
reclaim. The run then built a second redemption of a voucher already paid, without the client's check, and submitted
it: the node refused it in phase two, and the script that failed is the family's Minter (its bytes hash to the policy
id of the family). [docs/preprod-demo.md](docs/preprod-demo.md)
lists every transaction with its link on a public explorer. To report a vulnerability, see [SECURITY.md](SECURITY.md).

## Project status

SMTT is preliminary work. It is tested on the emulator, by the attack suites and the property tests above, and on
preprod, but it has not been audited: do not lock real value in a family before an audit. The API can change before a
1.0 release.

## License

Apache-2.0, see [LICENSE](LICENSE).
