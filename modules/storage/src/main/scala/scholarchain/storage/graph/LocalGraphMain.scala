package scholarchain.storage.graph

import java.lang.management.ManagementFactory
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.{
  ConfigLoader,
  HeapSize,
  LocalGraphConfig,
  ScholarChainConfig,
  SubsetSource
}
import scholarchain.core.storage.{
  BucketRole,
  S3Layout,
  S3Location,
  VectorSubsetContract,
  VectorSubsetManifest
}
import scholarchain.core.wire.Wire
import scholarchain.storage.objectstore.{ObjectStore, S3ObjectBackend}
import scholarchain.storage.vector.VectorSubsetSnapshot

/** One timed template call of the latency probe. */
final case class TemplateProbe(
    template: String,
    parameters: String,
    ok: Boolean,
    results: Int,
    detail: String,
    firstMs: Double,
    repeatMs: Double
):
  def toJson: ujson.Obj = ujson.Obj(
    "template" -> template,
    "parameters" -> parameters,
    "ok" -> ok,
    "results" -> results,
    "detail" -> detail,
    "firstMs" -> firstMs,
    "repeatMs" -> repeatMs
  )

/** Heap bound of the local graph backend JVM, from config (`localGraph.maxHeap`,
  * `SCHOLARCHAIN_LOCAL_GRAPH_MAX_HEAP`): the JVM must be started with an explicit heap maximum
  * (`-Xmx<size>` or `-XX:MaxHeapSize=<size>`), and that explicit value must not exceed the bound.
  * The check compares the explicit JVM argument, not `Runtime.maxMemory()`, which usually reports a
  * little less than `-Xmx`.
  */
object HeapBound:
  private val MaxHeapSizeFlag = "-XX:MaxHeapSize="

  /** The effective explicit heap maximum among the JVM arguments: the last `-Xmx` or
    * `-XX:MaxHeapSize=` wins, as in the JVM. Left when none is present or the last one cannot be
    * parsed.
    */
  def explicitMaxHeapBytes(jvmArguments: Seq[String]): Either[String, Long] =
    jvmArguments.reverseIterator
      .collectFirst {
        case a if a.startsWith("-Xmx")          => a.stripPrefix("-Xmx")
        case a if a.startsWith(MaxHeapSizeFlag) => a.stripPrefix(MaxHeapSizeFlag)
      }
      .toRight("start the local graph JVM with an explicit -Xmx (heap bound)")
      .flatMap(v =>
        HeapSize
          .parse(v)
          .map(_.bytes)
          .toRight("the JVM heap maximum argument is not in the -Xmx<digits>[k|m|g] form")
      )

  /** Right(explicit -Xmx bytes) when the JVM was started with an explicit heap maximum that the
    * configured bound admits.
    */
  def check(bound: LocalGraphConfig, jvmArguments: Seq[String]): Either[String, Long] =
    explicitMaxHeapBytes(jvmArguments).flatMap { xmx =>
      if bound.admitsJvmMaxHeap(xmx) then Right(xmx)
      else
        Left(
          s"JVM explicit max heap $xmx bytes exceeds the configured bound localGraph.maxHeap = " +
            s"${bound.maxHeap.text} (${bound.maxHeap.bytes} bytes); start the JVM with " +
            s"${bound.maxHeap.xmxOption} or less"
        )
    }

/** Loads the real load files into the [[LocalGraphStore]], reports counts, heap after load, and
  * load time, and times every template (T1 to T9) on five parameter sets taken deterministically
  * from the loaded graph (top researchers by distinct coauthors in the all-years window, their
  * communities, works, and pairs). Writes `local-graph-report.json` to a fresh folder
  * `<runtimeOutput.root>/local-graph/run=<hex>/attempt=NNN/`. Reads only; makes no network call.
  *
  * The heap bound comes from config (`localGraph.maxHeap`, default 3g); the JVM must be started
  * with an explicit -Xmx at most that size (for example `config.localGraph.maxHeap.xmxOption`), or
  * the run is refused ([[HeapBound]]). There is no heap argument; the former `--max-heap` argument
  * is refused.
  *
  * Arguments:
  *   - `--graph-run-id <id>`: default, the graph run of the configured vector subset snapshot
  *     (`vectorSubset.serving`: `localDir` for the local source, `s3ManifestKey` for s3).
  *   - `--expect-manifest-sha256 <hex>`: refuse unless the load-files manifest has this SHA-256.
  */
object LocalGraphMain:
  private def arg(args: Array[String], name: String): Option[String] =
    args.sliding(2).collectFirst { case Array(`name`, v) => v }

  private def die(msg: String): Nothing =
    System.err.println(s"LocalGraphMain: $msg")
    sys.exit(2)

  /** The graph run of the configured vector subset snapshot, read from its manifest
    * (`vectorSubset.serving.source`): LOCAL reads `localDir`; S3 reads `s3ManifestKey` from the RAG
    * bucket through the live S3 object store (bucket from `storage.ragBucket`). Reads only.
    */
  def graphRunFromSubset(config: ScholarChainConfig): Either[String, String] =
    graphRunFromSubset(
      config,
      () =>
        S3ObjectBackend
          .store(config.storage, config.emulator)
          .left
          .map(_.map(_.message).mkString("; "))
    )

  /** [[graphRunFromSubset]] with the object store of the S3 source injected (tests pass a fake).
    * `s3Objects` is called only for the S3 source; the LOCAL source never touches it.
    */
  def graphRunFromSubset(
      config: ScholarChainConfig,
      s3Objects: () => Either[String, ObjectStore]
  ): Either[String, String] =
    val serving = config.vectorSubset.serving
    def decode(where: String, text: String): Either[String, String] =
      Wire
        .decode[VectorSubsetManifest](text)
        .left
        .map(es => s"$where: ${es.map(_.message).mkString("; ")}")
        .map(_.graphRunId)
    serving.source match
      case SubsetSource.LOCAL =>
        serving.localDir
          .toRight(
            "no --graph-run-id and no vectorSubset.serving.localDir (SCHOLARCHAIN_VECTOR_SUBSET_DIR)"
          )
          .flatMap { dir =>
            val p = Paths.get(dir).resolve(VectorSubsetContract.ManifestFileName)
            decode(p.toString, Files.readString(p))
          }
      case SubsetSource.S3 =>
        for
          key <- serving.s3ManifestKey.toRight(
            "no --graph-run-id and no vectorSubset.serving.s3ManifestKey " +
              "(SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY) for vectorSubset.serving.source = s3"
          )
          _ <- VectorSubsetSnapshot.prefixOf(key)
          objects <- s3Objects()
          found <- objects.get(S3Location(BucketRole.RAG, key))
          obj <- found.toRight(s"$key is absent from the RAG bucket")
          runId <- decode(key, new String(obj.byteArray, StandardCharsets.UTF_8))
        yield runId

  def main(args: Array[String]): Unit =
    val config = ConfigLoader.loadOrThrow(sys.env, Paths.get("").toAbsolutePath)
    if args.contains("--max-heap") then
      die("--max-heap is no longer accepted; the bound is localGraph.maxHeap in config")
    val maxHeap = config.localGraph.maxHeap.bytes
    val explicitXmx = HeapBound
      .check(config.localGraph, ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toSeq)
      .fold(die, identity)
    val jvmMax = Runtime.getRuntime.maxMemory()
    val graphRunId = arg(args, "--graph-run-id")
      .map(Right(_))
      .getOrElse(graphRunFromSubset(config))
      .fold(die, identity)
    val hex = S3Layout.runHex(graphRunId).fold(es => die(es.map(_.message).mkString), identity)
    val parent = Paths.get(config.runtimeOutput.root).resolve("local-graph").resolve(s"run=$hex")
    Files.createDirectories(parent)
    val out = Iterator
      .from(1)
      .map(i => parent.resolve(f"attempt=$i%03d"))
      .find(p => !Files.exists(p))
      .get
    Files.createDirectory(out)
    val heapBefore = LocalGraphStore.heapUsedAfterGc()
    val store = LocalGraphStore
      .load(
        Paths.get(config.load.outputRoot),
        graphRunId,
        config.storage.neptune,
        arg(args, "--expect-manifest-sha256")
      )
      .fold(die, identity)
    val heapAfter = LocalGraphStore.heapUsedAfterGc()
    val r = store.report
    println(s"loaded graph run ${r.graphRunId} (manifest ${r.manifestSha256})")
    println(
      s"nodes ${r.nodes} (manifest ${r.manifestNodes}), relationships ${r.relationships} " +
        s"(manifest ${r.manifestRelationships})"
    )
    r.nodeCounts.toVector.sorted.foreach((k, v) => println(s"  node $k: $v"))
    r.relationshipCounts.toVector.sorted.foreach((k, v) => println(s"  relationship $k: $v"))
    println(
      s"files ${r.filesVerified}, bytes read ${r.bytesRead}, stored record bytes " +
        s"${r.storedRecordBytes}, load ${r.loadMillis} ms"
    )
    println(
      s"heap used after GC: before load ${heapBefore / (1L << 20)} MiB, after load " +
        s"${heapAfter / (1L << 20)} MiB; JVM max heap ${jvmMax / (1L << 20)} MiB, explicit " +
        s"-Xmx ${explicitXmx / (1L << 20)} MiB (bound localGraph.maxHeap = " +
        s"${config.localGraph.maxHeap.text}, ${maxHeap / (1L << 20)} MiB)"
    )
    val probes = LocalGraphProbe.run(store, config)
    probes.foreach(p =>
      println(
        f"  ${p.template}%-34s ${p.parameters.take(60)}%-60s ok=${p.ok}%-5s n=${p.results}%3d " +
          f"first=${p.firstMs}%.2f ms repeat=${p.repeatMs}%.2f ms ${p.detail}"
      )
    )
    val report = ujson.Obj(
      "load" -> r.toJson,
      "heapUsedBeforeLoadBytes" -> heapBefore.toDouble,
      "heapUsedAfterLoadBytes" -> heapAfter.toDouble,
      "jvmMaxHeapBytes" -> jvmMax.toDouble,
      "explicitXmxBytes" -> explicitXmx.toDouble,
      "heapBoundBytes" -> maxHeap.toDouble,
      "heapBoundConfig" -> config.localGraph.maxHeap.text,
      "probes" -> ujson.Arr.from(probes.map(_.toJson))
    )
    val path = out.resolve("local-graph-report.json")
    Files.writeString(path, ujson.write(report, indent = 2) + "\n")
    println(s"report: ${path.toAbsolutePath}")

/** The latency probe of [[LocalGraphMain]]: five parameter sets per template. */
object LocalGraphProbe:
  private def time[A](f: => Either[String, A]): (Either[String, A], Double) =
    val t0 = System.nanoTime()
    val r = f
    (r, (System.nanoTime() - t0) / 1e6)

  def run(g: GraphStore & LocalGraphStoreLike, config: ScholarChainConfig): Vector[TemplateProbe] =
    val limit = config.storage.neptune.maxResultLimit
    val depth = config.retrieval.maxPathDepth
    val allYears = config.spark.allYearsWindowId
    val windows = config.spark.windows.map(_.windowId)
    val top = g
      .topResearchers(RankMetric.DISTINCT_COAUTHORS, allYears, 10)
      .fold(e => throw IllegalStateException(e), identity)
    val ids = top.map(_.researcher.id)
    def probe[A](template: String, params: String)(f: => Either[String, A])(
        size: A => Int,
        detail: A => String
    ): TemplateProbe =
      val (first, t1) = time(f)
      val (_, t2) = time(f)
      first match
        case Left(e)  => TemplateProbe(template, params, false, 0, e, t1, t2)
        case Right(a) => TemplateProbe(template, params, true, size(a), detail(a), t1, t2)
    val five = ids.take(5)
    val t1 = five.map(id =>
      probe("T1_RESEARCHER_BY_ID", id)(g.researcherById(id))(
        _.size,
        _.flatMap(_.str("displayName")).getOrElse("")
      )
    )
    val t2 = top.take(5).map { r =>
      val key = r.researcher.strings("nameKeys").headOption.getOrElse("")
      probe("T2_RESEARCHERS_BY_NAME_KEY", s"$key limit=$limit")(g.researchersByNameKey(key, limit))(
        _.size,
        n => s"candidates=${n.size}"
      )
    }
    val t3 = five.zipWithIndex.map { (id, i) =>
      val w = windows(i % windows.size)
      probe("T3_METRICS_BY_RESEARCHER_AND_WINDOW", s"$id $w")(g.metrics(id, w))(
        _.size,
        _.flatMap(_.long("distinctCoauthorCount")).fold("absent")(c => s"C_r=$c")
      )
    }
    val t4 = five.map(id =>
      probe("T4_COAUTHORS_IN_WINDOW", s"$id $allYears limit=$limit")(
        g.coauthors(id, allYears, limit)
      )(
        _.size,
        hs =>
          hs.headOption.flatMap(_.edge.long("jointPublicationCount")).fold("")(j => s"top joint=$j")
      )
    )
    // Targets far from the top researchers: ranks 100, 80, 60, 40, 20 by A_r in the all-years
    // window (researchers whose only work has a very large team), so the probe includes long and
    // unconnected searches, not only short paths between hubs.
    val far = g
      .topResearchers(RankMetric.AVERAGE_COAUTHORS_PER_PAPER, allYears, 100)
      .fold(e => throw IllegalStateException(e), identity)
      .map(_.researcher.id)
    val pairs = (0 until 5).map(i => (ids(i), far(math.max(0, far.size - 1 - 20 * i))))
    val t5 = pairs.toVector.map { (s, t) =>
      probe("T5_SHORTEST_PATH", s"$s -> $t $allYears depth=$depth")(
        g.shortestPath(s, t, allYears, depth)
      )(
        p => p.researcherIds.size,
        p => s"${p.status} hops=${p.hopCount.getOrElse(-1)} seen=${p.shortestPathsSeen}"
      )
    }
    val communities = top.take(5).flatMap(_.metrics.str("communityId"))
    val t6 = communities.map(c =>
      probe("T6_COMMUNITY_MEMBERS", s"$c $allYears limit=$limit")(
        g.communityMembers(c, allYears, limit)
      )(
        _.size,
        m => s"members=${m.size}"
      )
    )
    val metricWindows = Vector(
      RankMetric.DISTINCT_COAUTHORS -> allYears,
      RankMetric.WEIGHTED_DEGREE -> windows.last,
      RankMetric.TOTAL_COAUTHOR_OCCURRENCES -> windows(windows.size / 2),
      RankMetric.AVERAGE_COAUTHORS_PER_PAPER -> windows.head,
      RankMetric.CROSS_COMMUNITY_DEGREE -> allYears
    )
    val t7 = metricWindows.map { (m, w) =>
      probe("T7_TOP_RESEARCHERS", s"$m $w limit=100")(g.topResearchers(m, w, 100))(
        _.size,
        rs => rs.headOption.fold("")(r => s"rank1 value=${r.value}")
      )
    }
    val workIds = top
      .take(5)
      .flatMap(r =>
        r.metrics
          .str("maximumTeamWorkIds")
          .flatMap(s => scala.util.Try(ujson.read(s).arr.head.str).toOption)
      )
    val t8 = workIds.map(w =>
      probe("T8_WORK_BY_ID", w)(g.workById(w))(
        _.size,
        _.flatMap(_.long("year")).fold("")(y => s"year=$y")
      )
    )
    val affiliated = (g.researchersWithInstitutions(5) ++ ids).distinct.take(5)
    val t9 = affiliated.map(id =>
      probe("T9_INSTITUTIONS_OF_RESEARCHER", s"$id limit=$limit")(g.institutions(id, limit))(
        _.size,
        hs => hs.flatMap(_.institution.str("name")).mkString("; ")
      )
    )
    t1 ++ t2 ++ t3 ++ t4 ++ t5 ++ t6 ++ t7 ++ t8 ++ t9

/** Diagnostics a local backend offers beyond the port (used by the probe). */
trait LocalGraphStoreLike:
  def researchersWithInstitutions(limit: Int): Vector[String]
