# Writing an App

Every family of SMTT names one App when it is created, and keeps it for good: every chunk tag of
the family is born at App's address, in a transaction where App runs. A family is two scripts: Index, which
holds the intervals and their boundary tokens, and Minter, the family's policy, which mints and burns only
its tags. Together they guarantee that each name is minted at most once and lands at App; everything else is App's job: who may add an address, with which first value, who may
spend or burn a chunk, and what a chunk's datum means. This page lists what App must do so that the family keeps its
guarantees. Every App in `src/main/scala/smtt/example/` follows it, from `smtt.example.onchain.RamValidator`, where one
admin key decides everything, to `smtt.example.voucher.onchain.VoucherTreasury`, the voucher treasury of the README.

## Start from `SmttApp`

`smtt.onchain.SmttApp[P]` carries out the duties below that are the same for every App, and leaves the application's
rules to hooks: an App is a `@Compile object` that extends it, where `P` is the type of App's parameters, and is compiled
with `PlutusV3.compile(MyContract.validate)`. Every App of the examples is written on it.

```scala
@Compile
object MyContract extends SmttApp[MyParams], TagsStayAtApp[MyParams], HoldsOnlyChunks[MyParams]:
  inline def decode(params: Data): MyParams = params.to[MyParams]
  inline def minter(p: MyParams): PolicyId = p.minter
  inline def messages: AppMessages = AppMessages(certificate = "My: certificate refused", ...)
  inline def mayCreate(p: MyParams, self: Credential, name: ByteString, chunk: TxOut, redeemer: Data, tx: TxInfo) =
    tx.isSignedBy(p.admin)
  inline def mayBurn(...) = ...
  inline def mayUpdate(p: MyParams, name: ByteString, before: TxOut, after: TxOut, redeemer: Data, tx: TxInfo) = ...
```

What `SmttApp` does itself:

- `reward` finds the one tag minted or burned under `minter(p)`, quantity `1` or `-1`, and the one output (an add)
  or input (a burn) that holds it, then asks `mayCreate` or `mayBurn`; it refuses any output at App's payment
  credential that holds a token of another policy, or more than one tag of the family.
- `spend` lets a chunk go when its tag is burned in the same transaction; otherwise the tag comes back to one output
  at the same full address with the same tokens (its lovelace may change: a deposit or a withdrawal) and `mayUpdate`
  decides, or `mayLeave` decides whether it may go elsewhere, never into an output at App's payment credential that
  holds another tag of the family. A UTxO without a tag of the family is not a chunk, and `maySpendOther` decides
  (App's own funds, a payment someone sent there).
- A UTxO at App with more than one tag of the family is locked for good: Minter burns one tag per transaction, so
  its tags can never all be burned, and `spend` refuses it. `SmttApp` refuses to create one whenever App runs, but
  a transaction where App does not run (a holder paying two tags it owns back to App in one output) can still make
  one: pay each tag to App in its own output.
- `certify` accepts only the registration of App's stake credential; every other purpose fails.

What is still App's: the meaning of the redeemer and the datum, who may add or burn which name, and the staking part
of a new chunk (`chunk.address`). A hook may fail with its own message or return `false`; `SmttApp` then fails with
the message `messages` gives for that refusal, so the refusals read as App's own. `TagsStayAtApp` and `HoldsOnlyChunks`
answer `mayLeave` and `maySpendOther` with `false`.

Every member of `SmttApp` and every hook is `inline`: Scalus resolves each hook in the object at compile time, there
is no dispatch on-chain. Three limits of the Scalus plugin (1.5.0) shape it. `SmttApp` does not extend
`DataParameterizedValidator`: the plugin would add failing purposes to the object, which clash with its own. A hook
cannot have a default body in `SmttApp`: an inline one is final, and a non-inline one is linked to a module that does
not exist, which is why the defaults are mixins. `messages` is `inline` too: read as a `val` from the nested inline
methods, it makes the plugin look for the object itself as a value, which it cannot link. A plain `def` of the object
that a hook calls is fine, as the treasury's `redeems` shows.

## One script for spend, reward and certify

App is one Plutus V3 script, and its hash is two credentials at once:

- the payment credential of the address where the chunks live, so App's spend purpose runs whenever a chunk is spent;
- the stake credential whose withdrawal authorizes every add and every burn, so App's reward purpose runs in each of
  them.

Minter checks only that the transaction withdraws from the stake credential `Script(h)` of the App named in
the interval datum. An App split in two scripts, one to hold the chunks and one to authorize, is not possible: the hash
in the datum is both.

App is applied to the policy id of its family, Minter's, so it knows which tokens are its chunks. There is no cycle: Index's id
depends on the seed and the rules of the family (`FamilyRules`: the threshold and the burn mode), Minter's on Index's id and
the same rules, and neither on App. `SmttClient.forNewFamily` takes App as a function of Minter's policy id and applies it in that order:

```scala
val client = SmttClient.forNewFamily(provider, seed, FamilyRules(threshold = 32, burn = Burn.Tombstone),
  app = policy => MyContract.applied(MyParams(policy)).script, sponsor = sponsor, signer = signer)
```

## Authorize adds and burns in `reward`

The reward purpose of App is the gate of the family. In an add, it decides who may add the address and with which
datum; in a burn, whether the chunk may go. It sees the whole transaction:

- `tx.mint` tells it which address is added or burned: under Minter, the tag name is the 32 byte name itself
  (`smtt.onchain.Names.chunkName`), quantity `1` in an add and `-1` in a burn.
- The new chunk is the output that holds that token; in an add Minter has already checked that it sits at
  App's payment credential.
- The redeemer of the withdrawal is App's own type: `SmttClient` passes `AppAuth.redeemer`, and
  `AppAuth.signers` and `AppAuth.extra` add the signatures and the steps App wants (a payment, for example).

An App whose reward accepts everything lets anyone add any address with any datum, and burn any chunk App holds.

Do not read the amount of the withdrawal, and never require it to be zero. The ledger accepts a withdrawal only of the
account's whole reward balance, and anyone can make that balance more than zero (by naming App's credential as the
reward account of a stake pool, for example). `SmttClient` reads the balance before each add and burn and withdraws
it; the sponsor of the transaction keeps it with the change.

## Refuse every certificate but App's own registration

The add and the burn withdraw from App's stake credential, so the credential must stay registered. App's certify purpose
must accept the registration of its own credential (with its deposit) and refuse everything else:

- a deregistration would block every later add and burn, and whoever sends it takes the deposit;
- a delegation, or a registration as a DRep, ties App's credential to someone else's choice.

The registration itself needs no check: a script runs only for a certificate of its own credential. Anyone may
register App's credential before the family exists; `SmttClient.create` reads the account and then leaves the
registration out.

## Check the tag on every chunk App accepts

Anyone can pay to App's address, with any datum. A UTxO there is a chunk of the family only if it holds a chunk tag of
the family's policy, quantity 1: check it with `value.hasNft(minter, Names.chunkName(k))` on every input App treats
as a chunk, and on every UTxO it reads as one (a reference input included). A datum that looks right proves nothing.

## Refuse the tokens of a parasitic family

Anyone can create another family that names an existing App: the Init checks nothing about App. App's reward purpose runs
once per transaction that withdraws from its credential, so it runs for every family that adds or burns in that
transaction, its own and any parasite beside it. App must therefore look for the add or the burn under its own
`minter` (`tx.mint.hasOnly(minter, name, 1)` and the like), never just at "a chunk name", and refuse any output
at its address that holds a foreign token, or a parasite's chunk lands there under App's authority. The voucher
treasury does both: its receipt must hold exactly its own tag, and every other output at its address must be its
lovelace-only funds output (an attack test adds a parasite's chunk into it beside a redemption, and the treasury
refuses it).

A consumer that trusts a family checks the other way round too: that App's parameter is the policy id of that family,
so App serves that family and no other.

## Verify a family before using it

Index cannot check on-chain the Minter its `Init` writes into the root interval: Minter's id depends on Index's, so Index cannot
know it. Anyone can therefore create a family under an honest Index whose interval names another policy, one that mints
what it likes. No transaction after the `Init` can change an interval's `minter` or `app`, whatever policy
the interval names: Index's `Split` copies both into its halves, and every other spend of an interval, which Index accepts only
beside a mint under the policy the interval names, must write the one interval back at the same full address with the
same boundaries, `app` and `minter` (`Index: interval changed beyond its pool`). So the root interval read
today says what the `Init` wrote, verification is sound, and a family is correct exactly when its `Init` was: nothing
after the `Init` can make it incorrect, not even its creator. A client checks it before it uses a family, from the root interval (the one holding Index's boundary `0`):

- the threshold is between 4 and `SmttOffchain.maxThreshold`;
- the interval sits at Index's address and holds exactly two boundaries of Index;
- its `minter` is Minter applied to Index's id and the same rules, so the burn mode is the expected one;
- its `app` is the hash of the expected App.

`SmttClient` does this for you: `create` verifies the family right after its `Init`, and `SmttClient.attach` takes
the parameters of an existing family and App, verifies it and returns a client, or `SmttError.Unverified` with the
reason. A client that has not verified its family refuses every add, burn and update with `SmttError.Unverified`:

```scala
val attached: Future[Either[SmttError, SmttClient]] = SmttClient.attach(provider, seed,
  FamilyRules(threshold = 32, burn = Burn.Tombstone), app = policy => MyContract.applied(MyParams(policy)).script, sponsor = sponsor,
  signer = signer)
```

## Never let a chunk tag leave App, unless the application means it

The guarantee "every chunk was born at App" says where a tag started, not where it is. App's spend purpose decides where
a chunk goes, and it must keep the tag at App unless the application wants otherwise:

- a spend that continues the chunk writes it back to one output at the same full address, with the same tokens
  (`SmttApp` compares the address whole and the value without its lovelace);
- a spend that ends the chunk burns its tag in the same transaction (in a family whose mode is not `Disabled`).

Once a tag sits elsewhere, the holder decides: a burn is authorized by the contract that holds the tag, so a tag sent
to another script can be burned by that script's rules. A `Disabled` family never frees its min-ADA.

## Choose the burn mode

The burn mode is a parameter of the family (`FamilyRules.burn`, in the parameters of both Index and Minter), fixed by its policy ids:

- `Disabled`: a tag is never burned, so once minted it exists forever (certificates, attestations).
- `Tombstone`: a burn destroys the tag and returns its min-ADA, and the name stays in its interval's pool, so it can
  never be minted again (names used once: vouchers, nonces).
- `Recycle`: a burn also removes the name from its interval's pool, so a new tag with that name can be minted later,
  by an add that App authorizes; the burned token itself is gone for good. The burn spends the interval, so it waits in
  line with the adds into the same interval.

In a `Recycle` family, a name that was burned is free again, and the next add of it is App's to authorize like any
other: rules about who may take it back (an expiry, a priority for the last holder) belong to App's reward purpose. An App
that relies on a name being used once, as the voucher treasury does, must be the App of a `Tombstone` family.

## Several contracts behind one App: a router

A family names one App, fixed at `Init`. An application that needs several contracts (one per role, or contracts added
later) puts a small router in front of them instead:

- the router is App: tags are born at its address and its reward authorizes every add and burn;
- its reward accepts an add only when one of the contracts it routes to also runs in the same transaction (a
  withdrawal from that contract's stake credential, of any amount, the same coupling Minter uses with App), and that
  contract decides the rest;
- its spend moves a chunk, tag included, to the contract the application assigns it to, which keeps it from then on.

The list of routed contracts lives in the router, as a parameter or in a datum it governs, so it can grow after
`Init`, which a list in the interval datum could not. The family is then as safe as the weakest routed contract:
that is the application's choice, made in one place.

## The chunk's staking part

Minter checks only the payment credential of the new chunk. `SmttOffchain.add` writes the chunk at App's
enterprise address, but another sponsor may give it a staking part of their own (a pointer included) and stake its
min-ADA. When that matters to App, its reward requires the whole address of the chunk output. The voucher treasury does:
its receipts sit at its enterprise address.

## The rest of the transaction

- Undefined purposes fail: `SmttApp.validate` runs the reward, spend and certify purposes and ends every other one
  with `fail("SmttApp: purpose refused")`, so an App on it never runs for a vote or a proposal.
- The reward purpose runs once per transaction, the spend purpose once per input. A rule about the whole transaction
  (who signed, what was paid) belongs in the reward; a rule about one chunk, in the spend.
- One transaction adds or burns one address. A payment App requires should be tied to it (the voucher treasury tags its
  payments with the inline datum `k`), so one output cannot serve two obligations in two families.
