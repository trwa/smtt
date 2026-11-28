package smtt.onchain

import org.scalacheck.Gen
import org.scalatest.Assertion
import org.scalatest.funsuite.AnyFunSuite
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks
import scalus.uplc.builtin.ByteString

class NamesTest extends AnyFunSuite, ScalaCheckPropertyChecks:

  private val genAddress: Gen[BigInt] =
    Gen
      .choose(0, 31)
      .flatMap(n => Gen.listOfN(n + 1, Gen.choose(0, 255)))
      .map { bytes =>
        bytes.foldLeft(BigInt(0))((acc, b) => (acc << 8) + b)
      }
      .map(_.min(Names.MaxAddress))

  private def failsWith(message: String)(body: => Any): Assertion =
    val e = intercept[Throwable](body)
    assert(e.getMessage.contains(message), s"expected '$message' in '${e.getMessage}'")

  test("encode is 32 bytes big-endian, up to 2^256 - 1") {
    assert(Names.encode(BigInt(5)) == ByteString.fromHex("00" * 31 + "05"))
    assert(Names.MaxAddress == BigInt(2).pow(256) - 1)
    assert(Names.encode(Names.MaxAddress) == ByteString.fromHex("ff" * 32))
  }

  test("decode inverts encode") {
    forAll(genAddress)(n => assert(Names.decode(Names.encode(n)) == n))
  }

  test("encode rejects -1 and MaxAddress + 1") {
    failsWith("Name: out of range")(Names.encode(BigInt(-1)))
    failsWith("Name: out of range")(Names.encode(Names.MaxAddress + 1))
  }

  test("decode rejects a wrong length") {
    failsWith("Name: wrong length")(Names.decode(ByteString.fromHex("05")))
  }

  test("chunkName is the 32 byte name itself and rejects 31 or 33 bytes") {
    forAll(genAddress)(n => assert(Names.chunkName(Names.encode(n)) == Names.encode(n)))
    failsWith("Name: wrong length")(Names.chunkName(ByteString.fromHex("05" * 31)))
    failsWith("Name: wrong length")(Names.chunkName(ByteString.fromHex("05" * 33)))
  }

  test("isName holds for 32 bytes only") {
    forAll(genAddress)(n => assert(Names.isName(Names.boundaryName(n))))
    assert(!Names.isName(ByteString.fromHex("00" * 31)))
    assert(!Names.isName(ByteString.fromHex("00" * 33)))
  }
