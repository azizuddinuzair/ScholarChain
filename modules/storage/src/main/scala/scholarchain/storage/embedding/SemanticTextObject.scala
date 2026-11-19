package scholarchain.storage.embedding

import java.nio.charset.StandardCharsets

import scala.util.Try

import scholarchain.core.ids.TextHash
import scholarchain.core.semantic.SemanticDocument
import scholarchain.core.storage.S3Layout
import scholarchain.storage.objectstore.ObjectProvenance

/** The bytes stored at a semantic text key (s3-layout-v1, RAG bucket,
  * `texts/<index>/run_id=<graph run hex>/<sha256 hex>.json`): the JSON object
  * `{"textHash":"sha256:<hex>","renderedText":"<text>"}`, in that key order.
  *
  * The payload depends on the text only, so two documents with the same text in one index and graph
  * run (the key is the text hash) store identical bytes and the second put is Unchanged, never a
  * Conflict. Which entity a text describes lives in the vector metadata, not here.
  */
object SemanticTextObject:
  def encode(d: SemanticDocument): Array[Byte] =
    ujson
      .write(ujson.Obj("textHash" -> d.textHash, "renderedText" -> d.renderedText))
      .getBytes(StandardCharsets.UTF_8)

  /** The text, after checking the object's shape and that its hash is the text's SHA-256. */
  def decode(bytes: Array[Byte]): Either[String, String] =
    Try(ujson.read(new String(bytes, StandardCharsets.UTF_8))).toOption match
      case Some(o: ujson.Obj) if o.value.keySet == Set("textHash", "renderedText") =>
        (o.value("textHash"), o.value("renderedText")) match
          case (ujson.Str(h), ujson.Str(t)) if h == TextHash.of(t) => Right(t)
          case (ujson.Str(_), ujson.Str(_)) => Left("textHash is not the SHA-256 of renderedText")
          case _                            => Left("textHash and renderedText must be strings")
      case _ => Left("a semantic text object is a JSON object with textHash and renderedText")

  /** Provenance of the text object: the graph run it was rendered from, the template version, and
    * its fact file (`fact-files/run=<graph run hex>/<documentType>.jsonl`).
    */
  def provenance(d: SemanticDocument): Either[String, ObjectProvenance] =
    S3Layout
      .runHex(d.graphRunId)
      .left
      .map(_.map(_.message).mkString("; "))
      .map(hex =>
        ObjectProvenance(
          d.graphRunId,
          d.templateVersion,
          s"fact-files/run=$hex/${d.documentType.wireName}.jsonl"
        )
      )
