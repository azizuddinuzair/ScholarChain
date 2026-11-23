package scholarchain.core.config

import java.io.File
import java.net.{URI, URL}
import java.nio.file.{Files, Path, Paths}
import java.util.Locale

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.typesafe.config.*

import scholarchain.core.embedding.EmbeddingInputType
import scholarchain.core.ids.IdFormats
import scholarchain.core.model.{NamedWindow, TimeWindow}
import scholarchain.core.storage.S3Layout

/** Loads [[ScholarChainConfig]] with Typesafe Config.
  *
  * Precedence, highest first:
  *   1. Environment variables listed in [[ConfigKeys]] (applied by the loader after the file, so
  *      they win even over a file that includes and overrides `config/scholarchain.conf`).
  *   2. The versioned HOCON file selected by `SCHOLARCHAIN_CONFIG_FILE` (default
  *      `config/scholarchain.conf`, relative to the working directory), including the `${?ENV_VAR}`
  *      substitutions it declares.
  *   3. Defaults written in that file (or in the files it includes).
  *
  * Environment-only keys ([[ConfigKeys.envOnly]]: the Region, bucket names, Neptune endpoint, and
  * Neptune loader role ARN) skip steps 2 and 3: their value is read only from the injected
  * environment, they have no default, and a file that sets one of their paths is rejected. Absent
  * values are allowed (`None`); a live adapter that needs one refuses to start
  * ([[StorageConfig.liveCheck]]).
  *
  * File-only keys (no environment variable in [[ConfigKeys]]) skip step 1. The entity-resolution
  * scoring policy and every LLM adjudication setting are file-only, and the loader refuses to load
  * at all when any environment variable whose name starts with `SCHOLARCHAIN_ER_` is present (even
  * blank) and is not a declared blocking override ([[ConfigKeys.RejectedEnvPrefix]]). This check
  * runs before the file is read, so a `${?VAR}` in a file cannot bring such a variable back.
  *
  * Integer keys accept only whole numbers written without a fraction or exponent; `1.5`, `1.0`, and
  * `1e3` are rejected instead of being truncated.
  *
  * The environment is always an injected `Map`; the loader never reads the process environment
  * except in [[loadFromProcessEnvironment]]. Typesafe's own system-environment and system-property
  * lookups are disabled. A blank environment value counts as missing everywhere: the file default
  * applies, or a required setting is reported as missing. The loader reads only the selected file
  * and the files it includes. Every include must name an existing `.conf` file, resolved relative
  * to the including file's directory (or absolute). It refuses `.env`-style files, `secrets`
  * directories, `include url(...)`, `include classpath(...)`, any include name with a URL scheme,
  * and includes of missing files; it never falls back to a URL or classpath lookup (see
  * `GuardedIncluder`). Error messages never contain configuration values.
  *
  * Secret-shaped environment variables ([[ConfigRanges.SecretEnvNameForm]], for example
  * `SCHOLARCHAIN_VOYAGE_API_KEY`) are never offered to `${?VAR}` substitution (config-v6): no file
  * can copy a secret into a setting. Configuration holds only the NAME of the key variable
  * (`scholarchain.embedding.apiKeyEnvVar`); the adapter reads the value itself.
  */
object ConfigLoader:

  def loadFromProcessEnvironment(): Either[Vector[ConfigError], ScholarChainConfig] =
    load(sys.env, Paths.get("").toAbsolutePath)

  def loadOrThrow(env: Map[String, String], workingDir: Path): ScholarChainConfig =
    load(env, workingDir) match
      case Right(c)     => c
      case Left(errors) =>
        throw new IllegalStateException(
          "Invalid ScholarChain configuration:\n" + errors.map("  - " + _.message).mkString("\n")
        )

  def load(
      env: Map[String, String],
      workingDir: Path
  ): Either[Vector[ConfigError], ScholarChainConfig] =
    loadWith(env, workingDir, applyEnvironmentOverrides = true)

  /** Visible for tests: `applyEnvironmentOverrides = false` keeps only the file's `${?VAR}`s. */
  private[core] def loadWith(
      env: Map[String, String],
      workingDir: Path,
      applyEnvironmentOverrides: Boolean
  ): Either[Vector[ConfigError], ScholarChainConfig] =
    val selected = env.get(ConfigKeys.ConfigFileEnvVar).map(_.trim).filter(_.nonEmpty)
    val file = workingDir.resolve(selected.getOrElse(ConfigKeys.DefaultConfigFile)).normalize
    val fileError = (msg: String) =>
      Left(Vector(ConfigError(file.toString, Some(ConfigKeys.ConfigFileEnvVar), msg)))
    val rejected = rejectedEnvironment(env)
    if rejected.nonEmpty then Left(rejected)
    else
      FileGuard.reason(file.toString) match
        case Some(reason) => fileError(s"Refusing configuration file $file: $reason.")
        case None if !Files.isRegularFile(file) =>
          fileError(
            s"Configuration file $file does not exist. Set ${ConfigKeys.ConfigFileEnvVar} to a " +
              s"versioned HOCON file, or run from the repository root so that " +
              s"${ConfigKeys.DefaultConfigFile} is found."
          )
        case None =>
          try
            val resolved = parseAndResolve(file.toFile, env)
            val effective =
              if applyEnvironmentOverrides then environmentOverrides(env).withFallback(resolved)
              else resolved
            Reader(effective, file.toString, workingDir, env).read()
          catch
            case e: ConfigException =>
              fileError(s"Cannot load configuration file $file: ${e.getMessage}")

  /** Every present `SCHOLARCHAIN_ER_*` variable that no key declares (Phase 5 disposition M1), and
    * every present variable in [[ConfigKeys.RemovedEnvVars]]. A blank value is still rejected: the
    * variable is set. Messages never contain the value.
    */
  private def rejectedEnvironment(env: Map[String, String]): Vector[ConfigError] =
    val declared = ConfigKeys.all.flatMap(_.envVar).toSet
    env.keys.toVector.sorted
      .filter(n =>
        ConfigKeys.RemovedByEnvVar.contains(n) ||
          (n.startsWith(ConfigKeys.RejectedEnvPrefix) && !declared.contains(n))
      )
      .map { n =>
        if ConfigKeys.RemovedByEnvVar.contains(n) then
          val removed = ConfigKeys.RemovedByEnvVar(n)
          val head = s"Environment variable $n is set, but it was removed in ${removed.removedIn}"
          removed.replacement match
            case Some(k) if k.envVar.isEmpty =>
              ConfigError(
                k.path,
                Some(n),
                s"$head: '${k.path}' is the single source for this setting and is file-only. " +
                  s"Unset $n, and set '${k.path}' in the versioned configuration file."
              )
            case Some(k) =>
              ConfigError(
                k.path,
                Some(n),
                s"$head: '${k.path}' replaces it. Unset $n, and set ${k.envVar.get} or " +
                  s"'${k.path}' in the versioned configuration file instead."
              )
            case None =>
              ConfigError(removed.path, Some(n), s"$head: ${removed.note}. Unset $n.")
        else
          ConfigKeys.RetiredEnvVars.get(n) match
            case Some(k) =>
              ConfigError(
                k.path,
                Some(n),
                s"Environment variable $n is set, but '${k.path}' is file-only since config-v3: " +
                  "the entity-resolution scoring policy cannot be overridden at runtime. Unset " +
                  s"$n. To change the value, edit '${k.path}' in the versioned configuration file " +
                  s"and bump '${ConfigKeys.ErPolicyVersion.path}' (gold-label rule in CLAUDE.md)."
              )
            case None =>
              ConfigError(
                "environment",
                Some(n),
                s"Environment variable $n is set, but no ScholarChain setting reads it: the " +
                  "entity-resolution scoring policy and the LLM adjudication settings " +
                  s"(scholarchain.entityResolution.llm) are file-only. Unset $n, and set the value " +
                  "in the versioned configuration file instead."
              )
      }

  private val EnvName = "[A-Z_][A-Z0-9_]*"

  /** Thrown inside [[Reader]] when an integer key holds a fraction or exponent (finding D2). */
  private final class NotWholeNumber extends RuntimeException(null, null, false, false)

  private def parseAndResolve(file: File, env: Map[String, String]): Config =
    val parseOptions = ConfigParseOptions
      .defaults()
      .setSyntax(ConfigSyntax.CONF)
      .setAllowMissing(false)
      .setIncluder(GuardedIncluder(file.getAbsoluteFile.toPath.getParent))
    val parsed = ConfigFactory.parseFile(file, parseOptions)
    // Only upper-case names can be substitution targets; they cannot collide with the
    // lower-case `scholarchain` tree. A blank value counts as missing, so `${?VAR}` leaves the
    // file default in place (or leaves a required setting missing). Secret-shaped names (for
    // example SCHOLARCHAIN_VOYAGE_API_KEY) are never offered to substitution, so a file cannot copy
    // a secret into a setting (Phase 8): `${?NAME}` of such a variable stays unresolved.
    val envRoot = ConfigFactory.parseMap(
      env
        .filter((k, v) =>
          k.matches(EnvName) && !k.matches(ConfigRanges.SecretEnvNameForm) && v.trim.nonEmpty
        )
        .asJava
    )
    parsed
      .withFallback(envRoot)
      .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))

  private def environmentOverrides(env: Map[String, String]): Config =
    val envOnly = ConfigKeys.envOnly.toSet
    val overrides = for
      key <- ConfigKeys.all
      if !envOnly.contains(key)
      name <- key.envVar
      value <- env.get(name)
      if value.trim.nonEmpty
    yield key.path -> value
    ConfigFactory.parseMap(overrides.toMap.asJava)

  /** Rejects paths that may hold secret material or are not HOCON `.conf` files. */
  private object FileGuard:
    def reason(path: String): Option[String] =
      val segments = path.replace('\\', '/').split('/').filter(_.nonEmpty)
      val name = segments.lastOption.getOrElse("")
      if segments.exists(_.startsWith(".env")) then Some("environment files are never read")
      else if segments.exists(_.equalsIgnoreCase("secrets")) then
        Some("secrets directories are never read")
      else if !name.endsWith(".conf") then
        Some("only HOCON .conf files are read; name the file with its .conf extension")
      else None

  /** A name that starts with a URL scheme (`http:`, `file:`, `jar:`, ...). One-letter prefixes are
    * excluded so that a Windows drive letter is not mistaken for a scheme.
    */
  private val UrlScheme = "^[A-Za-z][A-Za-z0-9+.\\-]+:.*".r

  /** The only includer the loader uses. It never delegates to Typesafe's default includer.
    *
    * Typesafe's default includer (verified against com.typesafe:config 1.4.10 bytecode) treats a
    * plain `include "name"` that parses as a URL as a URL include, and falls back to a classpath
    * lookup when a relative file does not exist. Neither path is reachable here: `withFallback`
    * ignores the default includer, so every include goes through this class.
    *
    *   - `include "x.conf"` and `include file("x.conf")`: read only as a file. A relative name is
    *     resolved against the directory of the including file (not the working directory); an
    *     absolute name is used as written. The file must exist and be a regular file, otherwise the
    *     include fails (whether or not it is wrapped in `required(...)`).
    *   - Any include name that starts with a URL scheme fails before any lookup.
    *   - `include url(...)` and `include classpath(...)` always fail.
    *   - [[FileGuard]] applies to the name as written, the resolved path, and its real path. No
    *     extension is assumed: an extensionless include fails instead of trying `.json` and
    *     `.properties` siblings.
    *   - Files included by an included file are resolved against that file's directory and pass
    *     through the same includer.
    */
  private final class GuardedIncluder(baseDir: Path)
      extends ConfigIncluder
      with ConfigIncluderFile
      with ConfigIncluderURL
      with ConfigIncluderClasspath:

    private def refuse(what: String, reason: String): Nothing =
      throw new ConfigException.Generic(s"include '$what': $reason")

    private def guard(what: String, path: String): Unit =
      FileGuard.reason(path).foreach(r => refuse(what, r))

    /** Fallbacks are never used; see the class documentation. */
    override def withFallback(f: ConfigIncluder): ConfigIncluder = this

    override def include(context: ConfigIncludeContext, what: String): ConfigObject =
      readFile(context, what)

    override def includeFile(context: ConfigIncludeContext, what: File): ConfigObject =
      readFile(context, what.getPath)

    override def includeURL(context: ConfigIncludeContext, what: URL): ConfigObject =
      throw new ConfigException.Generic(
        s"include url($what): URL includes are not allowed; include a versioned .conf file " +
          "by a path relative to the including file"
      )

    override def includeResources(context: ConfigIncludeContext, what: String): ConfigObject =
      throw new ConfigException.Generic(
        s"include classpath($what): classpath includes are not allowed; include a versioned " +
          ".conf file by a path relative to the including file"
      )

    private def readFile(context: ConfigIncludeContext, what: String): ConfigObject =
      if UrlScheme.matches(what) || what.contains("://") then
        refuse(
          what,
          "URL includes are not allowed (the name has a URL scheme); include a versioned .conf " +
            "file by a path relative to the including file"
        )
      guard(what, what)
      val written =
        try Paths.get(what)
        catch case NonFatal(_) => refuse(what, "the name is not a valid file path")
      val target = (if written.isAbsolute then written else baseDir.resolve(written)).normalize
      guard(what, target.toString)
      if !Files.isRegularFile(target) then
        refuse(
          what,
          s"file $target does not exist; includes are resolved relative to the including " +
            s"file's directory $baseDir, and no classpath or URL fallback is used"
        )
      val real =
        try target.toRealPath()
        catch case NonFatal(_) => refuse(what, s"file $target cannot be resolved")
      guard(what, real.toString)
      val options = context
        .parseOptions()
        .setSyntax(ConfigSyntax.CONF)
        .setAllowMissing(false)
        .setIncluder(GuardedIncluder(target.getParent))
      ConfigFactory.parseFile(target.toFile, options).root()

  /** Typed reads that collect every error instead of stopping at the first. */
  private final class Reader(
      conf: Config,
      file: String,
      workingDir: Path,
      env: Map[String, String]
  ):
    private val errors = Vector.newBuilder[ConfigError]

    private def where(k: ConfigKey): String = k.envVar match
      case Some(v) if ConfigKeys.envOnly.contains(k) =>
        s"Set environment variable $v (environment-only: no file may set '${k.path}')"
      case Some(v) => s"Set environment variable $v, or set '${k.path}' in $file"
      case None    => s"Set '${k.path}' in $file (no environment variable overrides it)"

    private def error(k: ConfigKey, what: String): Unit =
      errors += ConfigError(k.path, k.envVar, s"Configuration '${k.path}' $what. ${where(k)}.")

    private def raw[A](k: ConfigKey, default: A)(get: String => A): A =
      if !conf.hasPath(k.path) then
        error(k, "is missing (required)")
        default
      else
        try get(k.path)
        catch
          case _: NotWholeNumber =>
            error(
              k,
              "must be a whole number written without a fraction or exponent, and fit in a " +
                "64-bit integer"
            )
            default
          case _: ConfigException.WrongType =>
            error(k, "has the wrong type")
            default
          case NonFatal(_) =>
            error(k, "cannot be read")
            default

    /** `getInt` and `getLong` truncate a fraction silently (finding D2), and Typesafe Config turns
      * a whole-valued literal such as `2048.0` or `1e2` into an integer number at parse time. So an
      * integer key checks the value as written: an environment string or the number's original file
      * text must be an optionally signed run of decimal digits that fits in a Long. `getNumber`
      * runs first so that a non-numeric value still reports "has the wrong type". `getString` on a
      * number returns its original text (Typesafe's NUMBER-to-STRING conversion keeps it), unlike
      * `render`, which prints the normalized value.
      */
    private def wholeNumber(path: String): Long =
      conf.getNumber(path)
      val text = conf.getString(path).trim
      if text.matches("[+-]?[0-9]+") then text.toLongOption.getOrElse(throw NotWholeNumber())
      else throw NotWholeNumber()

    def str(k: ConfigKey): String =
      val v = raw(k, "")(conf.getString)
      if conf.hasPath(k.path) && v.trim.isEmpty then error(k, "is blank (required)")
      v

    def optStr(k: ConfigKey): Option[String] =
      if conf.hasPath(k.path) then Some(raw(k, "")(conf.getString)).filter(_.trim.nonEmpty)
      else None

    /** A whole number in [min, max]; reports `must be >= min` when max is the type's maximum. */
    private def whole(k: ConfigKey, min: Long, max: Long, typeMax: Long): Long =
      val v = raw(k, min)(wholeNumber)
      if v < min && max == typeMax then error(k, s"must be >= $min")
      else if v < min || v > max then error(k, s"must be in [$min, $max]")
      v

    def int(k: ConfigKey, min: Int): Int =
      whole(k, min.toLong, Int.MaxValue.toLong, Int.MaxValue.toLong).toInt

    def long(k: ConfigKey, min: Long): Long = whole(k, min, Long.MaxValue, Long.MaxValue)

    def anyLong(k: ConfigKey): Long = raw(k, 0L)(wholeNumber)

    /** A whole number that fits in an Int; any further range check is the caller's. */
    def anyInt(k: ConfigKey): Int =
      val v = raw(k, 0L)(wholeNumber)
      if v < Int.MinValue || v > Int.MaxValue then
        error(k, "must fit in a 32-bit integer")
        0
      else v.toInt

    def intIn(k: ConfigKey, range: Range.Inclusive): Int =
      whole(k, range.start.toLong, range.end.toLong, Int.MaxValue.toLong).toInt

    def longIn(k: ConfigKey, min: Long, max: Long): Long = whole(k, min, max, Long.MaxValue)

    /** A string that may be blank (an empty list). Still required to be present. */
    private def text(k: ConfigKey): String = raw(k, "")(conf.getString).trim

    private def items(s: String): Vector[String] =
      s.split(',').toVector.map(_.trim).filter(_.nonEmpty)

    /** Comma-separated blocking key type names; blank or `NONE` alone is empty. */
    def fallbackOrder(k: ConfigKey): Vector[String] =
      val s = text(k)
      if s.isEmpty || s == ConfigRanges.NoFallback then Vector.empty
      else
        val names = items(s)
        if s.split(",", -1).exists(_.trim.isEmpty) ||
          !names.forall(_.matches(ConfigRanges.FallbackTypeName)) ||
          names.contains(ConfigRanges.NoFallback)
        then
          error(
            k,
            "must be a comma-separated list of blocking key type names (for example " +
              s"RESEARCHER_COAUTHOR,RESEARCHER_AFFILIATION), or ${ConfigRanges.NoFallback} alone " +
              "for no fallback"
          )
          Vector.empty
        else if names.distinct.size != names.size then
          error(k, "must not name a blocking key type twice")
          Vector.empty
        else names

    /** `JOB=COUNT` entries; blank is no override. */
    def reducerOverrides(k: ConfigKey): Map[String, Int] =
      val s = text(k)
      if s.isEmpty then Map.empty
      else
        val Entry = raw"\s*([^=\s]+)\s*=\s*(\d{1,9})\s*".r
        val parsed = s.split(",", -1).toVector.map {
          case Entry(job, n) if job.matches(ConfigRanges.JobName) => Some(job -> n.toInt)
          case _                                                  => None
        }
        val r = ConfigRanges.Reducers
        if parsed.contains(None) then
          error(
            k,
            "must be a comma-separated list of JOB=COUNT entries (job names use lower-case " +
              "letters, digits, and '-'), for example blocking=8,pairs=16"
          )
          Map.empty
        else
          val entries = parsed.flatten
          if entries.map(_._1).distinct.size != entries.size then
            error(k, "must not name a job twice")
          if entries.exists((_, n) => !r.contains(n)) then
            error(k, s"has a reducer count outside [${r.start}, ${r.end}]")
          entries.toMap

    def codec(k: ConfigKey): CompressionCodecName =
      val s = text(k)
      // The value returned with an error is never used: errors make load return Left.
      CompressionCodecName.fromConfigName(s).getOrElse {
        if conf.hasPath(k.path) then
          error(
            k,
            "must be one of " + CompressionCodecName.values.map(_.configName).mkString(", ")
          )
        CompressionCodecName.SNAPPY
      }

    def dblpRecordTypes(k: ConfigKey): Vector[String] =
      val s = text(k)
      val names = items(s)
      val allowed = ConfigRanges.DblpTopLevelElements
      if !conf.hasPath(k.path) then Vector.empty // already reported as missing
      else if names.isEmpty then
        error(k, "must name at least one DBLP record type")
        Vector.empty
      else if s.split(",", -1).exists(_.trim.isEmpty) || !names.forall(allowed.contains) then
        error(
          k,
          "must be a comma-separated list of DBLP top-level record types from " +
            s"datasets/samples/dblp/dblp.dtd (${allowed.mkString(", ")})"
        )
        Vector.empty
      else if names.distinct.size != names.size then
        error(k, "must not name a DBLP record type twice")
        Vector.empty
      else names

    /** The output root must not equal, lie inside, or contain the input root, so a local run never
      * writes into (or clears) dataset files. Both are resolved against the working directory.
      */
    def checkLocalRoots(local: LocalPipelineConfig): Unit =
      if local.inputRoot.trim.nonEmpty && local.outputRoot.trim.nonEmpty then
        val resolved =
          try
            Some(
              (
                workingDir.resolve(local.inputRoot.trim).toAbsolutePath.normalize,
                workingDir.resolve(local.outputRoot.trim).toAbsolutePath.normalize
              )
            )
          catch
            case NonFatal(_) =>
              error(
                ConfigKeys.LocalOutputRoot,
                "is not a valid file path (or the input root is not)"
              )
              None
        resolved.foreach { (in, out) =>
          if out.startsWith(in) || in.startsWith(out) then
            error(
              ConfigKeys.LocalOutputRoot,
              s"must not equal, lie inside, or contain the local input root " +
                s"('${ConfigKeys.LocalInputRoot.path}'); the default is a path under target/"
            )
        }

    def unit(k: ConfigKey): Double =
      val v = raw(k, 0.0)(conf.getDouble)
      if !(v >= 0.0 && v <= 1.0) then error(k, "must be in [0, 1]")
      v

    /** `ID=START-END` entries, comma-separated: distinct window IDs (lower-case letters, digits,
      * '-'), four-digit years in [[ConfigRanges.WindowYears]], start <= end, distinct year ranges.
      * Errors name the window and never echo other values.
      */
    def namedWindows(k: ConfigKey): Vector[NamedWindow] =
      val spec = str(k)
      val Form = raw"\s*([a-z0-9][a-z0-9\-]*)\s*=\s*(\d{4})\s*-\s*(\d{4})\s*".r
      val parts = spec.split(",", -1).toVector
      val parsed = parts.map {
        case Form(id, s, e) => Some(NamedWindow(id, TimeWindow(s.toInt, e.toInt)))
        case _              => None
      }
      if spec.trim.isEmpty then Vector.empty // reported as blank by str
      else if parsed.contains(None) then
        error(
          k,
          "must be a comma-separated list of ID=START-END windows with four-digit years, for " +
            "example all-years=1000-9999,y2015-2026=2015-2026 (IDs: lower-case letters, digits, " +
            "and '-')"
        )
        Vector.empty
      else
        val ws = parsed.flatten
        ws.filter(w => w.window.startYear > w.window.endYear).foreach { w =>
          error(k, s"contains window ${w.windowId} whose start year is after its end year")
        }
        ws.filter(w =>
          !ConfigRanges.WindowYears.contains(w.window.startYear) ||
            !ConfigRanges.WindowYears.contains(w.window.endYear)
        ).foreach(w => error(k, s"contains window ${w.windowId} with a year outside [1000, 9999]"))
        if ws.map(_.windowId).distinct.size != ws.size then
          error(k, "must not name a window ID twice")
        if ws.map(_.window).distinct.size != ws.size then
          error(k, "must not list the same year range twice")
        ws

    /** The all-years window must be one of the windows and cover every other window; the other
      * (dated) windows must not overlap one another.
      */
    def checkWindows(ws: Vector[NamedWindow], allYearsId: String): Unit =
      import ConfigKeys.*
      if ws.nonEmpty && allYearsId.trim.nonEmpty then
        ws.find(_.windowId == allYearsId) match
          case None =>
            error(SparkAllYearsWindowId, s"must name one of the windows in '${SparkWindows.path}'")
          case Some(all) =>
            val dated = ws.filterNot(_.windowId == allYearsId)
            dated
              .filterNot(d =>
                d.window.startYear >= all.window.startYear && d.window.endYear <= all.window.endYear
              )
              .foreach(d =>
                error(SparkWindows, s"window ${d.windowId} is not inside the all-years window")
              )
            dated.sortBy(_.window.startYear).sliding(2).foreach {
              case Vector(a, b) if a.window.endYear >= b.window.startYear =>
                error(SparkWindows, s"dated windows ${a.windowId} and ${b.windowId} overlap")
              case _ => ()
            }

    private val UriScheme = "^[A-Za-z][A-Za-z0-9+.\\-]*://.*".r

    /** A Spark input or output location: a path relative to the working directory, an absolute
      * path, or a URI such as `s3://bucket/prefix`. No surrounding spaces or control characters, no
      * `..` segment, no environment file or secrets directory, and nothing under `evaluation/` or
      * naming gold-label material (Spark never reads anything under `evaluation/`; gold-label rule
      * in CLAUDE.md).
      */
    def sparkPath(k: ConfigKey): String =
      val s = str(k)
      if s.trim.nonEmpty then
        val segments = s.replace('\\', '/').split('/').toVector.filter(_.nonEmpty)
        if s != s.trim || !s.forall(c => c >= ' ' && c != '\u007f') then
          error(k, "must be a path with no surrounding spaces or control characters")
        else if segments.contains("..") then error(k, "must not contain a '..' segment")
        else if segments.exists(_.startsWith(".env")) ||
          segments.exists(_.equalsIgnoreCase("secrets"))
        then error(k, "must not name an environment file or a secrets directory")
        else if segments.exists(_.equalsIgnoreCase("evaluation")) ||
          segments.exists(_.toLowerCase(Locale.ROOT).contains("gold-label"))
        then
          error(
            k,
            "must not lie under evaluation/ or name gold-label material (Spark never reads " +
              "evaluation/**; gold-label rule in CLAUDE.md)"
          )
      s

    /** Resolved plain paths, or None for URIs (which are not compared). */
    private def plain(p: String): Option[Path] =
      if p.trim.isEmpty || UriScheme.matches(p) then None
      else
        try Some(workingDir.resolve(p).toAbsolutePath.normalize)
        catch case NonFatal(_) => None

    /** `inner` must not equal, lie inside, or contain `outer` (both plain paths). */
    def checkSeparate(inner: (ConfigKey, String), outer: (ConfigKey, String)): Unit =
      val _ = separate(inner, outer)

    /** [[checkSeparate]], returning false when it reported an error. */
    def separate(inner: (ConfigKey, String), outer: (ConfigKey, String)): Boolean =
      val overlap =
        for a <- plain(inner._2); b <- plain(outer._2) yield a.startsWith(b) || b.startsWith(a)
      if overlap.contains(true) then
        error(
          inner._1,
          s"must not equal, lie inside, or contain '${outer._1.path}' (the defaults are " +
            "separate directories under target/)"
        )
        false
      else true

    /** `A|B` researcher pairs, comma-separated; blank is no pair. Each ID is a researcher ID, the
      * two differ, and no pair is listed twice (in either order). Stored in canonical order.
      */
    def explicitPairs(k: ConfigKey): Vector[ResearcherPair] =
      val s = text(k)
      if s.isEmpty then Vector.empty
      else
        val parsed = s.split(",", -1).toVector.map { entry =>
          entry.split("\\|", -1).toVector.map(_.trim) match
            case Vector(a, b) if IdFormats.isResearcherId(a) && IdFormats.isResearcherId(b) =>
              scholarchain.core.ids.CanonicalPair.of(a, b).toOption.map(ResearcherPair(_, _))
            case _ => None
        }
        if parsed.contains(None) then
          error(
            k,
            "must be a comma-separated list of RESEARCHER_ID|RESEARCHER_ID pairs of two different " +
              "researcher IDs (orcid:, openalex:, or sc:researcher: form)"
          )
          Vector.empty
        else
          val pairs = parsed.flatten
          if pairs.distinct.size != pairs.size then error(k, "must not list a pair twice")
          pairs

    def spark(): SparkConfig =
      import ConfigKeys.*
      val policy = str(SparkGraphPolicyVersion)
      if policy.trim.nonEmpty && !policy.matches(IdFormats.IdentityVersion) then
        error(
          SparkGraphPolicyVersion,
          "must be a policy version of lower-case letters, digits, '.', and '-' (for example " +
            "graph-v1)"
        )
      val windows = namedWindows(SparkWindows)
      val allYearsId = str(SparkAllYearsWindowId)
      checkWindows(windows, allYearsId)
      val config = SparkConfig(
        graphPolicyVersion = policy,
        inputs = SparkInputsConfig(sparkPath(SparkErRunDir), sparkPath(SparkHadoopOutputRoot)),
        outputRoot = sparkPath(SparkOutputRoot),
        checkpointDir = sparkPath(SparkCheckpointDir),
        partitions = intIn(SparkPartitions, ConfigRanges.SparkPartitions),
        checkpointInterval = intIn(SparkCheckpointInterval, ConfigRanges.SparkCheckpointInterval),
        windows = windows,
        allYearsWindowId = allYearsId,
        maxMergeClusterSize =
          intIn(SparkMaxMergeClusterSize, ConfigRanges.SparkMaxMergeClusterSize),
        representativeWorkCap =
          intIn(SparkRepresentativeWorkCap, ConfigRanges.SparkRepresentativeWorkCap),
        maxTeamWorkCap = intIn(SparkMaxTeamWorkCap, ConfigRanges.SparkMaxTeamWorkCap),
        temporalDeltaTopK = intIn(SparkTemporalDeltaTopK, ConfigRanges.SparkTemporalDeltaTopK),
        iterations = SparkIterationsConfig(
          intIn(SparkCcMaxIterations, ConfigRanges.SparkIterations),
          intIn(SparkLpaMaxIterations, ConfigRanges.SparkIterations),
          intIn(SparkKCoreMaxIterations, ConfigRanges.SparkIterations)
        ),
        paths = SparkPathsConfig(
          intIn(SparkPathMaxDepth, ConfigRanges.SparkDepth),
          intIn(SparkPathMaxSources, ConfigRanges.SparkPathMaxSources)
        ),
        benchmark = BenchmarkPairsConfig(
          intIn(SparkBenchmarkTopK, ConfigRanges.SparkBenchmarkTopK),
          intIn(SparkBenchmarkRandomPairs, ConfigRanges.SparkBenchmarkRandomPairs),
          anyLong(SparkBenchmarkSeed),
          explicitPairs(SparkBenchmarkExplicitPairs)
        ),
        distance = DistanceEstimateConfig(
          intIn(SparkDistanceSampleSize, ConfigRanges.SparkDistanceSampleSize),
          anyLong(SparkDistanceSeed),
          intIn(SparkDistanceDepthCap, ConfigRanges.SparkDepth)
        )
      )
      val inputs = Vector(
        SparkErRunDir -> config.inputs.erRunDir,
        SparkHadoopOutputRoot -> config.inputs.hadoopOutputRoot
      )
      Vector(SparkOutputRoot -> config.outputRoot, SparkCheckpointDir -> config.checkpointDir)
        .foreach(out => inputs.foreach(in => checkSeparate(out, in)))
      checkSeparate(
        SparkCheckpointDir -> config.checkpointDir,
        SparkOutputRoot -> config.outputRoot
      )
      config

    /** An LLM endpoint URL whose host is literally a loopback host (CLAUDE.md,
      * `entityResolutionLlm` network rule). The client also checks every address the host resolves
      * to.
      */
    def loopbackEndpoint(k: ConfigKey): String =
      val s = str(k)
      if s.trim.nonEmpty then
        val problem: Option[String] =
          if !s.forall(c => c > ' ' && c < '\u007f') then
            Some("must be an ASCII URL with no spaces or control characters")
          else
            try
              val u = new URI(s)
              val scheme = Option(u.getScheme).map(_.toLowerCase(Locale.ROOT))
              val host = Option(u.getHost).map(_.toLowerCase(Locale.ROOT))
              val path = Option(u.getRawPath).getOrElse("")
              if u.isOpaque || !scheme.exists(ConfigRanges.LlmEndpointSchemes.contains) then
                Some("must be an http or https URL, for example http://127.0.0.1:11434")
              else if u.getRawUserInfo != null then Some("must not contain user information")
              else if !host.exists(ConfigRanges.LoopbackHosts.contains) then
                Some(
                  "must name a loopback host literally: 127.0.0.1, [::1], or localhost (no " +
                    "other host or address form is accepted)"
                )
              else if u.getPort != -1 && (u.getPort < 1 || u.getPort > 65535) then
                Some("must have a port in [1, 65535]")
              else if u.getRawQuery != null || u.getRawFragment != null then
                Some("must not have a query or fragment")
              else if !(path.isEmpty || path == "/") then
                Some("must have no path (the client adds the API paths)")
              else None
            catch case NonFatal(_) => Some("is not a valid URL")
        problem.foreach(p => error(k, p))
      s

    def modelName(k: ConfigKey): String =
      val s = str(k)
      if s.trim.nonEmpty && !s.matches(ConfigRanges.ModelName) then
        error(
          k,
          "must be a model name of ASCII letters, digits, '.', '_', ':', '/', and '-' (for " +
            "example qwen2.5:3b)"
        )
      s

    def digest(k: ConfigKey): String =
      val s = str(k)
      if s.trim.nonEmpty && !s.matches(ConfigRanges.ModelDigest) then
        error(k, "must be 64 lower-case hex digits (the served model's SHA-256 digest)")
      s

    def temperature(k: ConfigKey): Double =
      val v = raw(k, 0.0)(conf.getDouble)
      if !(v >= 0.0 && v <= ConfigRanges.LlmTemperatureMax) then
        error(k, s"must be in [0, ${ConfigRanges.LlmTemperatureMax}]")
      v

    /** A relative directory with no `..` segment that cannot point at secret or gold-label files.
      */
    def cacheDir(k: ConfigKey): String =
      val s = str(k)
      if s.trim.nonEmpty then
        val segments = s.replace('\\', '/').split('/').toVector
        val absolute =
          s.startsWith("/") || s.startsWith("\\") || s.matches("^[A-Za-z]:.*") ||
            (try Paths.get(s).isAbsolute
            catch case NonFatal(_) => true)
        if s != s.trim || !s.forall(c => c >= ' ' && c != '\u007f') then
          error(k, "must be a path with no surrounding spaces or control characters")
        else if absolute then error(k, "must be a path relative to the working directory")
        else if segments.contains("..") then error(k, "must not contain a '..' segment")
        else if segments.exists(_.startsWith(".env")) ||
          segments.exists(_.equalsIgnoreCase("secrets"))
        then error(k, "must not name an environment file or a secrets directory")
        else if segments.exists(_.toLowerCase(Locale.ROOT).contains("gold-label")) then
          error(k, "must not name gold-label material (gold-label rule in CLAUDE.md)")
      s

    def llm(): LlmAdjudicationConfig =
      import ConfigKeys.*
      val c = LlmAdjudicationConfig(
        loopbackEndpoint(LlmEndpoint),
        modelName(LlmModel),
        digest(LlmModelDigest),
        intIn(LlmNumCtx, ConfigRanges.LlmNumCtx),
        intIn(LlmNumPredict, ConfigRanges.LlmNumPredict),
        temperature(LlmTemperature),
        intIn(LlmSeed, ConfigRanges.LlmSeed),
        intIn(LlmRequestTimeoutMs, ConfigRanges.LlmRequestTimeoutMs),
        intIn(LlmMaxAdjudicationsPerRun, ConfigRanges.LlmMaxAdjudicationsPerRun),
        cacheDir(LlmCacheDir),
        intIn(LlmPromptFieldTokenBudget, ConfigRanges.LlmPromptFieldTokenBudget)
      )
      if conf.hasPath(LlmNumCtx.path) && conf.hasPath(LlmPromptFieldTokenBudget.path) &&
        ConfigRanges.LlmNumCtx.contains(c.numCtx) &&
        ConfigRanges.LlmPromptFieldTokenBudget.contains(c.promptFieldTokenBudget) &&
        c.promptFieldTokenBudget >= c.numCtx
      then error(LlmPromptFieldTokenBudget, s"must be below numCtx ('${LlmNumCtx.path}')")
      c

    // ---- embedding (config-v6) ------------------------------------------------------------------

    private def nonNegativeFinite(k: ConfigKey, max: Double): Double =
      val v = raw(k, 0.0)(conf.getDouble)
      if conf.hasPath(k.path) && !(v >= 0.0 && v <= max) then error(k, s"must be in [0, $max]")
      v

    /** An embeddings URL: https with any host, or http with a loopback host only (local stub
      * servers); no user information, query, or fragment. Messages never echo the URL.
      */
    def embeddingEndpoint(k: ConfigKey): String =
      val s = str(k)
      if s.trim.nonEmpty then
        val problem: Option[String] =
          if !s.forall(c => c > ' ' && c < '\u007f') then
            Some("must be an ASCII URL with no spaces or control characters")
          else
            try
              val u = new URI(s)
              val scheme = Option(u.getScheme).map(_.toLowerCase(Locale.ROOT))
              val host = Option(u.getHost).map(_.toLowerCase(Locale.ROOT))
              if u.isOpaque || !scheme.exists(ConfigRanges.EmbeddingEndpointSchemes.contains) then
                Some("must be an https URL (http is accepted only for a loopback host)")
              else if host.isEmpty then Some("must name a host")
              else if u.getRawUserInfo != null then Some("must not contain user information")
              else if u.getRawQuery != null || u.getRawFragment != null then
                Some("must not have a query or fragment")
              else if u.getPort != -1 && (u.getPort < 1 || u.getPort > 65535) then
                Some("must have a port in [1, 65535]")
              else if scheme.contains("http") && !host.exists(ConfigRanges.LoopbackHosts.contains)
              then
                Some(
                  "must use https; http is accepted only for a loopback host (127.0.0.1, [::1], " +
                    "localhost)"
                )
              else None
            catch case NonFatal(_) => Some("is not a valid URL")
        problem.foreach(p => error(k, p))
      s

    /** The NAME of the environment variable holding the API key. Never a value: it must have the
      * secret-name shape, so the loader hides that variable from `${?VAR}` substitution, and it
      * must not be a variable that a configuration key reads.
      */
    def apiKeyEnvVar(k: ConfigKey): String =
      val s = str(k)
      if s.trim.nonEmpty then
        if !s.matches(ConfigRanges.SecretEnvNameForm) then
          error(
            k,
            "must be the NAME of an environment variable (upper-case letters, digits, '_') that " +
              "ends in _API_KEY, _TOKEN, _SECRET, or another secret suffix, for example " +
              "SCHOLARCHAIN_VOYAGE_API_KEY; never the key itself"
          )
        else if ConfigKeys.environmentVariables.contains(s) then
          error(k, "must not name a variable that a configuration key reads")
      s

    def embedding(): EmbeddingConfig =
      import ConfigKeys.*
      val providerName = text(EmbeddingProviderKey)
      val provider = EmbeddingProvider.fromConfigName(providerName).getOrElse {
        if conf.hasPath(EmbeddingProviderKey.path) then
          error(
            EmbeddingProviderKey,
            "must be one of " + EmbeddingProvider.values.map(_.configName).mkString(", ")
          )
        EmbeddingProvider.FAKE
      }
      val dtypeName = text(EmbeddingDtypeKey)
      val dtype = EmbeddingDtype.fromConfigName(dtypeName).getOrElse {
        if conf.hasPath(EmbeddingDtypeKey.path) then
          error(
            EmbeddingDtypeKey,
            "must be one of " + EmbeddingDtype.values.map(_.configName).mkString(", ")
          )
        EmbeddingDtype.FLOAT
      }
      val dimension = intIn(EmbeddingDimension, ConfigRanges.EmbeddingDimension)
      if conf.hasPath(EmbeddingDimension.path) && provider == EmbeddingProvider.VOYAGE &&
        ConfigRanges.EmbeddingDimension.contains(dimension) &&
        !ConfigRanges.VoyageDimensions.contains(dimension)
      then
        error(
          EmbeddingDimension,
          "must be one of " + ConfigRanges.VoyageDimensions.toVector.sorted.mkString(", ") +
            " for provider voyage"
        )
      val maxTokens =
        longIn(EmbeddingMaxTokensPerRequest, 1L, ConfigRanges.EmbeddingMaxTokensPerRequestMax)
      val throttle = EmbeddingThrottle(
        intIn(EmbeddingRequestsPerMinute, ConfigRanges.EmbeddingRequestsPerMinute),
        longIn(EmbeddingTokensPerMinute, 1L, ConfigRanges.EmbeddingTokensPerMinuteMax)
      )
      if conf.hasPath(EmbeddingMaxTokensPerRequest.path) &&
        conf.hasPath(EmbeddingTokensPerMinute.path) && maxTokens > throttle.tokensPerMinute
      then
        error(
          EmbeddingMaxTokensPerRequest,
          s"must not exceed the token throttle ('${EmbeddingTokensPerMinute.path}'), or no " +
            "request could ever be sent"
        )
      val estimate = EmbeddingEstimate(
        intIn(EmbeddingConservativeCharsPerToken, ConfigRanges.EmbeddingCharsPerToken),
        intIn(EmbeddingTypicalCharsPerToken, ConfigRanges.EmbeddingCharsPerToken)
      )
      if conf.hasPath(EmbeddingConservativeCharsPerToken.path) &&
        conf.hasPath(EmbeddingTypicalCharsPerToken.path) &&
        estimate.conservativeCharsPerToken > estimate.typicalCharsPerToken
      then
        error(
          EmbeddingConservativeCharsPerToken,
          s"must be at most '${EmbeddingTypicalCharsPerToken.path}' (the conservative estimate " +
            "counts more tokens)"
        )
      val retry = RetryPolicy(
        intIn(EmbeddingRetryMaxAttempts, ConfigRanges.RetryMaxAttempts),
        intIn(EmbeddingRetryBaseBackoffMs, ConfigRanges.RetryBackoffMs).toLong,
        intIn(EmbeddingRetryMaxBackoffMs, ConfigRanges.RetryBackoffMs).toLong,
        jitter(EmbeddingRetryJitter)
      )
      if conf.hasPath(EmbeddingRetryBaseBackoffMs.path) &&
        conf.hasPath(EmbeddingRetryMaxBackoffMs.path) && retry.maxBackoffMs < retry.baseBackoffMs
      then
        error(EmbeddingRetryMaxBackoffMs, s"must be at least '${EmbeddingRetryBaseBackoffMs.path}'")
      val maxChars =
        intIn(EmbeddingMaxRenderedTextChars, ConfigRanges.EmbeddingMaxRenderedTextChars)
      if conf.hasPath(EmbeddingMaxRenderedTextChars.path) &&
        conf.hasPath(EmbeddingMaxTokensPerRequest.path) &&
        conf.hasPath(EmbeddingConservativeCharsPerToken.path) &&
        ConfigRanges.EmbeddingCharsPerToken.contains(estimate.conservativeCharsPerToken) &&
        estimate.conservativeTokens(maxChars.toLong) > maxTokens
      then
        error(
          EmbeddingMaxRenderedTextChars,
          "must fit in one request: its conservative token estimate exceeds " +
            s"'${EmbeddingMaxTokensPerRequest.path}'"
        )
      EmbeddingConfig(
        provider = provider,
        model = modelName(EmbeddingModelKey),
        dimension = dimension,
        dtype = dtype,
        endpoint = embeddingEndpoint(EmbeddingEndpoint),
        apiKeyEnvVar = apiKeyEnvVar(EmbeddingApiKeyEnvVar),
        maxInputsPerRequest =
          intIn(EmbeddingMaxInputsPerRequest, ConfigRanges.EmbeddingMaxInputsPerRequest),
        maxTokensPerRequest = maxTokens,
        throttle = throttle,
        tokenCap = longIn(EmbeddingTokenCap, 1L, ConfigRanges.EmbeddingTokenCapMax),
        freeAllowanceTokens =
          longIn(EmbeddingFreeAllowanceTokens, 0L, ConfigRanges.EmbeddingFreeAllowanceMax),
        pricePerMillionTokensUsd =
          nonNegativeFinite(EmbeddingPricePerMillionTokensUsd, ConfigRanges.EmbeddingPriceMax),
        estimate = estimate,
        retry = retry,
        requestTimeoutMs =
          intIn(EmbeddingRequestTimeoutMs, ConfigRanges.EmbeddingRequestTimeoutMs).toLong,
        maxRenderedTextChars = maxChars
      )

    // ---- runtime (config-v7) --------------------------------------------------------------------

    /** `true` or `false` exactly (a HOCON boolean, or the string from an environment variable). */
    def bool(k: ConfigKey): Boolean =
      val s = text(k)
      s match
        case "true"  => true
        case "false" => false
        case _       =>
          if conf.hasPath(k.path) then error(k, "must be true or false")
          false

    /** A value from a fixed set of configuration names. */
    private def choice[A](
        k: ConfigKey,
        names: Vector[String],
        parse: String => Option[A],
        fallback: A
    ): A =
      val s = text(k)
      parse(s).getOrElse {
        if conf.hasPath(k.path) then error(k, "must be one of " + names.mkString(", "))
        fallback
      }

    def switches(): SwitchesConfig =
      import ConfigKeys.*
      val embeddingNames = Vector(EmbeddingProvider.VOYAGE, EmbeddingProvider.BEDROCK)
      SwitchesConfig(
        choice(
          SwitchVectorBackend,
          VectorBackend.values.toVector.map(_.configName),
          VectorBackend.fromConfigName,
          VectorBackend.INPROCESS
        ),
        choice(
          SwitchLlmProvider,
          LlmProvider.Switchable.map(_.configName),
          LlmProvider.fromConfigName,
          LlmProvider.ANTHROPIC
        ),
        choice(
          SwitchEmbeddingProvider,
          embeddingNames.map(_.configName),
          n => embeddingNames.find(_.configName == n),
          EmbeddingProvider.VOYAGE
        ),
        choice(
          SwitchEmrMode,
          EmrMode.values.toVector.map(_.configName),
          EmrMode.fromConfigName,
          EmrMode.SINGLE_NODE
        ),
        bool(SwitchBudgetsEnabled),
        choice(
          SwitchGraphBackend,
          GraphBackend.values.toVector.map(_.configName),
          GraphBackend.fromConfigName,
          GraphBackend.LOCAL
        ),
        choice(
          SwitchStores,
          StoreBackend.values.toVector.map(_.configName),
          StoreBackend.fromConfigName,
          StoreBackend.LOCAL
        ),
        choice(
          SwitchQueue,
          QueueBackend.values.toVector.map(_.configName),
          QueueBackend.fromConfigName,
          QueueBackend.LOCAL
        )
      )

    /** An optional model ID matching [[ConfigRanges.ModelName]] when present. */
    def optModelName(k: ConfigKey): Option[String] =
      val v = optStr(k)
      v.filterNot(_.matches(ConfigRanges.ModelName))
        .foreach(_ =>
          error(k, "must be a model ID of ASCII letters, digits, '.', '_', ':', '/', and '-'")
        )
      v

    private def price(k: ConfigKey): Double = nonNegativeFinite(k, ConfigRanges.LlmPriceMax)

    def runtimeLlm(): LlmConfig =
      import ConfigKeys.*
      val keyVar = apiKeyEnvVar(RuntimeLlmApiKeyEnvVar)
      if keyVar.trim.nonEmpty && keyVar.matches(ConfigRanges.SecretEnvNameForm) &&
        !keyVar.startsWith(ConfigRanges.RuntimeKeyEnvPrefix)
      then
        error(
          RuntimeLlmApiKeyEnvVar,
          s"must name a variable that starts with ${ConfigRanges.RuntimeKeyEnvPrefix} (for " +
            "example SCHOLARCHAIN_ANTHROPIC_API_KEY); a plain ANTHROPIC_API_KEY is never read"
        )
      val version = str(RuntimeLlmAnthropicVersion)
      if version.trim.nonEmpty && !version.matches(ConfigRanges.AnthropicVersionForm) then
        error(RuntimeLlmAnthropicVersion, "must be a date of the form YYYY-MM-DD")
      // Optional with no default (Phase 9 repair 05): unset means the client sends no temperature.
      val temperature =
        if !conf.hasPath(RuntimeLlmTemperature.path) then None
        else
          val v = raw(RuntimeLlmTemperature, 0.0)(conf.getDouble)
          if !(v >= 0.0 && v <= ConfigRanges.RuntimeLlmTemperatureMax) then
            error(
              RuntimeLlmTemperature,
              s"must be in [0, ${ConfigRanges.RuntimeLlmTemperatureMax}]"
            )
          Some(v)
      val threshold = longIn(
        RuntimeLlmTierThreshold,
        ConfigRanges.LlmTierThresholdInputTokens.start.toLong,
        ConfigRanges.LlmTierThresholdInputTokens.end.toLong
      )
      val maxInput = int(RuntimeLlmMaxInputTokensPerCall, 1)
      if conf.hasPath(RuntimeLlmMaxInputTokensPerCall.path) &&
        conf.hasPath(RuntimeLlmTierThreshold.path) && maxInput >= threshold
      then
        error(
          RuntimeLlmMaxInputTokensPerCall,
          s"must be below the price tier threshold ('${RuntimeLlmTierThreshold.path}'): every " +
            "runtime prompt stays in the standard tier"
        )
      val maxDollars = raw(RuntimeLlmMaxDollars, 0.0)(conf.getDouble)
      if conf.hasPath(RuntimeLlmMaxDollars.path) &&
        !(maxDollars > 0.0 && maxDollars <= ConfigRanges.RuntimeLlmMaxDollars)
      then error(RuntimeLlmMaxDollars, s"must be in (0, ${ConfigRanges.RuntimeLlmMaxDollars}]")
      LlmConfig(
        model = optModelName(RuntimeLlmModel),
        bedrockModelId = optModelName(RuntimeLlmBedrockModelId),
        apiKeyEnvVar = keyVar,
        messagesEndpoint = embeddingEndpoint(RuntimeLlmMessagesEndpoint),
        countTokensEndpoint = embeddingEndpoint(RuntimeLlmCountTokensEndpoint),
        anthropicVersion = version,
        prices = LlmPrices(
          threshold,
          TierPrice(price(RuntimeLlmStandardInputPrice), price(RuntimeLlmStandardOutputPrice)),
          TierPrice(price(RuntimeLlmLongInputPrice), price(RuntimeLlmLongOutputPrice))
        ),
        temperatureOption = temperature,
        maxOutputTokens = LlmMaxOutputTokens(
          intIn(RuntimeLlmPlannerMaxOutputTokens, ConfigRanges.RuntimeLlmMaxOutputTokens),
          intIn(RuntimeLlmSynthesisMaxOutputTokens, ConfigRanges.RuntimeLlmMaxOutputTokens)
        ),
        maxInputTokensPerCall = maxInput,
        maxCallsPerQuery =
          intIn(RuntimeLlmMaxCallsPerQuery, ConfigRanges.RuntimeLlmMaxCallsPerQuery),
        malformedOutputRetries =
          intIn(RuntimeLlmMalformedOutputRetries, ConfigRanges.RuntimeLlmMalformedOutputRetries),
        requestTimeoutMs =
          intIn(RuntimeLlmRequestTimeoutMs, ConfigRanges.RuntimeLlmRequestTimeoutMs).toLong,
        requestsPerMinute =
          intIn(RuntimeLlmRequestsPerMinute, ConfigRanges.RuntimeLlmRequestsPerMinute),
        runCaps = LlmRunCaps(maxDollars, intIn(RuntimeLlmMaxCalls, ConfigRanges.RuntimeLlmMaxCalls))
      )

    /** Comma-separated window IDs, distinct, non-empty, and of the window-ID form. Membership in
      * `spark.windows` is checked by [[VectorSubsetConfig.unknownWindowIds]] where a subset is
      * built, so editing the spark windows reports only spark-window errors here.
      */
    private def windowIdList(k: ConfigKey): Vector[String] =
      val s = text(k)
      val ids = items(s)
      if !conf.hasPath(k.path) then Vector.empty
      else if ids.isEmpty || s.split(",", -1).exists(_.trim.isEmpty) ||
        !ids.forall(IdFormats.WindowIdForm.matches)
      then
        error(k, "must be a comma-separated list of window IDs (lower-case letters, digits, '-')")
        Vector.empty
      else if ids.distinct.size != ids.size then
        error(k, "must not name a window twice")
        Vector.empty
      else ids

    private def rankMetrics(k: ConfigKey): Vector[scholarchain.core.model.CollaborationMetric] =
      val s = text(k)
      val names = items(s)
      val allowed = scholarchain.core.runtime.QueryPlan.RankableMetrics
      val parsed = names.map(n => allowed.find(_.toString == n))
      if !conf.hasPath(k.path) then Vector.empty
      else if names.isEmpty || parsed.contains(None) || s.split(",", -1).exists(_.trim.isEmpty) then
        error(
          k,
          "must be a comma-separated list of rankable metric names (" +
            allowed.toVector.map(_.toString).sorted.mkString(", ") + ")"
        )
        Vector.empty
      else if names.distinct.size != names.size then
        error(k, "must not name a metric twice")
        Vector.empty
      else parsed.flatten

    def vectorSubset(): VectorSubsetConfig =
      import ConfigKeys.*
      val maxVectors =
        intIn(VsMaxVectors, 1 to scholarchain.core.storage.VectorSubsetContract.MaxVectors)
      val maxResearchers =
        intIn(VsMaxResearchers, 1 to scholarchain.core.storage.VectorSubsetContract.MaxVectors)
      val maxCommunities =
        intIn(VsMaxCommunities, 1 to scholarchain.core.storage.VectorSubsetContract.MaxVectors)
      val perList = intIn(VsResearchersPerList, ConfigRanges.VectorSubsetResearchersPerList)
      if conf.hasPath(VsMaxVectors.path) && conf.hasPath(VsMaxResearchers.path) &&
        conf.hasPath(VsMaxCommunities.path) && maxResearchers + maxCommunities > maxVectors
      then
        error(
          VsMaxResearchers,
          s"plus '${VsMaxCommunities.path}' must be at most '${VsMaxVectors.path}'"
        )
      if conf.hasPath(VsResearchersPerList.path) && conf.hasPath(VsMaxResearchers.path) &&
        perList > maxResearchers
      then error(VsResearchersPerList, s"must be at most '${VsMaxResearchers.path}'")
      val policy = str(VsSelectionPolicyVersion)
      if policy.trim.nonEmpty && !policy.matches(IdFormats.IdentityVersion) then
        error(VsSelectionPolicyVersion, "must be a version of lower-case letters, digits, '.', '-'")
      val sha = formatted(
        VsSourceManifestSha256,
        IdFormats.Sha256Hex.regex,
        "a SHA-256 (64 lower-case hex digits)"
      )
      val source = choice(
        VsServingSource,
        SubsetSource.values.toVector.map(_.configName),
        SubsetSource.fromConfigName,
        SubsetSource.LOCAL
      )
      val s3Key = optStr(VsServingS3ManifestKey).map(_.trim)
      s3Key.foreach(k =>
        S3Layout
          .validateKey(k)
          .foreach(e => error(VsServingS3ManifestKey, s"is not a valid key: ${e.message}"))
      )
      VectorSubsetConfig(
        maxVectors = maxVectors,
        sourceRunDir = sparkPath(VsSourceRunDir),
        sourceManifestSha256 = sha,
        knownAnswerQueriesPath = sparkPath(VsKnownAnswerQueriesPath),
        outputRoot = sparkPath(VsOutputRoot),
        selectionPolicyVersion = policy,
        selection = VectorSubsetSelection(
          windowIdList(VsWindowIds),
          rankMetrics(VsResearcherRankMetrics),
          perList,
          maxResearchers,
          maxCommunities
        ),
        serving = VectorSubsetServing(
          source,
          optStr(VsServingLocalDir).map(_.trim),
          s3Key,
          sparkPath(VsServingTextLocalRoot)
        )
      )

    def queryEmbedding(): QueryEmbeddingConfig =
      import ConfigKeys.*
      val inputType = choice(
        QeDocumentInputType,
        EmbeddingInputType.values.toVector.map(_.apiName),
        n => EmbeddingInputType.values.find(_.apiName == n),
        EmbeddingInputType.DOCUMENT
      )
      QueryEmbeddingConfig(
        inputType,
        intIn(QeTokenCapPerPhase, ConfigRanges.QueryEmbeddingTokenCap).toLong
      )

    /** A JVM heap size in the `-Xmx` form within [ConfigRanges.LocalGraphMaxHeapMinBytes,
      * LocalGraphMaxHeapMaxBytes]. Messages never echo the value.
      */
    def localGraph(): LocalGraphConfig =
      import ConfigKeys.LocalGraphMaxHeap
      val fallback = HeapSize.parse(s"${ConfigRanges.LocalGraphMaxHeapMinBytes}").get
      val s = str(LocalGraphMaxHeap).trim
      val heap =
        if s.isEmpty then fallback
        else
          HeapSize.parse(s) match
            case None =>
              error(
                LocalGraphMaxHeap,
                "must be a JVM heap size: decimal digits without a leading zero, followed by an " +
                  "optional k, m, or g (the -Xmx form, for example 3g)"
              )
              fallback
            case Some(h)
                if h.bytes < ConfigRanges.LocalGraphMaxHeapMinBytes ||
                  h.bytes > ConfigRanges.LocalGraphMaxHeapMaxBytes =>
              error(LocalGraphMaxHeap, s"must be in ${ConfigRanges.LocalGraphMaxHeapRangeText}")
              fallback
            case Some(h) => h
      LocalGraphConfig(heap)

    // ---- services (config-v8) -------------------------------------------------------------------

    /** The NAME of the bearer-token variable: secret-shaped (hidden from `${?VAR}` substitution),
      * starting with `SCHOLARCHAIN_`, and read by no configuration key.
      */
    private def tokenEnvVar(k: ConfigKey): String =
      val s = apiKeyEnvVar(k)
      if s.trim.nonEmpty && s.matches(ConfigRanges.SecretEnvNameForm) &&
        !s.startsWith(ConfigRanges.RuntimeKeyEnvPrefix)
      then
        error(
          k,
          s"must name a variable that starts with ${ConfigRanges.RuntimeKeyEnvPrefix} (for " +
            "example SCHOLARCHAIN_API_TOKEN)"
        )
      s

    def api(): ApiConfig =
      import ConfigKeys.*
      val ports = ApiPorts(
        intIn(ApiQueryPort, ConfigRanges.ApiPort),
        intIn(ApiEvidenceGraphPort, ConfigRanges.ApiPort),
        intIn(ApiJobWorkerPort, ConfigRanges.ApiPort)
      )
      val portKeys = Vector(ApiQueryPort, ApiEvidenceGraphPort, ApiJobWorkerPort)
      if portKeys.forall(p => conf.hasPath(p.path)) &&
        Vector(ports.queryApi, ports.evidenceGraphApi, ports.jobWorker).distinct.size != 3
      then error(ApiQueryPort, "and the other service ports must be three different ports")
      val deadline =
        intIn(SynchronousDeadlineMs, ConfigRanges.ApiSynchronousDeadlineMs).toLong
      val timeouts = ApiTimeouts(
        intIn(ApiStoreTimeoutMs, ConfigRanges.ApiDownstreamTimeoutMs).toLong,
        intIn(ApiQueueTimeoutMs, ConfigRanges.ApiDownstreamTimeoutMs).toLong,
        intIn(ApiVectorTimeoutMs, ConfigRanges.ApiDownstreamTimeoutMs).toLong
      )
      if conf.hasPath(SynchronousDeadlineMs.path) &&
        ConfigRanges.ApiSynchronousDeadlineMs.contains(deadline.toInt)
      then
        Vector(
          ApiStoreTimeoutMs -> timeouts.storeMs,
          ApiQueueTimeoutMs -> timeouts.queueMs,
          ApiVectorTimeoutMs -> timeouts.vectorMs
        ).filter((k, v) => conf.hasPath(k.path) && v > deadline)
          .foreach((k, _) =>
            error(k, s"must not exceed the synchronous deadline ('${SynchronousDeadlineMs.path}')")
          )
      val readRetry = RetryPolicy(
        intIn(ApiReadRetryMaxAttempts, ConfigRanges.ApiReadRetryMaxAttempts),
        intIn(ApiReadRetryBaseBackoffMs, ConfigRanges.RetryBackoffMs).toLong,
        intIn(ApiReadRetryMaxBackoffMs, ConfigRanges.RetryBackoffMs).toLong,
        jitter(ApiReadRetryJitter)
      )
      if conf.hasPath(ApiReadRetryBaseBackoffMs.path) &&
        conf.hasPath(ApiReadRetryMaxBackoffMs.path) &&
        readRetry.maxBackoffMs < readRetry.baseBackoffMs
      then error(ApiReadRetryMaxBackoffMs, s"must be at least '${ApiReadRetryBaseBackoffMs.path}'")
      val maxDollars = raw(ApiLlmMaxDollarsPerHour, 0.0)(conf.getDouble)
      if conf.hasPath(ApiLlmMaxDollarsPerHour.path) &&
        !(maxDollars > 0.0 && maxDollars <= ConfigRanges.RuntimeLlmMaxDollars)
      then error(ApiLlmMaxDollarsPerHour, s"must be in (0, ${ConfigRanges.RuntimeLlmMaxDollars}]")
      ApiConfig(
        bindHost = formatted(
          ApiBindHost,
          ConfigRanges.BindHostForm,
          "an IPv4 address (for example 127.0.0.1 or 0.0.0.0) or localhost"
        ).trim,
        ports = ports,
        tokenEnvVar = tokenEnvVar(ApiTokenEnvVar),
        maxRequestBytes = intIn(ApiMaxRequestBytes, ConfigRanges.ApiMaxRequestBytes),
        synchronousDeadlineMs = deadline,
        timeouts = timeouts,
        readRetry = readRetry,
        circuitBreaker = CircuitBreakerConfig(
          intIn(ApiBreakerFailureThreshold, ConfigRanges.ApiBreakerFailureThreshold),
          intIn(ApiBreakerOpenMs, ConfigRanges.ApiBreakerOpenMs).toLong,
          intIn(ApiBreakerHalfOpenMaxCalls, ConfigRanges.ApiBreakerHalfOpenMaxCalls)
        ),
        rateLimit = RateLimitConfig(
          intIn(ApiRateLimitPerMinute, ConfigRanges.ApiRateLimitPerMinute),
          intIn(ApiRateLimitBurst, ConfigRanges.ApiRateLimitBurst)
        ),
        llmBudget = LlmBudgetConfig(
          intIn(ApiLlmMaxCallsPerHour, ConfigRanges.ApiLlmMaxCallsPerHour),
          maxDollars
        ),
        idempotencyTtlSeconds =
          intIn(ApiIdempotencyTtlSeconds, ConfigRanges.ApiIdempotencyTtlSeconds).toLong,
        threadPool = ThreadPoolConfig(
          intIn(ApiMaxThreads, ConfigRanges.ApiMaxThreads),
          intIn(ApiMaxQueuedRequests, ConfigRanges.ApiMaxQueuedRequests)
        ),
        evidenceExcerptChars = intIn(ApiEvidenceExcerptChars, ConfigRanges.ApiEvidenceExcerptChars)
      )

    def jobs(): JobsConfig =
      import ConfigKeys.*
      val queue = "an SQS queue name (1-80 letters, digits, '_', '-')"
      val c = JobsConfig(
        queueName = envValue(JobsQueueName, ConfigRanges.QueueNameForm, queue),
        deadLetterQueueName = envValue(JobsDeadLetterQueueName, ConfigRanges.QueueNameForm, queue),
        visibilityTimeoutSeconds =
          intIn(JobsVisibilityTimeoutSeconds, ConfigRanges.JobsVisibilityTimeoutSeconds),
        maxReceives = intIn(JobsMaxReceives, ConfigRanges.JobsMaxReceives),
        receiveWaitSeconds = intIn(JobsReceiveWaitSeconds, ConfigRanges.JobsReceiveWaitSeconds),
        localQueueCapacity = intIn(JobsLocalQueueCapacity, ConfigRanges.JobsLocalQueueCapacity),
        workerConcurrency = intIn(JobsWorkerConcurrency, ConfigRanges.JobsWorkerConcurrency),
        recordTtlSeconds = intIn(JobsRecordTtlSeconds, ConfigRanges.JobsRecordTtlSeconds).toLong,
        receiveBackoffMinMs =
          intIn(JobsReceiveBackoffMinMs, ConfigRanges.JobsReceiveBackoffMinMs).toLong,
        receiveBackoffMaxMs =
          intIn(JobsReceiveBackoffMaxMs, ConfigRanges.JobsReceiveBackoffMaxMs).toLong
      )
      for q <- c.queueName; d <- c.deadLetterQueueName if q == d do
        error(JobsDeadLetterQueueName, s"must name a different queue than '${JobsQueueName.path}'")
      if conf.hasPath(JobsReceiveBackoffMinMs.path) && conf.hasPath(JobsReceiveBackoffMaxMs.path) &&
        ConfigRanges.JobsReceiveBackoffMinMs.contains(c.receiveBackoffMinMs.toInt) &&
        ConfigRanges.JobsReceiveBackoffMaxMs.contains(c.receiveBackoffMaxMs.toInt) &&
        c.receiveBackoffMaxMs < c.receiveBackoffMinMs
      then error(JobsReceiveBackoffMaxMs, s"must be at least '${JobsReceiveBackoffMinMs.path}'")
      c

    /** The edge-type allowlist: comma-separated Neptune relationship type names, distinct and
      * non-empty.
      */
    private def edgeTypes(k: ConfigKey): Vector[scholarchain.core.storage.NeptuneRelType] =
      import scholarchain.core.storage.NeptuneRelType
      val s = text(k)
      val names = items(s)
      val parsed = names.map(n => NeptuneRelType.values.find(_.toString == n))
      if !conf.hasPath(k.path) then Vector.empty
      else if names.isEmpty || parsed.contains(None) || s.split(",", -1).exists(_.trim.isEmpty) then
        error(
          k,
          "must be a comma-separated list of graph edge types (" +
            NeptuneRelType.values.map(_.toString).mkString(", ") + ")"
        )
        Vector.empty
      else if names.distinct.size != names.size then
        error(k, "must not name an edge type twice")
        Vector.empty
      else parsed.flatten

    def graphExploration(): GraphExplorationConfig =
      import ConfigKeys.*
      import scholarchain.core.api.GraphApiBounds
      val maxDepth = intIn(GxMaxDepth, 1 to GraphApiBounds.MaxDepth)
      val maxLimit = intIn(GxMaxLimit, 1 to GraphApiBounds.MaxLimit)
      val defaultDepth = intIn(GxDefaultDepth, 1 to GraphApiBounds.MaxDepth)
      val defaultLimit = intIn(GxDefaultLimit, 1 to GraphApiBounds.MaxLimit)
      if conf.hasPath(GxMaxDepth.path) && conf.hasPath(GxDefaultDepth.path) &&
        defaultDepth > maxDepth
      then error(GxDefaultDepth, s"must be at most '${GxMaxDepth.path}'")
      if conf.hasPath(GxMaxLimit.path) && conf.hasPath(GxDefaultLimit.path) &&
        defaultLimit > maxLimit
      then error(GxDefaultLimit, s"must be at most '${GxMaxLimit.path}'")
      GraphExplorationConfig(
        maxDepth,
        defaultDepth,
        maxLimit,
        defaultLimit,
        edgeTypes(GxEdgeTypes),
        intIn(GxMaxCursorOffset, ConfigRanges.GxMaxCursorOffset)
      )

    /** An emulator endpoint: http or https, host a loopback literal or one DNS label, an optional
      * port, no user information, path, query, or fragment. Messages never echo the URL.
      */
    private def emulatorEndpoint(k: ConfigKey): Option[String] =
      val v = optStr(k).map(_.trim)
      v.foreach { s =>
        val problem: Option[String] =
          if !s.forall(c => c > ' ' && c < '\u007f') then
            Some("must be an ASCII URL with no spaces or control characters")
          else
            try
              val u = new URI(s)
              val scheme = Option(u.getScheme).map(_.toLowerCase(Locale.ROOT))
              val host = Option(u.getHost).map(_.toLowerCase(Locale.ROOT))
              val path = Option(u.getRawPath).getOrElse("")
              if u.isOpaque || !scheme.exists(Set("http", "https").contains) then
                Some("must be an http or https URL with a host and an optional port")
              else if u.getRawUserInfo != null then Some("must not contain user information")
              else if !host.exists(h =>
                  ConfigRanges.LoopbackHosts.contains(h) ||
                    h.matches(ConfigRanges.EmulatorHostLabelForm)
                )
              then
                Some(
                  "must name a loopback host (127.0.0.1, [::1], localhost) or a single-label " +
                    "host name such as a compose service; a dotted host name is refused"
                )
              else if u.getPort != -1 && (u.getPort < 1 || u.getPort > 65535) then
                Some("must have a port in [1, 65535]")
              else if u.getRawQuery != null || u.getRawFragment != null then
                Some("must not have a query or fragment")
              else if !(path.isEmpty || path == "/") then Some("must have no path")
              else None
            catch case NonFatal(_) => Some("is not a valid URL")
        problem.foreach(p => error(k, p))
      }
      v

    /** A trust store path: no surrounding spaces or control characters, no `..` segment, no
      * environment file or secrets directory. Whether the file exists is checked by the adapter.
      */
    private def trustStorePath(k: ConfigKey): Option[String] =
      val v = optStr(k)
      v.foreach { s =>
        val segments = s.replace('\\', '/').split('/').toVector.filter(_.nonEmpty)
        if s != s.trim || !s.forall(c => c >= ' ' && c != '\u007f') then
          error(k, "must be a path with no surrounding spaces or control characters")
        else if segments.contains("..") then error(k, "must not contain a '..' segment")
        else if segments.exists(_.startsWith(".env")) ||
          segments.exists(_.equalsIgnoreCase("secrets"))
        then error(k, "must not name an environment file or a secrets directory")
      }
      v

    def emulator(environment: String): EmulatorConfig =
      import ConfigKeys.*
      val endpoints = EmulatorEndpoints(
        emulatorEndpoint(EmulatorS3Endpoint),
        emulatorEndpoint(EmulatorDynamoDbEndpoint),
        emulatorEndpoint(EmulatorS3VectorsEndpoint),
        emulatorEndpoint(EmulatorNeptuneEndpoint),
        emulatorEndpoint(EmulatorSqsEndpoint)
      )
      val trustStore = trustStorePath(EmulatorTrustStorePath)
      val active = environment.trim == EmulatorConfig.EnvironmentName
      if !active && environment.trim.nonEmpty then
        (emulatorEndpointKeys.zip(endpoints.all) :+ (EmulatorTrustStorePath -> trustStore))
          .collect { case (k, Some(_)) => k }
          .foreach(k =>
            error(
              k,
              s"is accepted only when '${Environment.path}' is " +
                s"${EmulatorConfig.EnvironmentName}; the emulator profile is refused in any other " +
                s"environment. Unset ${k.envVar.getOrElse(k.path)}, or set " +
                s"${Environment.envVar.get}=${EmulatorConfig.EnvironmentName}"
            )
          )
      EmulatorConfig(active, endpoints, trustStore)

    // ---- storage (config-v5) --------------------------------------------------------------------

    /** An environment-only value: read from the injected environment only (blank is absent). A file
      * that sets the path is an error. When present, the value must match `form`; messages never
      * echo the value.
      */
    def envValue(k: ConfigKey, form: String, what: String): Option[String] =
      if conf.hasPath(k.path) then
        errors += ConfigError(
          k.path,
          k.envVar,
          s"Configuration '${k.path}' is environment-only and must not be set in a file. Remove " +
            s"it from $file (and from any file it includes), and set environment variable " +
            s"${k.envVar.getOrElse("(none)")} instead."
        )
      val value = k.envVar.flatMap(env.get).map(_.trim).filter(_.nonEmpty)
      value.filterNot(_.matches(form)).foreach(_ => error(k, s"must be $what"))
      value

    /** An optional value from the file or the environment, matching `form` when present. */
    def optFormatted(k: ConfigKey, form: String, what: String): Option[String] =
      val v = optStr(k).map(_.trim)
      v.filterNot(_.matches(form)).foreach(_ => error(k, s"must be $what"))
      v

    def formatted(k: ConfigKey, form: String, what: String): String =
      val v = str(k)
      if v.trim.nonEmpty && !v.matches(form) then error(k, s"must be $what")
      v

    def jitter(k: ConfigKey): JitterMode =
      val s = text(k)
      JitterMode.fromConfigName(s).getOrElse {
        if conf.hasPath(k.path) then
          error(k, "must be one of " + JitterMode.values.map(_.configName).mkString(", "))
        JitterMode.FULL
      }

    def storage(): StorageConfig =
      import ConfigKeys.*
      val bucket = "an S3 bucket name (3-63 lower-case letters, digits, '.', '-')"
      val targets = StorageTargets(
        region = envValue(StorageRegion, ConfigRanges.RegionForm, "an AWS Region code"),
        rawBucket = envValue(RawBucket, ConfigRanges.BucketNameForm, bucket),
        curatedBucket = envValue(CuratedBucket, ConfigRanges.BucketNameForm, bucket),
        graphBucket = envValue(GraphBucket, ConfigRanges.BucketNameForm, bucket),
        ragBucket = envValue(RagBucket, ConfigRanges.BucketNameForm, bucket),
        vectorBucket = envValue(
          VectorBucket,
          ConfigRanges.VectorBucketNameForm,
          "an S3 vector bucket name (3-63 lower-case letters, digits, '-')"
        ),
        neptuneEndpoint = envValue(
          NeptuneEndpoint,
          s"(?=.{1,253}$$)${ConfigRanges.HostNameForm}",
          "a host name of at most 253 characters with no scheme or port"
        ),
        neptuneLoaderRoleArn =
          envValue(NeptuneLoaderRoleArn, ConfigRanges.RoleArnForm, "an IAM role ARN")
      )
      val tableForm = ConfigRanges.TableNameForm
      val table = "a DynamoDB table name (3-255 letters, digits, '_', '-', '.')"
      val tables = DynamoDbTables(
        optFormatted(RunLedgerTable, tableForm, table),
        optFormatted(EntityLinkCacheTable, tableForm, table),
        optFormatted(QuerySessionTable, tableForm, table),
        optFormatted(EvidenceBundleTable, tableForm, table),
        optFormatted(ArtifactRegistryTable, tableForm, table),
        optFormatted(IdempotencyTable, tableForm, table),
        optFormatted(JobsTable, tableForm, table)
      )
      val present = tables.productIterator.collect { case Some(s: String) => s }.toVector
      if present.distinct.size != present.size then
        error(RunLedgerTable, "and the other table names must name different tables")
      val index = "an S3 Vectors index name (3-63 lower-case letters, digits, '.', '-')"
      val indexForm = ConfigRanges.BucketNameForm // same character rule and length as index names
      val indexes = VectorIndexNames(
        formatted(ResearcherProfileIndex, indexForm, index),
        formatted(CollaborationCommunityIndex, indexForm, index),
        formatted(PaperAbstractIndex, indexForm, index),
        formatted(CollaborationPathIndex, indexForm, index),
        formatted(TopicInstitutionSummaryIndex, indexForm, index)
      )
      if indexes.all.forall(_.trim.nonEmpty) && indexes.all.distinct.size != indexes.all.size then
        error(ResearcherProfileIndex, "and the other index names must be five different names")
      val neptune = NeptuneSettings(
        intIn(NeptunePort, ConfigRanges.NeptunePort),
        intIn(NeptuneQueryTimeoutMs, ConfigRanges.NeptuneQueryTimeoutMs).toLong,
        intIn(NeptuneMaxPathDepth, ConfigRanges.NeptuneMaxPathDepth),
        intIn(NeptuneMaxResultLimit, ConfigRanges.NeptuneMaxResultLimit),
        intIn(NeptuneLoadPollIntervalMs, ConfigRanges.NeptuneLoadPollIntervalMs).toLong,
        intIn(NeptuneLoadTimeoutMs, ConfigRanges.NeptuneLoadTimeoutMs).toLong
      )
      if conf.hasPath(NeptuneLoadTimeoutMs.path) && conf.hasPath(NeptuneLoadPollIntervalMs.path) &&
        neptune.loadTimeoutMs < neptune.loadPollIntervalMs
      then
        error(
          NeptuneLoadTimeoutMs,
          s"must be at least the poll interval ('${NeptuneLoadPollIntervalMs.path}')"
        )
      val retry = RetryPolicy(
        intIn(RetryMaxAttempts, ConfigRanges.RetryMaxAttempts),
        intIn(RetryBaseBackoffMs, ConfigRanges.RetryBackoffMs).toLong,
        intIn(RetryMaxBackoffMs, ConfigRanges.RetryBackoffMs).toLong,
        jitter(RetryJitter)
      )
      if conf.hasPath(RetryBaseBackoffMs.path) && conf.hasPath(RetryMaxBackoffMs.path) &&
        retry.maxBackoffMs < retry.baseBackoffMs
      then error(RetryMaxBackoffMs, s"must be at least '${RetryBaseBackoffMs.path}'")
      StorageConfig(
        targets,
        neptune,
        DynamoDbSettings(
          tables,
          intIn(DynamoDbBatchSize, ConfigRanges.DynamoDbBatchSize),
          intIn(QuerySessionTtlSeconds, ConfigRanges.QuerySessionTtlSeconds).toLong
        ),
        S3VectorsSettings(
          indexes,
          intIn(S3VectorsBatchSize, ConfigRanges.S3VectorsBatchSize),
          intIn(S3VectorsMaxTopK, ConfigRanges.S3VectorsMaxTopK)
        ),
        retry,
        intIn(ApiCallTimeoutMs, ConfigRanges.ApiCallTimeoutMs).toLong
      )

    def read(): Either[Vector[ConfigError], ScholarChainConfig] =
      import ConfigKeys.*
      val version = str(ConfigVersion)
      if version.nonEmpty && !SupportedConfigVersions.contains(version) then
        error(
          ConfigVersion,
          s"names an unsupported version (supported: ${SupportedConfigVersions.mkString(", ")})"
        )
      Removed.sortBy(_.path).foreach { removed =>
        val path = removed.path
        if conf.hasPath(path) then
          errors += ConfigError(
            path,
            None,
            removed.replacement match
              case Some(k) =>
                s"Configuration '$path' was removed in ${removed.removedIn}: '${k.path}' is the " +
                  s"single source for this setting. Remove '$path' from $file, and set " +
                  s"'${k.path}' instead."
              case None =>
                s"Configuration '$path' was removed in ${removed.removedIn}: ${removed.note}. " +
                  s"Remove '$path' from $file."
          )
      }
      val erPolicyVersion = str(ErPolicyVersion)
      if erPolicyVersion.trim.nonEmpty && !erPolicyVersion.matches(IdFormats.IdentityVersion) then
        error(
          ErPolicyVersion,
          "must be a policy version of lower-case letters, digits, '.', and '-' (for example " +
            "er-v1)"
        )
      val blocking = BlockingConfig(
        intIn(ErMaxBlockSize, ConfigRanges.MaxBlockSize),
        anyInt(ErMaxSplitInputSize),
        fallbackOrder(ErResearcherFallbackOrder),
        fallbackOrder(ErWorkFallbackOrder),
        intIn(ErTitlePrefixTokens, ConfigRanges.TitlePrefixTokens),
        intIn(ErMaxCoauthorSegments, ConfigRanges.MaxCoauthorSegments)
      )
      if conf.hasPath(ErMaxSplitInputSize.path) &&
        ConfigRanges.MaxBlockSize.contains(blocking.maxBlockSize) &&
        (blocking.maxSplitInputSize < blocking.maxBlockSize ||
          blocking.maxSplitInputSize > ConfigRanges.MaxSplitInputSizeUpperBound)
      then
        error(
          ErMaxSplitInputSize,
          s"must be in [maxBlockSize, ${ConfigRanges.MaxSplitInputSizeUpperBound}] " +
            s"(maxBlockSize is '${ErMaxBlockSize.path}')"
        )
      val er = EntityResolutionConfig(
        erPolicyVersion,
        unit(ErAcceptThreshold),
        unit(ErRejectThreshold),
        unit(ErLlmBandMin),
        unit(ErLlmBandMax),
        blocking,
        llm()
      )
      val pipeline = PipelineConfig(
        intIn(GiantTeamThreshold, ConfigRanges.GiantTeamThreshold),
        longIn(
          MaxPairExpansionPerWork,
          ConfigRanges.MaxPairExpansionPerWorkMin,
          ConfigRanges.MaxPairExpansionPerWorkMax
        ),
        ReducerConfig(
          intIn(DefaultReducers, ConfigRanges.Reducers),
          reducerOverrides(ReducerOverrides)
        ),
        codec(IntermediateCompressionCodec),
        dblpRecordTypes(DblpRecordTypes),
        intIn(DblpMaxRecordBytes, ConfigRanges.DblpMaxRecordBytes),
        LocalPipelineConfig(
          str(LocalInputRoot),
          str(LocalOutputRoot),
          intIn(LocalMaxTasks, ConfigRanges.LocalMaxTasks)
        )
      )
      val t = pipeline.giantTeamThreshold.toLong
      if conf.hasPath(GiantTeamThreshold.path) && conf.hasPath(MaxPairExpansionPerWork.path) &&
        ConfigRanges.GiantTeamThreshold.contains(pipeline.giantTeamThreshold) &&
        pipeline.maxPairExpansionPerWork < t * (t - 1) / 2
      then
        error(
          MaxPairExpansionPerWork,
          "must be at least giantTeamThreshold * (giantTeamThreshold - 1) / 2, so that every " +
            s"work that is not an oversize team expands fully ('${GiantTeamThreshold.path}')"
        )
      checkLocalRoots(pipeline.local)
      if !(er.rejectThreshold <= er.llmBandMin && er.llmBandMin <= er.llmBandMax &&
          er.llmBandMax <= er.acceptThreshold)
      then
        error(
          ErLlmBandMin,
          "violates rejectThreshold <= llmBandMin <= llmBandMax <= acceptThreshold"
        )
      val storageConfig = storage()
      val sparkConfig = spark()
      val load = LoadConfig(sparkPath(LoadOutputRoot))
      val loadOk =
        separate(LoadOutputRoot -> load.outputRoot, SparkOutputRoot -> sparkConfig.outputRoot)
      val embeddingConfig = embedding()
      val embeddingOutput =
        EmbeddingOutputConfig(sparkPath(EmbeddingOutputRoot), sparkPath(FactFileRoot))
      // Each output root is compared with the roots before it (spark, load, embedding output);
      // a root that already failed is not compared again, so one bad value reports one error.
      val sparkRoot = SparkOutputRoot -> sparkConfig.outputRoot
      val loadRoot = LoadOutputRoot -> load.outputRoot
      val embeddingRoot = EmbeddingOutputRoot -> embeddingOutput.outputRoot
      val factRoot = FactFileRoot -> embeddingOutput.factFileRoot
      val embeddingOk =
        separate(embeddingRoot, sparkRoot) & (!loadOk || separate(embeddingRoot, loadRoot))
      val factOk = separate(factRoot, sparkRoot) & (!loadOk || separate(factRoot, loadRoot)) &
        (!embeddingOk || separate(factRoot, embeddingRoot))
      val switchesConfig = switches()
      val llmConfig = runtimeLlm()
      val subsetConfig = vectorSubset()
      val runtimeOutput = RuntimeOutputConfig(sparkPath(RuntimeOutputRoot))
      // The subset output root and the runtime output root are new write locations: each must be
      // separate from every earlier output root (and from each other). As above, a root that
      // already failed is not compared again, so one bad value reports one error.
      val subsetRoot = VsOutputRoot -> subsetConfig.outputRoot
      val earlier = Vector(
        sparkRoot -> true,
        loadRoot -> loadOk,
        embeddingRoot -> embeddingOk,
        factRoot -> factOk
      )
      val subsetOk = earlier.collect { case (r, true) => r }.forall(r => separate(subsetRoot, r))
      val runtimeRoot = RuntimeOutputRoot -> runtimeOutput.root
      val _ = (earlier :+ (subsetRoot -> subsetOk))
        .collect { case (r, true) => r }
        .forall(r => separate(runtimeRoot, r))
      val environment = str(Environment)
      val config = ScholarChainConfig(
        configVersion = version,
        application = ApplicationConfig(environment),
        storage = storageConfig,
        load = load,
        identity = IdentityConfig(str(ResearcherIdentityVersion)),
        entityResolution = er,
        pipeline = pipeline,
        spark = sparkConfig,
        embedding = embeddingConfig,
        embeddingOutput = embeddingOutput,
        retrieval = RetrievalConfig(
          int(GraphLimit, 1),
          int(VectorLimit, 0),
          int(MaxPathDepth, 1),
          int(ContextTokenBudget, 1),
          str(FusionPolicyVersion),
          intIn(GraphTimeoutMs, ConfigRanges.RetrievalGraphTimeoutMs).toLong,
          intIn(MaxSecondaryOrderings, ConfigRanges.RetrievalMaxSecondaryOrderings)
        ),
        switches = switchesConfig,
        llm = llmConfig,
        vectorSubset = subsetConfig,
        queryEmbedding = queryEmbedding(),
        runtimeOutput = runtimeOutput,
        localGraph = localGraph(),
        api = api(),
        jobs = jobs(),
        graphExploration = graphExploration(),
        emulator = emulator(environment),
        operations = OperationsConfig(
          int(MaxWorkflowRetries, 0),
          int(MaxConcurrentLlmCalls, 1)
        ),
        secrets = SecretsConfig(optStr(ApiAuthSecretId))
      )
      if conf.hasPath(MaxPathDepth.path) && conf.hasPath(NeptuneMaxPathDepth.path) &&
        config.retrieval.maxPathDepth >= 1 &&
        ConfigRanges.NeptuneMaxPathDepth.contains(config.storage.neptune.maxPathDepth) &&
        config.retrieval.maxPathDepth > config.storage.neptune.maxPathDepth
      then
        error(
          MaxPathDepth,
          s"must not exceed the Neptune path bound ('${NeptuneMaxPathDepth.path}')"
        )
      // Retrieval limits must match the Phase 7 template limits they are passed to.
      val r = config.retrieval
      val neptune = config.storage.neptune
      if conf.hasPath(GraphLimit.path) && conf.hasPath(NeptuneMaxResultLimit.path) &&
        ConfigRanges.NeptuneMaxResultLimit.contains(neptune.maxResultLimit) &&
        r.graphLimit > neptune.maxResultLimit
      then
        error(
          GraphLimit,
          s"must not exceed the template result limit ('${NeptuneMaxResultLimit.path}')"
        )
      if conf.hasPath(VectorLimit.path) && conf.hasPath(S3VectorsMaxTopK.path) &&
        ConfigRanges.S3VectorsMaxTopK.contains(config.storage.s3Vectors.maxTopK) &&
        r.vectorLimit > config.storage.s3Vectors.maxTopK
      then
        error(VectorLimit, s"must not exceed the vector top-K limit ('${S3VectorsMaxTopK.path}')")
      if conf.hasPath(GraphTimeoutMs.path) && conf.hasPath(NeptuneQueryTimeoutMs.path) &&
        ConfigRanges.NeptuneQueryTimeoutMs.contains(neptune.queryTimeoutMs.toInt) &&
        r.graphTimeoutMs > neptune.queryTimeoutMs
      then
        error(
          GraphTimeoutMs,
          s"must not exceed the template query timeout ('${NeptuneQueryTimeoutMs.path}')"
        )
      if conf.hasPath(ContextTokenBudget.path) &&
        conf.hasPath(RuntimeLlmMaxInputTokensPerCall.path) &&
        r.contextTokenBudget > config.llm.maxInputTokensPerCall
      then
        error(
          ContextTokenBudget,
          s"must not exceed the prompt bound ('${RuntimeLlmMaxInputTokensPerCall.path}')"
        )
      // Phase 10 (config-v8) cross-section checks.
      val a = config.api
      if conf.hasPath(GraphTimeoutMs.path) && conf.hasPath(SynchronousDeadlineMs.path) &&
        ConfigRanges.ApiSynchronousDeadlineMs.contains(a.synchronousDeadlineMs.toInt) &&
        r.graphTimeoutMs > a.synchronousDeadlineMs
      then
        error(
          GraphTimeoutMs,
          s"must not exceed the synchronous deadline ('${SynchronousDeadlineMs.path}')"
        )
      // graphExploration.maxLimit is not compared with storage.neptune.maxResultLimit here: that
      // limit has an environment override and graphExploration is file-only, so a load-time check
      // would make lowering the template limit fail. Callers apply
      // GraphExplorationConfig.boundedBy(storage.neptune.maxResultLimit) instead.
      // A received job must finish before its message becomes visible again: the visibility
      // timeout covers every LLM call a query may make at the full request timeout.
      val l = config.llm
      val j = config.jobs
      if conf.hasPath(JobsVisibilityTimeoutSeconds.path) &&
        conf.hasPath(RuntimeLlmRequestTimeoutMs.path) &&
        conf.hasPath(RuntimeLlmMaxCallsPerQuery.path) &&
        ConfigRanges.JobsVisibilityTimeoutSeconds.contains(j.visibilityTimeoutSeconds) &&
        j.visibilityTimeoutSeconds.toLong * 1000L < l.requestTimeoutMs * l.maxCallsPerQuery
      then
        error(
          JobsVisibilityTimeoutSeconds,
          s"must cover the longest job: at least '${RuntimeLlmRequestTimeoutMs.path}' times " +
            s"'${RuntimeLlmMaxCallsPerQuery.path}', in seconds"
        )
      val all = errors.result()
      if all.isEmpty then Right(config) else Left(all)
