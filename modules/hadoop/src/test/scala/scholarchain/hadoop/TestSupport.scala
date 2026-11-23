package scholarchain.hadoop

import java.nio.file.{Files, Path, Paths}

import scholarchain.core.config.{BlockingConfig, CompressionCodecName, ReducerConfig}
import scholarchain.core.ids.RunId
import scholarchain.core.model.RunInputs
import scholarchain.hadoop.common.{PipelineSettings, TaskSettings}

/** Test-only limits from `hadoop-test.properties` on the test classpath (D75). A JVM system
  * property `scholarchain.test.<key>` overrides the file. A missing, non-numeric, or non-positive
  * value fails loudly instead of falling back silently.
  */
object TestConfig:
  val Resource = "hadoop-test.properties"

  private lazy val props: java.util.Properties =
    val p = new java.util.Properties()
    val in = Option(getClass.getClassLoader.getResourceAsStream(Resource))
      .getOrElse(throw new IllegalStateException(s"test resource $Resource not found"))
    try p.load(in)
    finally in.close()
    p

  def seconds(key: String): Long =
    val text = sys.props
      .get(s"scholarchain.test.$key")
      .orElse(Option(props.getProperty(key)))
      .getOrElse(throw new IllegalStateException(s"$Resource lacks $key"))
      .trim
    text.toLongOption
      .filter(_ >= 1)
      .getOrElse(
        throw new IllegalStateException(s"test limit $key is not whole seconds >= 1: '$text'")
      )

/** Shared test fixtures and paths. Tests run with the repository root as working directory. */
object TestSupport:
  val repoRoot: Path = Paths.get(sys.props("user.dir")).toAbsolutePath.normalize
  val dtd: Path = repoRoot.resolve("datasets/samples/dblp/dblp.dtd")
  val fixtures: Path = repoRoot.resolve("modules/hadoop/src/test/resources/fixtures")

  def fixture(rel: String): Path = fixtures.resolve(rel)

  /** A fresh directory under the module's target directory. */
  def workDir(name: String): Path =
    val base = repoRoot.resolve("modules/hadoop/target/test-work")
    Files.createDirectories(base)
    Files.createTempDirectory(base, name + "-")

  val runId: String =
    RunId
      .of(
        RunInputs(
          "run-manifest-v1",
          "test",
          "test",
          "sha256:" + "0" * 64,
          Map.empty,
          Map.empty,
          Map.empty
        ),
        1
      )
      .toOption
      .get

  val blocking: BlockingConfig =
    BlockingConfig(
      200,
      20000,
      Vector("RESEARCHER_COAUTHOR", "RESEARCHER_AFFILIATION"),
      Vector("WORK_FULL_TITLE", "WORK_VENUE"),
      4,
      8
    )

  val retainedTypes: Vector[String] =
    Vector("article", "inproceedings", "incollection", "book", "phdthesis", "mastersthesis")

  def settings(reducers: Int = 2, giant: Int = 100, maxPairs: Long = 499500L): PipelineSettings =
    PipelineSettings(
      runId,
      "er-v1",
      blocking,
      giant,
      maxPairs,
      retainedTypes,
      CompressionCodecName.SNAPPY,
      ReducerConfig(reducers, Map.empty),
      PipelineSettings.DefaultMaxRecordBytes
    )

  def taskSettings(stageId: String = "J01-dblp-extract"): TaskSettings =
    TaskSettings(
      runId,
      stageId,
      "er-v1",
      blocking,
      100,
      499500L,
      retainedTypes.toSet,
      PipelineSettings.DefaultMaxRecordBytes
    )
