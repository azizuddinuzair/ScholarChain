package scholarchain.spark

import java.util.concurrent.ConcurrentLinkedQueue

import scala.jdk.CollectionConverters.*

import org.apache.spark.scheduler.{SparkListener, SparkListenerStageCompleted}

import scholarchain.core.model.StageMetric

/** Collects per-stage Spark metrics (tasks, shuffle read and write bytes, duration) for the graph
  * run manifest. Listener events are delivered asynchronously, so stages that complete in the last
  * moments before the manifest is written may be missing; the metrics are measurements, never an
  * input to any ID.
  */
final class StageMetricsListener extends SparkListener:
  private val stages = new ConcurrentLinkedQueue[StageMetric]()

  override def onStageCompleted(event: SparkListenerStageCompleted): Unit =
    val info = event.stageInfo
    val metrics = Option(info.taskMetrics)
    val duration = for
      start <- info.submissionTime
      end <- info.completionTime
    yield math.max(0L, end - start)
    stages.add(
      StageMetric(
        stageId = info.stageId,
        attemptId = info.attemptNumber(),
        name = info.name,
        numTasks = info.numTasks,
        shuffleReadBytes = metrics.map(_.shuffleReadMetrics.totalBytesRead).getOrElse(0L),
        shuffleWriteBytes = metrics.map(_.shuffleWriteMetrics.bytesWritten).getOrElse(0L),
        durationMs = duration.getOrElse(0L)
      )
    )

  def collected: Vector[StageMetric] =
    stages.asScala.toVector.sortBy(s => (s.stageId, s.attemptId))
