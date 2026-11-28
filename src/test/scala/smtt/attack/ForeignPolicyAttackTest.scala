package smtt.attack

import org.scalatest.funsuite.AnyFunSuite
import scalus.cardano.ledger.*
import scalus.cardano.onchain.plutus.prelude.List as OnchainList
import scalus.uplc.builtin.Data.toData
import smtt.IntervalIdentityTest.{Changed, Foreign}
import smtt.TagFixture.*
import smtt.offchain.Verification
import smtt.onchain.{IntervalDatum, Names}

/** A family whose Init named a foreign tag policy X never verifies, and X cannot make it look
  * honest afterwards: Index keeps every interval's contract and tag policy outside its own Split.
  */
class ForeignPolicyAttackTest extends AnyFunSuite:

  test("a family born with a foreign tag policy cannot rewrite its root to name Minter") {
    val f = Foreign()
    val v = contractOf(f.o).script
    assert(Verification.check(f.o, v, Some(f.root)).isLeft, "refused right after the Init")
    val honest = IntervalDatum(OnchainList.Nil, v.scriptHash, f.o.policyId).toData
    submitFails(f.provider, f.rewrite(Seq(f.root), Seq(f.withDatum(f.root, honest))), Changed)
    assert(Verification.check(f.o, v, Some(f.root)).isLeft, "still refused")
  }

  test("the foreign policy cannot re-pair boundaries into intervals naming Minter to mint twice") {
    val f = Foreign()
    val v = contractOf(f.o).script
    val (left, right) = f.split()
    val m = Names.MaxAddress / 2
    val honest = IntervalDatum(OnchainList.Nil, v.scriptHash, f.o.policyId).toData
    val addr = left.output.address
    val repaired = Seq(
      Output(
        addr,
        Value.lovelace(left.output.value.coin.value) + f.boundary(0) + f.boundary(Names.MaxAddress),
        honest
      ),
      Output(
        addr,
        Value.lovelace(right.output.value.coin.value) + f.boundary(m) + f.boundary(m + 1),
        honest
      )
    )
    submitFails(f.provider, f.rewrite(Seq(left, right), repaired), Changed)
    assert(Verification.check(f.o, v, Some(f.root)).isLeft, "the family never verifies")
  }
