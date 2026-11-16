package scholarchain.entityresolution

import java.nio.file.{Files, Path, Paths}

import scholarchain.core.config.LlmAdjudicationConfig
import scholarchain.core.model.{SourceRef, SourceType}
import scholarchain.entityresolution.scoring.ScoringPolicy

/** Shared values for the decision, prompt, and adjudication suites. */
object ErTestSupport:

  /** The repository root (the forked test JVM may start in the module directory). */
  def repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("config/scholarchain.conf")))
      .getOrElse(throw new IllegalStateException("repository root not found"))

  val Digest = "357c53fb659c5076de1d65ccb0b397446227b71a42be9d1603d46168015c9e4b"

  val Llm: LlmAdjudicationConfig = LlmAdjudicationConfig(
    endpoint = "http://127.0.0.1:11434",
    model = "qwen2.5:3b",
    modelDigest = Digest,
    numCtx = 2048,
    numPredict = 200,
    temperature = 0.0,
    seed = 441,
    requestTimeoutMs = 120000,
    maxAdjudicationsPerRun = 300,
    cacheDir = "evaluation/entity-resolution/adjudication-cache",
    promptFieldTokenBudget = 64
  )

  /** The `er-v1` policy with the thresholds of `config/scholarchain.conf` at this phase. */
  val Policy: ScoringPolicy = policy()

  def policy(
      accept: Double = 0.93,
      reject: Double = 0.35,
      bandMin: Double = 0.65,
      bandMax: Double = 0.93
  ): ScoringPolicy =
    ScoringPolicy
      .of("er-v1", accept, reject, bandMin, bandMax)
      .fold(e => throw new IllegalArgumentException(e.mkString("; ")), identity)

  val RunId = "sc:run:" + "ab" * 32
  val DecidedAt = "2026-11-15T00:00:00Z"

  val Sources: Vector[SourceRef] = Vector(
    SourceRef(SourceType.DBLP, "conf/icde/Example2020", "2026-11-01"),
    SourceRef(SourceType.OPENALEX, "W2741809807", "2026-11-01")
  )

  val MentionA = "sc:mention:" + "1" * 64
  val MentionB = "sc:mention:" + "2" * 64
  val WorkSource = "DBLP:conf/icde/Example2020"
  val WorkTarget = "doi:10.1000/example"
