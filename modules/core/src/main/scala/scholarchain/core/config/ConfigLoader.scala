package scholarchain.core.config

import java.io.File
import java.net.URL
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*
import scala.util.control.NonFatal

import com.typesafe.config.*

import scholarchain.core.ids.IdFormats
import scholarchain.core.model.TimeWindow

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
  * The environment is always an injected `Map`; the loader never reads the process environment
  * except in [[loadFromProcessEnvironment]]. Typesafe's own system-environment and system-property
  * lookups are disabled. A blank environment value counts as missing everywhere: the file default
  * applies, or a required setting is reported as missing. The loader reads only the selected file
  * and the files it includes. Every include must name an existing `.conf` file, resolved relative
  * to the including file's directory (or absolute). It refuses `.env`-style files, `secrets`
  * directories, `include url(...)`, `include classpath(...)`, any include name with a URL scheme,
  * and includes of missing files; it never falls back to a URL or classpath lookup (see
  * `GuardedIncluder`). Error messages never contain configuration values.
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
          Reader(effective, file.toString, workingDir).read()
        catch
          case e: ConfigException =>
            fileError(s"Cannot load configuration file $file: ${e.getMessage}")

  private val EnvName = "[A-Z_][A-Z0-9_]*"

  private def parseAndResolve(file: File, env: Map[String, String]): Config =
    val parseOptions = ConfigParseOptions
      .defaults()
      .setSyntax(ConfigSyntax.CONF)
      .setAllowMissing(false)
      .setIncluder(GuardedIncluder(file.getAbsoluteFile.toPath.getParent))
    val parsed = ConfigFactory.parseFile(file, parseOptions)
    // Only upper-case names can be substitution targets; they cannot collide with the
    // lower-case `scholarchain` tree. A blank value counts as missing, so `${?VAR}` leaves the
    // file default in place (or leaves a required setting missing).
    val envRoot = ConfigFactory.parseMap(
      env.filter((k, v) => k.matches(EnvName) && v.trim.nonEmpty).asJava
    )
    parsed
      .withFallback(envRoot)
      .resolve(ConfigResolveOptions.defaults().setUseSystemEnvironment(false))

  private def environmentOverrides(env: Map[String, String]): Config =
    val overrides = for
      key <- ConfigKeys.all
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
  private final class Reader(conf: Config, file: String, workingDir: Path):
    private val errors = Vector.newBuilder[ConfigError]

    private def where(k: ConfigKey): String = k.envVar match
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
          case _: ConfigException.WrongType =>
            error(k, "has the wrong type")
            default
          case NonFatal(_) =>
            error(k, "cannot be read")
            default

    def str(k: ConfigKey): String =
      val v = raw(k, "")(conf.getString)
      if conf.hasPath(k.path) && v.trim.isEmpty then error(k, "is blank (required)")
      v

    def optStr(k: ConfigKey): Option[String] =
      if conf.hasPath(k.path) then Some(raw(k, "")(conf.getString)).filter(_.trim.nonEmpty)
      else None

    def int(k: ConfigKey, min: Int): Int =
      val v = raw(k, min)(conf.getInt)
      if v < min then error(k, s"must be >= $min")
      v

    def long(k: ConfigKey, min: Long): Long =
      val v = raw(k, min)(conf.getLong)
      if v < min then error(k, s"must be >= $min")
      v

    def intIn(k: ConfigKey, range: Range.Inclusive): Int =
      val v = raw(k, range.start)(conf.getInt)
      if !range.contains(v) then error(k, s"must be in [${range.start}, ${range.end}]")
      v

    def longIn(k: ConfigKey, min: Long, max: Long): Long =
      val v = raw(k, min)(conf.getLong)
      if v < min || v > max then error(k, s"must be in [$min, $max]")
      v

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

    def windows(k: ConfigKey): Vector[TimeWindow] =
      val spec = str(k)
      val Form = raw"\s*(\d{4})\s*-\s*(\d{4})\s*".r
      val parts = spec.split(',').toVector.filter(_.trim.nonEmpty)
      val parsed = parts.map {
        case Form(s, e) => Some(TimeWindow(s.toInt, e.toInt))
        case _          => None
      }
      if spec.trim.nonEmpty && (parts.isEmpty || parsed.contains(None)) then
        error(k, "must be a comma-separated list of START-END year windows, for example 2016-2020")
        Vector.empty
      else
        val ws = parsed.flatten
        ws.filter(w => w.startYear > w.endYear).foreach { w =>
          error(k, s"contains window ${w.label} whose start year is after its end year")
        }
        ws

    def read(): Either[Vector[ConfigError], ScholarChainConfig] =
      import ConfigKeys.*
      val version = str(ConfigVersion)
      if version.nonEmpty && !SupportedConfigVersions.contains(version) then
        error(
          ConfigVersion,
          s"names an unsupported version (supported: ${SupportedConfigVersions.mkString(", ")})"
        )
      val erPolicyVersion = str(ErPolicyVersion)
      if erPolicyVersion.trim.nonEmpty && !erPolicyVersion.matches(IdFormats.IdentityVersion) then
        error(
          ErPolicyVersion,
          "must be a policy version of lower-case letters, digits, '.', and '-' (for example " +
            "er-v1)"
        )
      val blocking = BlockingConfig(
        intIn(ErMaxBlockSize, ConfigRanges.MaxBlockSize),
        raw(ErMaxSplitInputSize, 0)(conf.getInt),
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
        blocking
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
      val config = ScholarChainConfig(
        configVersion = version,
        application = ApplicationConfig(str(Environment), str(Region)),
        storage =
          StorageConfig(str(RawBucket), str(CuratedBucket), str(GraphBucket), str(RagBucket)),
        neptune = NeptuneConfig(
          str(NeptuneEndpoint),
          int(NeptunePort, 1),
          long(NeptuneQueryTimeoutMs, 1)
        ),
        dynamodb = DynamoDbConfig(str(MetricsTable), str(EvidenceTable)),
        s3Vectors = S3VectorsConfig(
          str(VectorBucket),
          str(ResearcherIndex),
          str(CommunityIndex),
          str(AbstractIndex),
          str(PathIndex),
          str(TopicInstitutionIndex)
        ),
        identity = IdentityConfig(str(ResearcherIdentityVersion)),
        entityResolution = er,
        pipeline = pipeline,
        graph = GraphConfig(
          str(GraphPolicyVersion),
          windows(GraphWindows),
          int(MaxRepresentativeWorkIds, 1),
          str(CommunityAlgorithm),
          int(CommunityMaxIterations, 1),
          str(BridgeAlgorithm),
          int(BridgeSampleSize, 1),
          raw(BridgeRandomSeed, 0L)(conf.getLong)
        ),
        retrieval = RetrievalConfig(
          int(GraphLimit, 1),
          int(VectorLimit, 0),
          int(MaxPathDepth, 1),
          int(ContextTokenBudget, 1),
          str(FusionPolicyVersion)
        ),
        models = ModelsConfig(
          str(EmbeddingModel),
          str(SynthesisModel),
          str(VerificationModel),
          str(AdjudicationModel)
        ),
        operations = OperationsConfig(
          long(SynchronousDeadlineMs, 1),
          int(MaxWorkflowRetries, 0),
          int(MaxConcurrentLlmCalls, 1)
        ),
        secrets = SecretsConfig(optStr(ApiAuthSecretId))
      )
      val all = errors.result()
      if all.isEmpty then Right(config) else Left(all)
