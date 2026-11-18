package scholarchain.storage.preflight

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** 128-bit fingerprint of an ID: the first 16 bytes of SHA-256 of its UTF-8 bytes. Two different
  * IDs share a fingerprint only on a SHA-256 prefix collision (probability far below 1e-20 for a
  * few million IDs), so sets keyed by fingerprints stay exact in practice while using about 40
  * bytes per ID instead of a String.
  */
final class Fingerprinter:
  private val md = MessageDigest.getInstance("SHA-256")

  def apply(id: String): (Long, Long) =
    val d = md.digest(id.getBytes(StandardCharsets.UTF_8))
    def long(off: Int): Long =
      var v = 0L
      var i = 0
      while i < 8 do
        v = (v << 8) | (d(off + i) & 0xffL)
        i += 1
      v
    (long(0), long(8))

/** Open-addressing map from 128-bit fingerprints to an Int, growing at load factor 0.5. */
final class FingerprintMap(initialCapacity: Int = 1 << 16):
  private var capacity = Integer.highestOneBit(math.max(16, initialCapacity) - 1) << 1
  private var his = new Array[Long](capacity)
  private var los = new Array[Long](capacity)
  private var vals = new Array[Int](capacity)
  private var used = new Array[Boolean](capacity)
  private var count = 0

  def size: Int = count

  private def slot(
      hi: Long,
      lo: Long,
      cap: Int,
      h: Array[Long],
      l: Array[Long],
      u: Array[Boolean]
  ): Int =
    var i = (java.lang.Long.hashCode(hi ^ (lo * 0x9e3779b97f4a7c15L)) & 0x7fffffff) & (cap - 1)
    while u(i) && !(h(i) == hi && l(i) == lo) do i = (i + 1) & (cap - 1)
    i

  private def grow(): Unit =
    val cap2 = capacity << 1
    val h2 = new Array[Long](cap2)
    val l2 = new Array[Long](cap2)
    val v2 = new Array[Int](cap2)
    val u2 = new Array[Boolean](cap2)
    var i = 0
    while i < capacity do
      if used(i) then
        val j = slot(his(i), los(i), cap2, h2, l2, u2)
        h2(j) = his(i)
        l2(j) = los(i)
        v2(j) = vals(i)
        u2(j) = true
      i += 1
    capacity = cap2
    his = h2
    los = l2
    vals = v2
    used = u2

  def get(key: (Long, Long)): Option[Int] =
    val i = slot(key._1, key._2, capacity, his, los, used)
    Option.when(used(i))(vals(i))

  /** Sets the value; returns the previous value, if any. */
  def put(key: (Long, Long), value: Int): Option[Int] =
    if (count + 1) * 2 > capacity then grow()
    val i = slot(key._1, key._2, capacity, his, los, used)
    val prev = Option.when(used(i))(vals(i))
    if !used(i) then
      used(i) = true
      his(i) = key._1
      los(i) = key._2
      count += 1
    vals(i) = value
    prev

  /** Calls `f` with every value. */
  def foreachValue(f: Int => Unit): Unit =
    var i = 0
    while i < capacity do
      if used(i) then f(vals(i))
      i += 1
