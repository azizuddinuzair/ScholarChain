package scholarchain.services.http

import java.io.PrintStream
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder

import scala.jdk.CollectionConverters.*

import scholarchain.core.config.ServiceName
import scholarchain.core.runtime.{AnswerResponse, VerificationStatus}

/** Structured JSON logs: one JSON object per line on stdout, every line with `ts`, `level`,
  * `service`, `event`, and `traceId`. Callers pass only identifiers, codes, counts, and latencies:
  * never a token, key, request body, question, prompt, or answer text.
  */
final class JsonLog(service: ServiceName, out: PrintStream = System.out):
  def log(level: String, traceId: String, event: String, fields: (String, ujson.Value)*): Unit =
    val o = ujson.Obj(
      "ts" -> Instant.now().toString,
      "level" -> level,
      "service" -> service.id,
      "event" -> event,
      "traceId" -> traceId
    )
    fields.foreach((k, v) => o(k) = v)
    val line = ujson.write(o)
    out.synchronized(out.println(line))

  def info(traceId: String, event: String, fields: (String, ujson.Value)*): Unit =
    log("INFO", traceId, event, fields*)

  def warn(traceId: String, event: String, fields: (String, ujson.Value)*): Unit =
    log("WARN", traceId, event, fields*)

  def error(traceId: String, event: String, fields: (String, ujson.Value)*): Unit =
    log("ERROR", traceId, event, fields*)

/** Exact counters of one service process for `GET /metrics`: requests by route template and status,
  * latency percentiles per route (over the latest [[ServiceMetrics.LatencyWindow]] requests),
  * answers, abstentions, and verification status counts, plus named counters (jobs, dead letters,
  * poison messages).
  */
final class ServiceMetrics(service: ServiceName):
  private val requests = ConcurrentHashMap[(String, Int), LongAdder]()
  private val latencies = ConcurrentHashMap[String, ServiceMetrics.Window]()
  private val counters = ConcurrentHashMap[String, LongAdder]()

  def recordRequest(route: String, status: Int, latencyMs: Long): Unit =
    requests.computeIfAbsent((route, status), _ => LongAdder()).increment()
    latencies.computeIfAbsent(route, _ => ServiceMetrics.Window()).add(latencyMs)

  def increment(name: String, by: Long = 1L): Unit =
    counters.computeIfAbsent(name, _ => LongAdder()).add(by)

  def counter(name: String): Long = Option(counters.get(name)).map(_.sum).getOrElse(0L)

  def requestCount(route: String, status: Int): Long =
    Option(requests.get((route, status))).map(_.sum).getOrElse(0L)

  /** Counts one workflow answer: answers, abstentions, and claims by verification status. */
  def recordAnswer(a: AnswerResponse): Unit =
    increment("answers")
    if a.abstained then increment("abstentions")
    increment("claims.verified", a.verifiedClaims.size.toLong)
    increment("claims.partiallySupported", a.labelledClaims.size.toLong)
    increment(
      "claims.unsupported",
      a.removedClaims.count(_.status == VerificationStatus.UNSUPPORTED).toLong
    )
    increment(
      "claims.conflicting",
      a.removedClaims.count(_.status == VerificationStatus.CONFLICTING).toLong
    )

  /** The metrics document; `extra` holds sections the service adds (LLM usage, queue, breakers). */
  def snapshot(extra: Vector[(String, ujson.Value)]): ujson.Obj =
    val byRoute = requests.asScala.toVector
      .groupBy(_._1._1)
      .toVector
      .sortBy(_._1)
      .map { (route, entries) =>
        route -> ujson.Obj.from(
          entries.sortBy(_._1._2).map((k, v) => k._2.toString -> ujson.Num(v.sum.toDouble))
        )
      }
    val lat = latencies.asScala.toVector.sortBy(_._1).map { (route, w) =>
      val p = w.percentiles
      route -> ujson.Obj(
        "count" -> p.count.toDouble,
        "p50" -> p.p50.toDouble,
        "p95" -> p.p95.toDouble,
        "p99" -> p.p99.toDouble
      )
    }
    val named = counters.asScala.toVector.sortBy(_._1).map((k, v) => k -> ujson.Num(v.sum.toDouble))
    val o = ujson.Obj(
      "service" -> service.id,
      "requests" -> ujson.Obj.from(byRoute),
      "latencyMs" -> ujson.Obj.from(lat),
      "counters" -> ujson.Obj.from(named)
    )
    extra.foreach((k, v) => o(k) = v)
    o

object ServiceMetrics:
  /** Latest requests per route that the percentiles cover (a fixed-size ring, bounded memory). */
  val LatencyWindow: Int = 2048

  final case class Percentiles(count: Long, p50: Long, p95: Long, p99: Long)

  /** Nearest-rank percentile of sorted values (0 when empty). */
  def percentile(sorted: Array[Long], p: Double): Long =
    if sorted.isEmpty then 0L
    else sorted(math.max(0, math.min(sorted.length - 1, math.ceil(p * sorted.length).toInt - 1)))

  final class Window:
    private val ring = new Array[Long](LatencyWindow)
    private var n = 0L

    def add(v: Long): Unit = synchronized {
      ring((n % LatencyWindow).toInt) = math.max(0L, v)
      n += 1
    }

    def percentiles: Percentiles = synchronized {
      val k = math.min(n, LatencyWindow.toLong).toInt
      val s = ring.take(k).sorted
      Percentiles(n, percentile(s, 0.50), percentile(s, 0.95), percentile(s, 0.99))
    }
