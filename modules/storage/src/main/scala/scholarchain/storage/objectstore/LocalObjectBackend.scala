package scholarchain.storage.objectstore

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.{
  DirectoryNotEmptyException,
  FileAlreadyExistsException,
  Files,
  NoSuchFileException,
  Path,
  StandardCopyOption,
  StandardOpenOption
}
import java.util.UUID

import scala.jdk.CollectionConverters.*
import scala.util.Using

import scholarchain.core.config.RetryPolicy
import scholarchain.core.storage.{BucketRole, S3Location}
import scholarchain.storage.{Digests, Retrier}

/** A file-backed [[ObjectBackend]]: a directory that mirrors bucket keys, laid out exactly as S3
  * will hold them, so the Phase 8b upload copies keys one to one.
  *
  * Layout under `root`:
  *   - `<bucket role in lower case>/<key>`: the object bytes (for example `rag/texts/<index>/...`).
  *   - `<bucket role>/<key>.scmeta`: beside each object, a JSON object with its size and its user
  *     metadata (`sc-sha256`, `sc-run-id`, `sc-schema-version`, `sc-source`).
  *
  * Semantics are those of the in-memory fake and S3 under [[HashCheckedObjectStore]]: create-only
  * puts (an existing object is never replaced), checksum verification on put, metadata returned
  * with head and get, key-ordered listing. A key ending in `.scmeta` or containing a `.sctmp-`
  * segment prefix is refused (they name sidecars and temporary files).
  *
  * Crash safety: the sidecar is written first, then the object is moved into place; the object file
  * is the commit point. A sidecar without an object is uncommitted and is replaced by the next put
  * of that key. Temporary files are written beside their target and removed when a put fails. One
  * process writes a root at a time (the batch runner); concurrent writers are not supported.
  *
  * The backend never deletes a committed object or sidecar.
  */
final class LocalObjectBackend(val root: Path) extends ObjectBackend:
  import LocalObjectBackend.*

  private val absRoot = root.toAbsolutePath.normalize

  private def roleDir(role: BucketRole): Path =
    absRoot.resolve(role.toString.toLowerCase(java.util.Locale.ROOT))

  /** Path of the object at `location`; refuses keys that would leave the role directory or that
    * name a sidecar or temporary file.
    */
  private def objectPath(location: S3Location): Path =
    val key = location.key
    if key == null || key.isEmpty || key.startsWith("/") then
      throw IllegalArgumentException("object key must be relative and non-empty")
    if key.endsWith(MetaSuffix) then
      throw IllegalArgumentException(s"object key must not end with $MetaSuffix")
    if key.split("/").exists(_.startsWith(TempPrefix)) then
      throw IllegalArgumentException(s"object key segments must not start with $TempPrefix")
    val dir = roleDir(location.role)
    val p = dir.resolve(key).normalize
    if !p.startsWith(dir) || p == dir then
      throw IllegalArgumentException("object key resolves outside its bucket directory")
    p

  private def metaPath(objectFile: Path): Path =
    objectFile.resolveSibling(objectFile.getFileName.toString + MetaSuffix)

  private def readMeta(objectFile: Path): Map[String, String] =
    val mp = metaPath(objectFile)
    if !Files.isRegularFile(mp) then Map.empty
    else
      ujson.read(Files.readString(mp, StandardCharsets.UTF_8)) match
        case o: ujson.Obj =>
          o.value.get("metadata") match
            case Some(m: ujson.Obj) =>
              m.value.collect { case (k, ujson.Str(v)) => k -> v }.toMap
            case _ => Map.empty
        case _ => Map.empty

  def head(location: S3Location): Option[(Long, Map[String, String])] = synchronized {
    val p = objectPath(location)
    if !Files.isRegularFile(p) then None
    else Some((Files.size(p), readMeta(p)))
  }

  private def writeTemp(dir: Path, bytes: Array[Byte]): Path =
    val tmp = dir.resolve(TempPrefix + UUID.randomUUID().toString)
    Files.write(tmp, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    tmp

  private def removeQuietly(p: Path): Unit =
    try Files.deleteIfExists(p)
    catch case _: IOException => ()

  def putIfAbsent(
      location: S3Location,
      bytes: Array[Byte],
      metadata: Map[String, String],
      sha256Base64: String
  ): Boolean = synchronized {
    if Digests.hexToBase64(Digests.sha256Hex(bytes)) != sha256Base64 then
      throw IllegalArgumentException("checksum mismatch (BadDigest)")
    val p = objectPath(location)
    if Files.exists(p) then false
    else
      val dir = p.getParent
      Files.createDirectories(dir)
      val metaJson = ujson.write(
        ujson.Obj(
          "size" -> ujson.Num(bytes.length.toDouble),
          "metadata" -> ujson.Obj.from(
            metadata.toVector.sortBy(_._1).map((k, v) => k -> ujson.Str(v))
          )
        )
      )
      val metaTmp = writeTemp(dir, metaJson.getBytes(StandardCharsets.UTF_8))
      val objTmp =
        try writeTemp(dir, bytes)
        catch
          case e: Throwable =>
            removeQuietly(metaTmp)
            throw e
      try
        // The sidecar of an absent object is uncommitted (an earlier interrupted put): replace it.
        Files.move(metaTmp, metaPath(p), StandardCopyOption.REPLACE_EXISTING)
        try
          Files.move(objTmp, p)
          true
        catch
          case _: FileAlreadyExistsException | _: DirectoryNotEmptyException =>
            removeQuietly(objTmp)
            false
      catch
        case e: Throwable =>
          removeQuietly(metaTmp)
          removeQuietly(objTmp)
          throw e
  }

  def get(location: S3Location): Option[(Array[Byte], Map[String, String])] = synchronized {
    val p = objectPath(location)
    if !Files.isRegularFile(p) then None
    else
      try Some((Files.readAllBytes(p), readMeta(p)))
      catch case _: NoSuchFileException => None
  }

  def list(prefix: S3Location, maxKeys: Int): Vector[ObjectInfo] = synchronized {
    val dir = roleDir(prefix.role)
    if !Files.isDirectory(dir) then Vector.empty
    else
      // Walk only the deepest directory named by the prefix.
      val prefixKey = prefix.key
      val slash = prefixKey.lastIndexOf('/')
      val start = if slash < 0 then dir else dir.resolve(prefixKey.substring(0, slash)).normalize
      if !start.startsWith(dir) || !Files.isDirectory(start) then Vector.empty
      else
        Using.resource(Files.walk(start)) { stream =>
          stream
            .iterator()
            .asScala
            .filter(Files.isRegularFile(_))
            .map(p => (dir.relativize(p).toString.replace(java.io.File.separatorChar, '/'), p))
            .filter { (key, _) =>
              key.startsWith(prefixKey) && !key.endsWith(MetaSuffix) &&
              !key.split("/").exists(_.startsWith(TempPrefix))
            }
            .toVector
            .sortBy(_._1)
            .take(maxKeys)
            .map((key, p) => ObjectInfo(S3Location(prefix.role, key), Files.size(p)))
        }
  }

object LocalObjectBackend:
  /** Suffix of the metadata sidecar kept beside each object. */
  val MetaSuffix: String = ".scmeta"

  /** Prefix of temporary files (never listed, never a valid key segment). */
  val TempPrefix: String = ".sctmp-"

  /** An [[ObjectStore]] over a local directory, with the configured retry policy (local file
    * failures are permanent, so nothing is retried in practice).
    */
  def store(root: Path, retry: RetryPolicy): (ObjectStore, LocalObjectBackend) =
    val backend = LocalObjectBackend(root)
    (HashCheckedObjectStore(backend, Retrier.system(retry)), backend)
