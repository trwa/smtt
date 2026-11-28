package smtt.onchain

import scalus.cardano.onchain.plutus.prelude.*
import scalus.cardano.onchain.plutus.v3.*
import scalus.uplc.builtin.Builtins.*
import scalus.uplc.builtin.ByteString

/** The pool of an interval: the strictly ascending list of 32 byte addresses already minted.
  * Same-length big-endian byte strings compare as numbers, so `lessThanByteString` orders them.
  */
@Compile
object Pool:
  /** Sorted insert; the caller guarantees `k` is absent. */
  def insert(k: ByteString, pool: List[ByteString]): List[ByteString] = pool match
    case List.Nil        => List.Cons(k, List.Nil)
    case List.Cons(h, t) =>
      if lessThanByteString(k, h) then List.Cons(k, pool)
      else List.Cons(h, insert(k, t))

  /** `pool` without `k`, order kept; the caller guarantees `k` is present. */
  def remove(k: ByteString, pool: List[ByteString]): List[ByteString] = pool.deleteFirst(k)

  /** Elements `<= m` and elements `> m`, order kept. */
  def partition(m: ByteString, pool: List[ByteString]): (List[ByteString], List[ByteString]) =
    pool match
      case List.Nil        => (List.Nil, List.Nil)
      case List.Cons(h, t) =>
        val (l, r) = partition(m, t)
        if lessThanByteString(m, h) then (l, List.Cons(h, r))
        else (List.Cons(h, l), r)
