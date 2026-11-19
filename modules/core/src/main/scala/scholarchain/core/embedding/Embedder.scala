package scholarchain.core.embedding

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

import upickle.default.ReadWriter

/** How the provider should treat the texts: `document` for corpus texts, `query` for queries
  * (Voyage `input_type`).
  */
enum EmbeddingInputType derives ReadWriter:
  case DOCUMENT, QUERY

  /** The provider API value: `document` or `query`. */
  def apiName: String = toString.toLowerCase(java.util.Locale.ROOT)

/** The vectors of one successful request, in input order, and the provider-reported token usage
  * (Voyage `usage.total_tokens`). Vectors are immutable arrays.
  */
final case class EmbeddingBatch(vectors: Vector[IArray[Float]], totalTokens: Long)

/** A failed request. Reasons never contain an input text, a key, or an authorization header.
  *
  *   - Transient: worth retrying with backoff (HTTP 429, 5xx, timeouts, connection resets).
  *     `retryAfterMs` is the provider's hint, when it sent one.
  *   - Permanent: retrying cannot help (other 4xx, malformed responses, wrong vector count or
  *     dimension).
  */
enum EmbeddingFailure:
  case Transient(reason: String, retryAfterMs: Option[Long])
  case Permanent(reason: String)

  /** The reason of either case. */
  def message: String = this match
    case Transient(r, _) => r
    case Permanent(r)    => r

  def isTransient: Boolean = this match
    case _: Transient => true
    case _            => false

/** The embedding port (pure interface; no HTTP in core). Adapters live outside core: the Voyage
  * adapter in `rag` (Phase 8), the Bedrock adapter in Phase 9.
  *
  * Contract: `embed` makes at most one provider request; on success it returns exactly one vector
  * per input text, in input order, each of length [[dimension]], all finite, with the
  * provider-reported token usage; adapters check this with [[Embedder.checkBatch]] before
  * returning. It never retries (the batch runner does), never logs texts or keys, and never puts a
  * key in a failure reason, exception message, or `toString`.
  */
trait Embedder:
  /** The embedding model version every vector key and vector metadata entry records. */
  def embeddingModelVersion: String

  /** Vector length. */
  def dimension: Int

  def embed(
      texts: Vector[String],
      inputType: EmbeddingInputType
  ): Either[EmbeddingFailure, EmbeddingBatch]

object Embedder:
  /** Checks a provider response against its request: one vector per input, each of `dimension`
    * finite values, and non-negative token usage. A violation is a Permanent failure whose reason
    * names counts only.
    */
  def checkBatch(
      inputCount: Int,
      dimension: Int,
      batch: EmbeddingBatch
  ): Either[EmbeddingFailure, EmbeddingBatch] =
    if batch == null || batch.vectors == null then
      Left(EmbeddingFailure.Permanent("response carries no vectors"))
    else if batch.vectors.size != inputCount then
      Left(
        EmbeddingFailure.Permanent(
          s"response carries ${batch.vectors.size} vectors for $inputCount inputs"
        )
      )
    else if batch.totalTokens < 0 then
      Left(EmbeddingFailure.Permanent("response reports negative token usage"))
    else
      batch.vectors.zipWithIndex.collectFirst {
        case (v, i) if (v.asInstanceOf[AnyRef] eq null) || v.length != dimension =>
          val n = if v.asInstanceOf[AnyRef] eq null then 0 else v.length
          EmbeddingFailure.Permanent(s"vector $i has $n values, expected $dimension")
        case (v, i) if v.exists(x => x.isNaN || x.isInfinite) =>
          EmbeddingFailure.Permanent(s"vector $i has a non-finite value")
      } match
        case Some(f) => Left(f)
        case None    => Right(batch)

/** Deterministic, network-free embedder for tests and the `fake` provider. The vector of a text is
  * the unit-length expansion of SHA-256 of the text (counter mode), so equal texts get equal
  * vectors regardless of input type, and different texts get unrelated vectors. Token usage is
  * `ceil(characters / charsPerToken)` per text.
  *
  * @param embeddingModelVersion
  *   must start with `fake:` ([[scholarchain.core.config.EmbeddingConfig.embeddingModelVersion]]
  *   for the FAKE provider), so fake vectors never share a key with real vectors.
  */
final class HashingEmbedder(
    val embeddingModelVersion: String,
    val dimension: Int,
    charsPerToken: Int
) extends Embedder:
  require(embeddingModelVersion.startsWith("fake:"), "a fake embedder's model version starts fake:")
  require(dimension >= 1, "dimension must be >= 1")
  require(charsPerToken >= 1, "charsPerToken must be >= 1")

  private def vectorOf(text: String): IArray[Float] =
    val seed = text.getBytes(StandardCharsets.UTF_8)
    val out = new Array[Float](dimension)
    var i = 0
    var block = 0
    while i < dimension do
      val d = MessageDigest.getInstance("SHA-256")
      d.update(ByteBuffer.allocate(4).putInt(block).array())
      d.update(seed)
      val bytes = d.digest()
      var j = 0
      while j + 1 < bytes.length && i < dimension do
        val v = ((bytes(j) & 0xff) << 8) | (bytes(j + 1) & 0xff)
        out(i) = (v.toFloat / 65535.0f) * 2.0f - 1.0f
        i += 1
        j += 2
      block += 1
    val norm = math.sqrt(out.map(x => x.toDouble * x).sum)
    if norm > 0 then
      var k = 0
      while k < dimension do
        out(k) = (out(k) / norm).toFloat
        k += 1
    IArray.unsafeFromArray(out)

  def embed(
      texts: Vector[String],
      inputType: EmbeddingInputType
  ): Either[EmbeddingFailure, EmbeddingBatch] =
    if texts == null || texts.isEmpty then Left(EmbeddingFailure.Permanent("no input texts"))
    else if texts.exists(t => t == null || t.isEmpty) then
      Left(EmbeddingFailure.Permanent("an input text is empty"))
    else
      val tokens = texts.map(t => (t.length.toLong - 1L) / charsPerToken + 1L).sum
      Right(EmbeddingBatch(texts.map(vectorOf), tokens))

/** Spend arithmetic shared by the batch runner, its dry run, the run manifest, and the ledger. */
object EmbeddingCost:
  /** Estimated US dollars for `tokens` used by one account: tokens beyond the free allowance at the
    * price per million. This ignores tokens the account used outside ScholarChain.
    */
  def dollars(tokens: Long, freeAllowanceTokens: Long, pricePerMillionTokensUsd: Double): Double =
    math.max(0L, tokens - math.max(0L, freeAllowanceTokens)).toDouble *
      pricePerMillionTokensUsd / 1000000.0
