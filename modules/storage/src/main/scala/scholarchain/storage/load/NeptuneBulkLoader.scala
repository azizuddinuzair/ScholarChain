package scholarchain.storage.load

import scholarchain.core.config.NeptuneSettings
import scholarchain.core.model.LoadTarget
import scholarchain.core.storage.{
  LoadFilesManifest,
  NeptuneLabel,
  NeptuneRelType,
  S3Layout,
  S3Location
}
import scholarchain.storage.graph.{BulkLoadRequest, BulkLoadState, BulkLoadStatus, GraphStore}

/** Outcome of one Neptune load job as the loader saw it.
  *
  * @param state
  *   QUEUED, RUNNING, COMPLETED, or FAILED from the last status read; TIMED_OUT when the job was
  *   not finished within `loadTimeoutMs` (it is not cancelled); NOT_STARTED when it was never
  *   started.
  * @param expectedRows
  *   data rows of the job's files in the load-files manifest.
  * @param recordsLoaded
  *   Neptune's record counter (`totalRecords`); its relation to CSV rows is verified in the AWS
  *   window, so a difference is reported, not failed.
  */
final case class LoadJobReport(
    phase: String,
    source: String,
    loadId: Option[String],
    state: String,
    expectedRows: Long,
    recordsLoaded: Long,
    errorCount: Long,
    errors: Vector[String],
    polls: Int,
    elapsedMs: Long
):
  def completed: Boolean = state == BulkLoadState.COMPLETED.toString && errorCount == 0
  def countsMatch: Boolean = recordsLoaded == expectedRows

/** Result of loading one graph run's Neptune files. */
final case class NeptuneLoadReport(
    graphRunId: String,
    manifestSha256: String,
    existingGraphRunIds: Set[String],
    nodes: LoadJobReport,
    relationships: LoadJobReport
):
  def succeeded: Boolean = nodes.completed && relationships.completed

  def toJson: ujson.Obj =
    def job(j: LoadJobReport) = ujson.Obj(
      "phase" -> j.phase,
      "source" -> j.source,
      "loadId" -> j.loadId.fold[ujson.Value](ujson.Null)(ujson.Str(_)),
      "state" -> j.state,
      "expectedRows" -> j.expectedRows.toDouble,
      "recordsLoaded" -> j.recordsLoaded.toDouble,
      "countsMatch" -> j.countsMatch,
      "errorCount" -> j.errorCount.toDouble,
      "errors" -> ujson.Arr.from(j.errors.map(ujson.Str(_))),
      "polls" -> j.polls,
      "elapsedMs" -> j.elapsedMs.toDouble
    )
    ujson.Obj(
      "graphRunId" -> graphRunId,
      "manifestSha256" -> manifestSha256,
      "existingGraphRunIds" -> ujson.Arr.from(
        existingGraphRunIds.toVector.sorted.map(ujson.Str(_))
      ),
      "nodes" -> job(nodes),
      "relationships" -> job(relationships),
      "succeeded" -> succeeded
    )

/** Loads one graph run's Neptune load files (already uploaded to the graph bucket under
  * `load-files/run_id=<hex>/neptune/`): a node job, then a relationship job that depends on it.
  *
  * Idempotency guard: the load is refused, and no job is started, when the graph already holds
  * Researcher nodes of a different `graphRunId` (a second graph run is never mixed into one graph;
  * an empty graph or one holding only this run passes, so reloading the same run with its stable
  * IDs is allowed). Each job is polled every `loadPollIntervalMs` until it completes or fails, for
  * at most `loadTimeoutMs`; a job still running then is reported TIMED_OUT and left running
  * (nothing is cancelled or deleted).
  *
  * @param clock
  *   current time in milliseconds; `sleep` pauses (tests use a simulated clock).
  */
final class NeptuneBulkLoader(
    graph: GraphStore,
    settings: NeptuneSettings,
    clock: () => Long,
    sleep: Long => Unit
):
  require(settings.loadPollIntervalMs >= 1 && settings.loadTimeoutMs >= settings.loadPollIntervalMs)

  /** How many distinct graph run IDs the guard reads (enough to name the offending runs). */
  val GuardSampleLimit: Int = 10

  def load(manifest: ManifestFile): Either[String, NeptuneLoadReport] =
    val m = manifest.manifest
    val errors = LoadFilesManifest.validate(m)
    if errors.nonEmpty then Left(errors.map(_.message).mkString("; "))
    else
      val runId = m.graphRunId
      for
        existing <- graph.researcherGraphRunIds(GuardSampleLimit)
        others = existing - runId
        _ <-
          if others.isEmpty then Right(())
          else
            Left(
              s"refused: the graph already holds Researcher nodes of graph run(s) " +
                s"${others.toVector.sorted.mkString(", ")}; loading $runId would mix two graph " +
                "runs (no job was started)"
            )
        nodesPrefix <- S3Layout.neptuneNodesPrefix(runId).left.map(_.map(_.message).mkString("; "))
        edgesPrefix <- S3Layout.neptuneEdgesPrefix(runId).left.map(_.map(_.message).mkString("; "))
        nodeJob <- graph.startBulkLoad(BulkLoadRequest(nodesPrefix, Vector.empty))
      yield
        val (expectedNodes, expectedRels) = expected(m)
        val relStart = graph.startBulkLoad(BulkLoadRequest(edgesPrefix, Vector(nodeJob)))
        val nodes = await("nodes", nodesPrefix, nodeJob, expectedNodes)
        val rels = relStart match
          case Right(id) => await("relationships", edgesPrefix, id, expectedRels)
          case Left(e)   =>
            LoadJobReport(
              "relationships",
              edgesPrefix.key,
              None,
              "NOT_STARTED",
              expectedRels,
              0,
              1,
              Vector(s"start failed: $e"),
              0,
              0
            )
        NeptuneLoadReport(runId, manifest.sha256, existing, nodes, rels)

  /** Expected node and relationship rows from the manifest's NEPTUNE files. */
  def expected(m: LoadFilesManifest): (Long, Long) =
    val neptune = m.files.filter(_.target == LoadTarget.NEPTUNE)
    val labels = NeptuneLabel.values.map(_.toString).toSet
    val types = NeptuneRelType.values.map(_.toString).toSet
    (
      neptune.filter(f => labels(f.element)).map(_.rowCount).sum,
      neptune.filter(f => types(f.element)).map(_.rowCount).sum
    )

  private def await(
      phase: String,
      source: S3Location,
      loadId: String,
      expectedRows: Long
  ): LoadJobReport =
    val start = clock()
    val deadline = start + settings.loadTimeoutMs
    val maxPolls = (settings.loadTimeoutMs / settings.loadPollIntervalMs + 1).toInt
    var polls = 0
    var last: Option[BulkLoadStatus] = None
    var lastError: Option[String] = None
    var done = false
    while !done do
      polls += 1
      graph.bulkLoadStatus(loadId) match
        case Right(s) =>
          last = Some(s)
          lastError = None
          if s.state == BulkLoadState.COMPLETED || s.state == BulkLoadState.FAILED then done = true
        case Left(e) => lastError = Some(e)
      if !done then
        if clock() >= deadline || polls >= maxPolls then done = true
        else sleep(settings.loadPollIntervalMs)
    val finished =
      last.exists(s => s.state == BulkLoadState.COMPLETED || s.state == BulkLoadState.FAILED)
    LoadJobReport(
      phase,
      source.key,
      Some(loadId),
      if finished then last.get.state.toString else "TIMED_OUT",
      expectedRows,
      last.fold(0L)(_.recordsLoaded),
      last.fold(0L)(_.errorCount) + (if finished then 0 else 1),
      (last.fold(Vector.empty[String])(_.errors) ++ lastError.map(e =>
        s"last status read failed: $e"
      ) ++
        Option.when(!finished)(s"not finished within ${settings.loadTimeoutMs} ms; left running"))
        .take(GraphStore.MaxErrorSamples),
      polls,
      clock() - start
    )

object NeptuneBulkLoader:
  def system(graph: GraphStore, settings: NeptuneSettings): NeptuneBulkLoader =
    NeptuneBulkLoader(graph, settings, () => System.currentTimeMillis(), ms => Thread.sleep(ms))
