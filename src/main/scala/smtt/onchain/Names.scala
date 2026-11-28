package smtt.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*
import scalus.uplc.builtin.Builtins.*
import scalus.uplc.builtin.ByteString

/** Asset names of a family: 32 bytes, a big-endian unsigned integer. The boundaries of the
  * intervals are names of Index, the tags names of Minter, so the two
  * kinds never share a policy and need no namespace.
  */
@Compile
object Names:
  /** The length in bytes of every name. */
  val Width: BigInt = BigInt(32)

  /** The largest name, 2^256 - 1: written as 32 bytes of `0xff` because the on-chain BigInt has
    * no `pow`.
    */
  val MaxAddress: BigInt = byteStringToInteger(
    true,
    ByteString.fromHex("ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff")
  )

  /** The 32 byte big-endian form of `n`; fails unless `0 <= n <= MaxAddress`. */
  def encode(n: BigInt): ByteString =
    require(n >= BigInt(0) && n <= MaxAddress, "Name: out of range")
    integerToByteString(true, Width, n)

  /** The number a 32 byte big-endian string encodes; fails on any other length. */
  def decode(b: ByteString): BigInt =
    require(lengthOfByteString(b) === Width, "Name: wrong length")
    byteStringToInteger(true, b)

  /** The asset name, under Index, of the boundary at `n`. */
  def boundaryName(n: BigInt): ByteString = encode(n)

  /** The asset name, under Minter, of the tag of the encoded address `k`: `k` itself; fails unless
    * it is 32 bytes.
    */
  def chunkName(k: ByteString): ByteString =
    require(lengthOfByteString(k) === Width, "Name: wrong length")
    k

  /** Whether `name` is 32 bytes long, the length of every name of a family. */
  def isName(name: ByteString): Boolean = lengthOfByteString(name) === Width
