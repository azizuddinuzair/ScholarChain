package scholarchain.core

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.*

object EmbeddingConfigSuite:
  /** The embedding defaults in config/scholarchain.conf (Phase 8 work order values). */
  val defaultEmbedding: EmbeddingConfig = EmbeddingConfig(
    provider = EmbeddingProvider.VOYAGE,
    model = "voyage-4",
    dimension = 1024,
    dtype = EmbeddingDtype.FLOAT,
    endpoint = "https://api.voyageai.com/v1/embeddings",
    apiKeyEnvVar = "SCHOLARCHAIN_VOYAGE_API_KEY",
    maxInputsPerRequest = 128,
    maxTokensPerRequest = 100000L,
    throttle = EmbeddingThrottle(500, 2000000L),
    tokenCap = 150000000L,
    freeAllowanceTokens = 200000000L,
    pricePerMillionTokensUsd = 0.06,
    estimate = EmbeddingEstimate(3, 4),
    retry = RetryPolicy(5, 500L, 20000L, JitterMode.FULL),
    requestTimeoutMs = 60000L,
    maxRenderedTextChars = 2000
  )

/** config-v6: the embedding and embeddingOutput sections. */
class EmbeddingConfigSuite extends munit.FunSuite:
  import EmbeddingConfigSuite.defaultEmbedding

  private val repoRoot: Path =
    Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.isRegularFile(p.resolve("config/scholarchain.conf")))
      .getOrElse(fail("config/scholarchain.conf not found above the working directory"))

  private val defaultsInclude =
    s"""include file("${repoRoot
        .resolve("config/scholarchain.conf")
        .toString
        .replace("\\", "\\\\")}")"""

  private val requiredEnv: Map[String, String] = Map(
    "SCHOLARCHAIN_ENVIRONMENT" -> "test-env",
    "SCHOLARCHAIN_EMBEDDING_MODEL_ID" -> "test-embedding",
    "SCHOLARCHAIN_SYNTHESIS_MODEL_ID" -> "test-synthesis",
    "SCHOLARCHAIN_VERIFICATION_MODEL_ID" -> "test-verification"
  )

  /** A value that must never appear in configuration, a message, or a loaded setting. */
  private val FakeKey = "pa-test-not-a-real-key-0123456789"

  private val tempDir = FunFixture[Path](
    setup = _ => Files.createTempDirectory("scholarchain-embedding-config-test"),
    teardown = dir =>
      Files.walk(dir).iterator().asScala.toVector.reverse.foreach(p => Files.deleteIfExists(p))
  )

  private def load(env: Map[String, String]) = ConfigLoader.load(env, repoRoot)

  private def loaded(env: Map[String, String]): ScholarChainConfig =
    load(env).fold(es => fail(es.map(_.message).mkString("\n")), identity)

  private def errorsFor(env: Map[String, String]): Vector[ConfigError] =
    load(env).fold(identity, c => fail(s"expected errors, loaded $c"))

  private def overlay(dir: Path, name: String, lines: String*): Map[String, String] =
    val p = dir.resolve(name)
    Files.write(
      p,
      (defaultsInclude +: lines).mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8)
    )
    requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> p.toString)

  private def fileErrors(dir: Path, name: String, lines: String*): Vector[ConfigError] =
    errorsFor(overlay(dir, name, lines*))

  private def fileLoaded(dir: Path, name: String, lines: String*): ScholarChainConfig =
    loaded(overlay(dir, name, lines*))

  private val E = "scholarchain.embedding"

  test("embedding and output defaults load from config/scholarchain.conf") {
    val c = loaded(requiredEnv)
    assertEquals(c.embedding, defaultEmbedding)
    assertEquals(c.embeddingOutput, EmbeddingOutputConfig("target/embeddings", "target/facts"))
    assertEquals(c.embedding.embeddingModelVersion, "voyage-4/1024/float")
    assertEquals(c.embedding.requireAdapter, Right(EmbeddingProvider.VOYAGE))
  }

  test("every embedding key is file-only; only the two output roots have variables") {
    val withEnv = ConfigKeys.embeddingKeys.filter(_.envVar.isDefined)
    assertEquals(
      withEnv.flatMap(_.envVar),
      Vector("SCHOLARCHAIN_EMBEDDING_OUTPUT_ROOT", "SCHOLARCHAIN_FACT_FILE_ROOT")
    )
    assert(ConfigKeys.embeddingKeys.forall(ConfigKeys.all.contains))
    // The key variable is a value of a setting, never a configuration variable.
    assert(!ConfigKeys.environmentVariables.contains("SCHOLARCHAIN_VOYAGE_API_KEY"))
    // Variables shaped like embedding overrides are not read: the file values stay.
    val c = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_EMBEDDING_TOKEN_CAP" -> "999999999",
        "SCHOLARCHAIN_EMBEDDING_PROVIDER" -> "fake"
      )
    )
    assertEquals(c.embedding, defaultEmbedding)
  }

  test("the output roots take environment overrides and stay apart from other outputs") {
    val c = loaded(
      requiredEnv ++ Map(
        "SCHOLARCHAIN_EMBEDDING_OUTPUT_ROOT" -> "target/emb-alt",
        "SCHOLARCHAIN_FACT_FILE_ROOT" -> "target/facts-alt"
      )
    )
    assertEquals(c.embeddingOutput, EmbeddingOutputConfig("target/emb-alt", "target/facts-alt"))
    Vector(
      "SCHOLARCHAIN_EMBEDDING_OUTPUT_ROOT" -> "target/graph",
      "SCHOLARCHAIN_EMBEDDING_OUTPUT_ROOT" -> "target/graph/emb",
      "SCHOLARCHAIN_EMBEDDING_OUTPUT_ROOT" -> "target/load/emb",
      "SCHOLARCHAIN_EMBEDDING_OUTPUT_ROOT" -> "target",
      "SCHOLARCHAIN_FACT_FILE_ROOT" -> "target/embeddings/facts",
      "SCHOLARCHAIN_FACT_FILE_ROOT" -> "evaluation/facts",
      "SCHOLARCHAIN_FACT_FILE_ROOT" -> "target/../facts"
    ).foreach { (name, value) =>
      val errors = errorsFor(requiredEnv + (name -> value))
      assert(errors.nonEmpty, s"$name=$value")
      assert(errors.forall(_.envVar.contains(name)), s"$name=$value: $errors")
    }
  }

  tempDir.test("a file cannot copy the API key into a setting through ${?VAR}") { dir =>
    val env = overlay(
      dir,
      "steal.conf",
      "scholarchain.application.environment = ${?SCHOLARCHAIN_VOYAGE_API_KEY}"
    ) - "SCHOLARCHAIN_ENVIRONMENT" + ("SCHOLARCHAIN_VOYAGE_API_KEY" -> FakeKey)
    val errors = errorsFor(env)
    assertEquals(errors.map(_.path), Vector("scholarchain.application.environment"))
    assert(errors.forall(!_.message.contains(FakeKey)), errors)
    // Other secret shapes are hidden too; ordinary variables still substitute.
    Vector("AWS_SECRET_ACCESS_KEY", "GITHUB_TOKEN", "DB_PASSWORD", "X_SECRET").foreach { n =>
      val e2 = overlay(dir, s"steal-$n.conf", s"scholarchain.application.environment = $${?$n}") -
        "SCHOLARCHAIN_ENVIRONMENT" + (n -> FakeKey)
      assertEquals(errorsFor(e2).map(_.path), Vector("scholarchain.application.environment"), n)
    }
    val ok = overlay(dir, "ok.conf", "scholarchain.application.environment = ${?MY_ENV_NAME}") -
      "SCHOLARCHAIN_ENVIRONMENT" + ("MY_ENV_NAME" -> "from-shell")
    assertEquals(loaded(ok).application.environment, "from-shell")
    // With the key set in the environment, the loaded configuration never contains it.
    val c = loaded(requiredEnv + ("SCHOLARCHAIN_VOYAGE_API_KEY" -> FakeKey))
    assert(!c.toString.contains(FakeKey))
    assertEquals(c.embedding.apiKeyEnvVar, "SCHOLARCHAIN_VOYAGE_API_KEY")
  }

  tempDir.test("apiKeyEnvVar must be a secret-shaped variable NAME, never a key") { dir =>
    Vector(
      FakeKey, // a key-like value
      "scholarchain_voyage_api_key",
      "SCHOLARCHAIN_VOYAGE", // not secret-shaped, so it could be substituted
      "SCHOLARCHAIN_ENVIRONMENT"
    ).zipWithIndex.foreach { (v, i) =>
      val errors = fileErrors(dir, s"key-$i.conf", s"""$E.apiKeyEnvVar = "$v"""")
      assertEquals(errors.map(_.path), Vector(s"$E.apiKeyEnvVar"), v)
      assert(errors.forall(!_.message.contains(FakeKey)), errors)
    }
    assertEquals(
      fileLoaded(
        dir,
        "other.conf",
        s"""$E.apiKeyEnvVar = "OTHER_VOYAGE_API_KEY""""
      ).embedding.apiKeyEnvVar,
      "OTHER_VOYAGE_API_KEY"
    )
  }

  tempDir.test("provider: voyage, bedrock, fake; bedrock loads but has no adapter yet") { dir =>
    val bedrock = fileLoaded(dir, "bedrock.conf", s"""$E.provider = "bedrock"""")
    val refused = bedrock.embedding.requireAdapter.left.toOption.getOrElse(fail("bedrock started"))
    assert(refused.message.contains("Phase 9"), refused)
    assertEquals(refused.path, s"$E.provider")
    assertEquals(bedrock.embedding.embeddingModelVersion, "bedrock:voyage-4/1024/float")
    val fake = fileLoaded(dir, "fake.conf", s"""$E.provider = "fake"""", s"$E.dimension = 8")
    assertEquals(fake.embedding.requireAdapter, Right(EmbeddingProvider.FAKE))
    // A fake vector never shares a model version (and so a vector key) with a real one.
    assertEquals(fake.embedding.embeddingModelVersion, "fake:voyage-4/8/float")
    val errors = fileErrors(dir, "openai.conf", s"""$E.provider = "openai"""")
    assertEquals(errors.map(_.path), Vector(s"$E.provider"))
    assertEquals(
      fileErrors(dir, "int8.conf", s"""$E.dtype = "int8"""").map(_.path),
      Vector(s"$E.dtype")
    )
  }

  tempDir.test("dimension: any of 1..4096 for fake, only 256/512/1024/2048 for voyage") { dir =>
    Vector(256, 512, 1024, 2048).foreach(d =>
      assertEquals(fileLoaded(dir, s"v$d.conf", s"$E.dimension = $d").embedding.dimension, d)
    )
    Vector(768, 1, 4096).foreach(d =>
      assertEquals(
        fileErrors(dir, s"bad$d.conf", s"$E.dimension = $d").map(_.path),
        Vector(s"$E.dimension")
      )
    )
    Vector(0, 4097).foreach(d =>
      assertEquals(
        fileErrors(dir, s"fake$d.conf", s"""$E.provider = "fake"""", s"$E.dimension = $d")
          .map(_.path),
        Vector(s"$E.dimension")
      )
    )
    assertEquals(
      fileLoaded(
        dir,
        "fake768.conf",
        s"""$E.provider = "fake"""",
        s"$E.dimension = 768"
      ).embedding.dimension,
      768
    )
  }

  tempDir.test("request limits, throttle, cap, and timeouts are range-checked at their bounds") {
    dir =>
      // Each case: key, low bound, high bound. Other keys keep defaults that stay consistent.
      Vector(
        ("maxInputsPerRequest", 1L, 1000L, Vector.empty[String]),
        ("maxTokensPerRequest", 1000L, 320000L, Vector(s"$E.throttle.tokensPerMinute = 8000000")),
        ("throttle.requestsPerMinute", 1L, 2000L, Vector.empty[String]),
        ("throttle.tokensPerMinute", 100000L, 8000000L, Vector.empty[String]),
        ("tokenCap", 1L, 1000000000L, Vector.empty[String]),
        ("requestTimeoutMs", 1000L, 600000L, Vector.empty[String]),
        ("maxRenderedTextChars", 1L, 100000L, Vector.empty[String]),
        ("retry.maxAttempts", 1L, 20L, Vector.empty[String])
      ).foreach { (key, lo, hi, extra) =>
        val path = s"$E.$key"
        def lines(v: Long) = extra :+ s"$path = $v"
        assert(load(overlay(dir, s"$key-lo.conf", lines(lo)*)).isRight, s"$key=$lo")
        assert(load(overlay(dir, s"$key-hi.conf", lines(hi)*)).isRight, s"$key=$hi")
      }
      Vector(
        "maxInputsPerRequest" -> 0L,
        "maxInputsPerRequest" -> 1001L,
        "maxTokensPerRequest" -> 0L,
        "maxTokensPerRequest" -> 320001L,
        "throttle.requestsPerMinute" -> 2001L,
        "throttle.tokensPerMinute" -> 8000001L,
        "tokenCap" -> 0L,
        "tokenCap" -> 1000000001L,
        "freeAllowanceTokens" -> -1L,
        "requestTimeoutMs" -> 999L,
        "maxRenderedTextChars" -> 0L,
        "estimate.conservativeCharsPerToken" -> 0L,
        "estimate.typicalCharsPerToken" -> 17L,
        "retry.maxAttempts" -> 21L
      ).foreach { (key, v) =>
        val errors = fileErrors(dir, s"$key-$v.conf", s"$E.$key = $v")
        assert(errors.map(_.path).contains(s"$E.$key"), s"$key=$v: $errors")
        assert(errors.forall(_.envVar.isEmpty), s"$key=$v: file-only keys name no variable")
      }
      Vector("-0.01", "1000.5").foreach { v =>
        assertEquals(
          fileErrors(dir, s"price$v.conf", s"$E.pricePerMillionTokensUsd = $v").map(_.path),
          Vector(s"$E.pricePerMillionTokensUsd")
        )
      }
      assertEquals(
        fileErrors(dir, "frac.conf", s"$E.tokenCap = 1.5e8").map(_.path),
        Vector(s"$E.tokenCap")
      )
  }

  tempDir.test(
    "cross checks: request tokens vs throttle, estimate order, backoff, text vs request"
  ) { dir =>
    assertEquals(
      fileErrors(dir, "tpm.conf", s"$E.throttle.tokensPerMinute = 50000").map(_.path),
      Vector(s"$E.maxTokensPerRequest")
    )
    assertEquals(
      fileErrors(dir, "est.conf", s"$E.estimate.conservativeCharsPerToken = 5").map(_.path),
      Vector(s"$E.estimate.conservativeCharsPerToken")
    )
    assertEquals(
      fileErrors(dir, "backoff.conf", s"$E.retry.maxBackoffMs = 100").map(_.path),
      Vector(s"$E.retry.maxBackoffMs")
    )
    assertEquals(
      fileErrors(dir, "fit.conf", s"$E.maxTokensPerRequest = 600").map(_.path),
      Vector(s"$E.maxRenderedTextChars")
    )
    assertEquals(
      fileErrors(dir, "jitter.conf", s"""$E.retry.jitter = "equal"""").map(_.path),
      Vector(s"$E.retry.jitter")
    )
  }

  tempDir.test("endpoint: https anywhere, http only on loopback, no credentials or query") { dir =>
    Vector(
      "http://api.voyageai.com/v1/embeddings",
      "https://user:pw@api.voyageai.com/v1/embeddings",
      "https://api.voyageai.com/v1/embeddings?key=abc",
      "https://api.voyageai.com/v1/embeddings#x",
      "ftp://api.voyageai.com/",
      "https:///v1/embeddings",
      "not a url"
    ).zipWithIndex.foreach { (u, i) =>
      val errors = fileErrors(dir, s"ep-$i.conf", s"""$E.endpoint = "$u"""")
      assertEquals(errors.map(_.path), Vector(s"$E.endpoint"), u)
      assert(errors.forall(!_.message.contains("pw@")), errors)
    }
    Vector(
      "http://127.0.0.1:8089/v1/embeddings",
      "http://localhost:9000/v1/embeddings",
      "http://[::1]:9000/v1/embeddings",
      "https://example.org/embeddings"
    ).zipWithIndex.foreach { (u, i) =>
      assertEquals(fileLoaded(dir, s"ok-$i.conf", s"""$E.endpoint = "$u"""").embedding.endpoint, u)
    }
  }

  tempDir.test("a missing embedding key fails and says it is file-only") { dir =>
    val p = dir.resolve("missing.conf")
    val base = Files.readString(repoRoot.resolve("config/scholarchain.conf"))
    val without = base.replace("    tokenCap = 150000000\n", "")
    assert(without != base, "the default file must contain the tokenCap line")
    Files.writeString(p, without)
    val errors = errorsFor(requiredEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> p.toString))
    assertEquals(errors.map(_.path), Vector(s"$E.tokenCap"))
    assert(errors.head.message.contains("no environment variable overrides it"), errors)
  }

  test("estimates: tokens = ceil(characters / chars per token)") {
    val e = EmbeddingEstimate(3, 4)
    assertEquals(e.conservativeTokens(0L), 0L)
    assertEquals(e.conservativeTokens(1L), 1L)
    assertEquals(e.conservativeTokens(3L), 1L)
    assertEquals(e.conservativeTokens(4L), 2L)
    assertEquals(e.typicalTokens(2000L), 500L)
    assertEquals(e.conservativeTokens(2000L), 667L)
    assertEquals(e.conservativeTokens(Long.MaxValue), (Long.MaxValue - 1L) / 3L + 1L)
  }

  test("model version: provider prefix, model, dimension, dtype") {
    assertEquals(
      EmbeddingConfig
        .modelVersion(EmbeddingProvider.VOYAGE, "voyage-4", 1024, EmbeddingDtype.FLOAT),
      "voyage-4/1024/float"
    )
    assertEquals(
      EmbeddingConfig.modelVersion(EmbeddingProvider.FAKE, "voyage-4", 1024, EmbeddingDtype.FLOAT),
      "fake:voyage-4/1024/float"
    )
    assertEquals(
      EmbeddingProvider.values.toVector.map(_.configName),
      Vector("voyage", "bedrock", "fake")
    )
  }

  test("config/local-placeholders.conf inherits the embedding defaults and holds no key") {
    val c = loaded(Map("SCHOLARCHAIN_CONFIG_FILE" -> "config/local-placeholders.conf"))
    assertEquals(c.embedding, defaultEmbedding)
    val text = Files.readString(repoRoot.resolve("config/local-placeholders.conf"))
    assert(!text.contains("pa-"), "no Voyage-style key value")
    assert(!text.linesIterator.exists(l => !l.trim.startsWith("#") && l.contains("VOYAGE_API_KEY")))
  }
