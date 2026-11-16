package scholarchain.entityresolutionllm.cache

import java.nio.charset.StandardCharsets
import java.nio.channels.FileChannel
import java.nio.file.{
  AtomicMoveNotSupportedException,
  Files,
  Path,
  StandardCopyOption,
  StandardOpenOption
}

import scala.util.control.NonFatal

import scholarchain.entityresolution.adjudication.{
  AdjudicationCacheKey,
  AdjudicationPort,
  AdjudicationReply,
  AdjudicationRequest
}

/** One cached adjudication response.
  *
  * It holds the four cache-key components, the request's pair and model, the raw response text
  * (constrained by the strict response schema, which has no free-text field), and the digest the
  * server reported. It never holds an evaluation label, a score, a feature, or a decision.
  */
final case class CacheEntry(
    format: String,
    cacheKeyId: String,
    inputHash: String,
    promptVersion: String,
    modelDigest: String,
    policyVersion: String,
    model: String,
    entityKind: String,
    leftId: String,
    rightId: String,
    rawResponse: String,
    servedModelDigest: String
) derives upickle.default.ReadWriter

object CacheEntry:
  val Format = "er-adjudication-cache-v1"

/** The adjudication cache store: one JSON file per cache key under the configured directory,
  * `<dir>/<first two hex digits of the key ID>/<key ID>.json`.
  *
  * A file is written to a temporary name in the same directory, forced to disk, and then moved into
  * place atomically, so a reader sees either no entry or a complete one. An entry is read back only
  * when all four key components (input hash, prompt version, model digest, policy version) and the
  * pair equal the request's; anything else is a [[CacheStoreError]], never a silent miss.
  */
final class AdjudicationCacheStore(val dir: Path):

  def pathOf(key: AdjudicationCacheKey): Path =
    val id = key.id
    dir.resolve(id.take(2)).resolve(id + ".json")

  /** The cached entry of `request`, None when there is none. */
  def get(request: AdjudicationRequest): Either[CacheStoreError, Option[CacheEntry]] =
    val p = pathOf(request.cacheKey)
    if !Files.exists(p) then Right(None)
    else
      val parsed =
        try Right(upickle.default.read[CacheEntry](Files.readString(p, StandardCharsets.UTF_8)))
        catch case NonFatal(e) => Left(CacheStoreError(p, s"unreadable entry: ${e.getMessage}"))
      parsed.flatMap { e =>
        val k = request.cacheKey
        val expected = Vector(
          "format" -> (e.format, CacheEntry.Format),
          "cacheKeyId" -> (e.cacheKeyId, k.id),
          "inputHash" -> (e.inputHash, k.inputHash),
          "promptVersion" -> (e.promptVersion, k.promptVersion),
          "modelDigest" -> (e.modelDigest, k.modelDigest),
          "policyVersion" -> (e.policyVersion, k.policyVersion),
          "entityKind" -> (e.entityKind, request.entityKind.toString),
          "leftId" -> (e.leftId, request.leftId),
          "rightId" -> (e.rightId, request.rightId)
        ).collect { case (name, (got, want)) if got != want => name }
        if expected.nonEmpty then
          Left(CacheStoreError(p, s"entry does not match the request: ${expected.mkString(", ")}"))
        else Right(Some(e))
      }

  /** Writes the response of `request` (durably, before the caller uses it). */
  def put(
      request: AdjudicationRequest,
      rawResponse: String,
      servedDigest: String
  ): Either[CacheStoreError, Path] =
    val k = request.cacheKey
    val entry = CacheEntry(
      CacheEntry.Format,
      k.id,
      k.inputHash,
      k.promptVersion,
      k.modelDigest,
      k.policyVersion,
      request.model,
      request.entityKind.toString,
      request.leftId,
      request.rightId,
      rawResponse,
      servedDigest
    )
    val target = pathOf(k)
    try
      Files.createDirectories(target.getParent)
      val tmp = Files.createTempFile(target.getParent, ".tmp-", ".json")
      try
        val ch =
          FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
        try
          ch.write(
            java.nio.ByteBuffer.wrap(
              (upickle.default.write(entry, indent = 2) + "\n").getBytes(StandardCharsets.UTF_8)
            )
          )
          ch.force(true)
        finally ch.close()
        try Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE)
        catch
          case _: AtomicMoveNotSupportedException =>
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        Right(target)
      finally Files.deleteIfExists(tmp)
    catch case NonFatal(e) => Left(CacheStoreError(target, s"write failed: ${e.getMessage}"))

  /** Every entry file under the directory (sorted), for reports. */
  def entryFiles: Vector[Path] =
    if !Files.isDirectory(dir) then Vector.empty
    else
      val s = Files.walk(dir)
      try
        import scala.jdk.CollectionConverters.*
        s.iterator.asScala
          .filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(".json"))
          .filterNot(_.getFileName.toString.startsWith("."))
          .toVector
          .sortBy(_.toString)
      finally s.close()

final case class CacheStoreError(path: Path, message: String):
  override def toString: String = s"$path: $message"

/** Raised when the cache store fails; the run stops instead of calling the model again. */
final class CacheStoreFailure(val error: CacheStoreError) extends RuntimeException(error.toString)

/** An adjudication port that serves cached responses and otherwise asks `inner`.
  *
  *   - A key that is cached is answered from the cache; `inner` (the model) is never called for it.
  *   - A response from `inner` is written to the store before it is returned (used).
  *   - An unavailable reply is not cached (a later run may try again).
  *   - A store failure (unreadable or mismatched entry, failed write) raises [[CacheStoreFailure]].
  */
final class CachingAdjudicationPort(store: AdjudicationCacheStore, inner: AdjudicationPort)
    extends AdjudicationPort:

  private var hits = 0
  private var misses = 0

  def cacheHits: Int = synchronized(hits)
  def cacheMisses: Int = synchronized(misses)

  def adjudicate(request: AdjudicationRequest): AdjudicationReply = synchronized {
    store.get(request) match
      case Left(err)      => throw new CacheStoreFailure(err)
      case Right(Some(e)) =>
        hits += 1
        AdjudicationReply.Responded(e.rawResponse, e.servedModelDigest)
      case Right(None) =>
        misses += 1
        inner.adjudicate(request) match
          case r @ AdjudicationReply.Responded(raw, digest) =>
            store.put(request, raw, digest) match
              case Left(err) => throw new CacheStoreFailure(err)
              case Right(_)  => r
          case u: AdjudicationReply.Unavailable => u
  }
