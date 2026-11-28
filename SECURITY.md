# Security policy

## Reporting a vulnerability

Report a vulnerability privately, through GitHub's private vulnerability reporting: on the repository, open the
Security tab and choose "Report a vulnerability". Do not open a public issue, a pull request or a discussion for it.

A useful report says which script or which part of the client is affected, what an attacker can do with it, and how to
reproduce it: a transaction, or better a test against the Scalus emulator in the style of the suites in
`src/test/scala/smtt/attack/`.

## Scope

In scope:

- the on-chain scripts: Index, Minter, and the rules they enforce on every transition, and the base class
  `smtt.onchain.SmttApp` that every App inherits (the foreign-token refusal, keeping tags in place, `certify`);
- the client (`smtt.offchain`): the transactions it builds, the families it accepts, and what it checks before it
  uses them.

Out of scope: the example contracts under `src/main/scala/smtt/example/`, which are examples to read rather than
products (a flaw in one is still welcome as an ordinary issue), the benchmark code, and problems of Cardano, Scalus or
a chain provider themselves, which belong to their own projects.

## What to expect

SMTT is preliminary work by one maintainer and has not been audited, so there is no bounty. The report is answered in
the private advisory it opens, which is also where the fix is discussed. Once the problem is confirmed, a test that
reproduces the attack comes first, then the fix; both are published with the advisory, which credits the reporter
unless they ask not to be named.
