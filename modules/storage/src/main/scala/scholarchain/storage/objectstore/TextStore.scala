package scholarchain.storage.objectstore

import java.nio.file.{Path, Paths}

import scholarchain.core.config.{ScholarChainConfig, SubsetSource}
import scholarchain.core.ids.{IdFormats, TextHash}
import scholarchain.core.storage.{BucketRole, S3Location, VectorMetadataV2Contract}
import scholarchain.storage.embedding.SemanticTextObject

/** Port: semantic texts read by their s3-vectors-metadata-v2 `textKey` (the RAG-bucket object key;
  * never a bucket or URI).
  *
  * Semantics: the key must pass the v2 `textKey` rules (no `s3://`, no known bucket name, the
  * semantic text layout, file name = text hash); the object must exist and decode as a semantic
  * text object; the decoded text's SHA-256 must equal `expectedTextHash` (the vector's metadata).
  * Any failure is `Left`; no text is returned unverified.
  */
trait TextStore:
  def read(textKey: String, expectedTextHash: String): Either[String, String]

object TextStore:

  /** Texts in the RAG bucket of `objects` (S3: the bucket comes from `storage.ragBucket`; local:
    * the role directory `rag/` of a local object root). The object store also checks the bytes
    * against the recorded `sc-sha256`.
    */
  def overObjects(objects: ObjectStore, knownBuckets: Set[String]): TextStore =
    new TextStore:
      def read(textKey: String, expectedTextHash: String): Either[String, String] =
        val keyErrors =
          if expectedTextHash == null || !IdFormats.TextHashForm.matches(expectedTextHash) then
            Vector("expected text hash must be sha256:<64 hex>")
          else
            VectorMetadataV2Contract
              .validateTextKey(textKey, None, expectedTextHash, knownBuckets)
              .map(_.message)
        if keyErrors.nonEmpty then Left(s"textKey refused: ${keyErrors.mkString("; ")}")
        else
          objects.get(S3Location(BucketRole.RAG, textKey)).flatMap {
            case None    => Left(s"text $textKey is absent")
            case Some(o) =>
              SemanticTextObject
                .decode(o.byteArray)
                .left
                .map(e => s"text $textKey: $e")
                .flatMap(t =>
                  if TextHash.of(t) == expectedTextHash then Right(t)
                  else Left(s"text $textKey: its SHA-256 differs from the vector's textHash")
                )
          }

  /** The role directory name of RAG objects in a local object root. */
  val LocalRagDir: String = BucketRole.RAG.toString.toLowerCase(java.util.Locale.ROOT)

  /** Texts under a local RAG root (`vectorSubset.serving.textLocalRoot`): the `rag/` role directory
    * of a [[LocalObjectBackend]] root (for example the Phase 8 `objects/rag`). Refused unless the
    * root's last segment is `rag`.
    */
  def local(
      textLocalRoot: Path,
      knownBuckets: Set[String],
      retry: scholarchain.core.config.RetryPolicy
  ): Either[String, TextStore] =
    val root = textLocalRoot.toAbsolutePath.normalize
    if root.getFileName == null || root.getFileName.toString != LocalRagDir || root.getParent == null
    then Left(s"the local text root must be the '$LocalRagDir' directory of a local object root")
    else Right(overObjects(LocalObjectBackend.store(root.getParent, retry)._1, knownBuckets))

  /** The text store from configuration: LOCAL reads `vectorSubset.serving.textLocalRoot`; S3 reads
    * the RAG bucket through `s3Objects` (by default the live S3 object store).
    */
  def open(
      config: ScholarChainConfig,
      s3Objects: () => Either[String, ObjectStore] = () => Left("no object store")
  ): Either[String, TextStore] =
    val buckets = config.storage.targets.ragBucket.toSet
    config.vectorSubset.serving.source match
      case SubsetSource.LOCAL =>
        local(Paths.get(config.vectorSubset.serving.textLocalRoot), buckets, config.storage.retry)
      case SubsetSource.S3 => s3Objects().map(overObjects(_, buckets))

  /** [[open]] with the live S3 object store for the S3 source. */
  def openLive(config: ScholarChainConfig): Either[String, TextStore] =
    open(
      config,
      () =>
        S3ObjectBackend
          .store(config.storage, config.emulator)
          .left
          .map(_.map(_.message).mkString("; "))
    )
