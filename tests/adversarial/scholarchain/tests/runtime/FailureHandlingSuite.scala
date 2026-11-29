package scholarchain.tests.runtime

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.{Duration, Instant}

import scala.collection.concurrent.TrieMap
import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeValue,
  ConditionalCheckFailedException,
  GetItemRequest,
  GetItemResponse,
  PutItemRequest,
  PutItemResponse
}

import scholarchain.core.api.*
import scholarchain.core.config.{ConfigLoader, JitterMode, RetryPolicy}
import scholarchain.core.storage.VectorDocumentType
import scholarchain.core.wire.Wire
import scholarchain.services.app.JobOutcome
import scholarchain.services.http.Http
import scholarchain.storage.Retrier
import scholarchain.storage.service.*
import scholarchain.storage.vector.{InMemoryVectorBackend, InMemoryVectorStore}

import RtGraph.*

/** A DynamoDB client fake for the service tables: GetItem and PutItem with the two condition
  * expressions DynamoVersionedTable sends, evaluated like DynamoDB (a failed condition throws
  * ConditionalCheckFailedException). `beforeNextPut` runs once, just before the next PutItem is
  * evaluated: a test puts a competing writer there to win the race. No network.
  */
final class RacingDynamoClient extends DynamoDbClient:
  val items: TrieMap[(String, String), Map[String, AttributeValue]] = TrieMap.empty
  @volatile var beforeNextPut: Option[() => Unit] = None
  @volatile var conditionalFailures: Int = 0

  def serviceName(): String = "dynamodb"
  def close(): Unit = ()

  override def getItem(r: GetItemRequest): GetItemResponse =
    val pk = r.key().get("pk").s()
    items.get((r.tableName(), pk)) match
      case Some(i) => GetItemResponse.builder().item(i.asJava).build()
      case None    => GetItemResponse.builder().build()

  override def putItem(r: PutItemRequest): PutItemResponse =
    val hook = synchronized {
      val h = beforeNextPut
      beforeNextPut = None
      h
    }
    hook.foreach(_())
    synchronized {
      val item = r.item().asScala.toMap
      val key = (r.tableName(), item("pk").s())
      val current = items.get(key)
      val ok = r.conditionExpression() match
        case "attribute_not_exists(#pk)" => current.isEmpty
        case "#v = :expected"            =>
          current.exists(
            _.get("version").map(_.n()) ==
              Option(r.expressionAttributeValues().get(":expected")).map(_.n())
          )
        case other => throw IllegalArgumentException(s"unexpected condition $other")
      if !ok then
        conditionalFailures += 1
        throw ConditionalCheckFailedException
          .builder()
          .message("The conditional request failed")
          .build()
      items(key) = item
      PutItemResponse.builder().build()
    }

/** Phase 11 step 1, item 5: failure handling with fakes. Graph (Neptune) timeouts and the circuit
  * breaker, DynamoDB conditional-write conflicts, S3 Vectors throttling and transient failures
  * through the adapter's retry, replayed workflows and idempotent repeats, and configuration
  * omissions that fail fast with a clear error.
  */
class FailureHandlingSuite extends munit.FunSuite:
  override val munitTimeout = scala.concurrent.duration.Duration(180, "s")

  private def error(r: HttpResult, code: ApiErrorCode): ApiError =
    assertEquals(r.status, code.httpStatus, r.body)
    val e = Wire.decode[ApiError](r.body).fold(es => fail(s"not api-error-v1: $es"), identity)
    assertEquals(e.error, code, r.body)
    assertEquals(Some(e.traceId), r.header("X-Trace-Id"))
    e

  private def answer(r: HttpResult): QueryAnswer =
    assertEquals(r.status, 200, r.body)
    Wire.decode[QueryAnswer](r.body).fold(es => fail(s"not query-answer-v1: $es"), identity)

  // ---- graph (Neptune) timeout ---------------------------------------------------------------

  private def slowGraph(c: scholarchain.core.config.ScholarChainConfig) =
    c.copy(
      retrieval = c.retrieval.copy(graphTimeoutMs = 100L),
      api =
        c.api.copy(circuitBreaker = c.api.circuitBreaker.copy(failureThreshold = 3, openMs = 400L))
    )

  test("graph timeout: node and neighbours are 504; a query fails closed (abstains, no claim)") {
    RtHarness.using(RtHarness(tweak = slowGraph)) { h =>
      h.faulty.delayMs = 400L
      error(h.getGraph(ApiPaths.node(Ada)), ApiErrorCode.DOWNSTREAM_TIMEOUT)
      error(h.getGraph(ApiPaths.neighbors(Ada)), ApiErrorCode.DOWNSTREAM_TIMEOUT)
      // The query workflow cannot read the graph: by design (Phase 9) it fails closed with an
      // abstaining answer and no evidence, never a made-up claim, and calls no LLM. Since the
      // Phase 14 retrieval repair a stage failure has its own typed reason and is never
      // EMPTY_EVIDENCE (retrieval did not succeed). Whether a guarded timeout is reported as
      // FAILED or UNAVAILABLE depends on the services' classifier (Phase 14 step 4), so either
      // retrieval-stage reason is accepted here, but exactly one and nothing else.
      val a = answer(h.postQuery(Bodies.path()))
      assert(a.answer.abstained, a.answer)
      val reasons = a.answer.abstentionReasons.map(_.toString)
      assertEquals(reasons.size, 1, a.answer)
      assert(
        Set("RETRIEVAL_STAGE_FAILED", "RETRIEVAL_STAGE_UNAVAILABLE").contains(reasons.head),
        a.answer
      )
      assert(!reasons.contains("EMPTY_EVIDENCE"), a.answer)
      assertEquals(
        a.answer.verifiedClaims ++ a.answer.labelledClaims ++ a.answer.removedClaims,
        Vector.empty
      )
      assertEquals(a.answer.evidenceBundleId, None)
      assert(a.answer.uncertaintyNotes.exists(_.contains("retrieval stage failed")), a.answer)
      assertEquals(a.answer.answerText, "")
      assertEquals(h.llmClient.get.requests, Vector.empty)
    }
  }

  test("graph timeouts open the breaker: then 503 CIRCUIT_OPEN without a graph call; it recovers") {
    RtHarness.using(RtHarness(tweak = slowGraph)) { h =>
      h.faulty.delayMs = 400L
      (1 to 3).foreach(_ => h.getGraph(ApiPaths.node(Ada)))
      assertEquals(h.breakers.graph.stateName, "OPEN")
      val before = h.faulty.callCount
      error(h.getGraph(ApiPaths.node(Ada)), ApiErrorCode.CIRCUIT_OPEN)
      error(h.postQuery(Bodies.path(dryRun = true)), ApiErrorCode.CIRCUIT_OPEN)
      assertEquals(h.faulty.callCount, before, "an open breaker makes no graph call")
      // The graph recovers; after openMs one trial call closes the breaker.
      h.faulty.delayMs = 0L
      Thread.sleep(600L)
      assertEquals(h.getGraph(ApiPaths.node(Ada)).status, 200)
      assertEquals(h.breakers.graph.stateName, "CLOSED")
      assertEquals(h.postQuery(Bodies.path(dryRun = true)).status, 200)
    }
  }

  test("a failing graph port gives 502 DOWNSTREAM_FAILURE on graph routes, retryable") {
    RtHarness.using(RtHarness()) { h =>
      h.faulty.fail = true
      val e = error(h.getGraph(ApiPaths.node(Ada)), ApiErrorCode.DOWNSTREAM_FAILURE)
      assert(e.retryable)
      assert(!e.message.contains("injected"), "the port's own message is not echoed")
    }
  }

  // ---- DynamoDB conditional-write conflict -----------------------------------------------------

  private def dynamoStores(
      client: RacingDynamoClient,
      cfg: scholarchain.core.config.ScholarChainConfig
  ) =
    ServiceStores.over(
      DynamoVersionedTable(client, "p11-idempotency"),
      DynamoVersionedTable(client, "p11-jobs"),
      Retrier(RetryPolicy(3, 0L, 0L, JitterMode.NONE), _ => (), () => 0.0),
      cfg.api.idempotencyTtlSeconds,
      cfg.jobs.recordTtlSeconds
    )

  test("DynamoDB race on an Idempotency-Key: the loser gets 409 IN_PROGRESS and runs nothing") {
    val client = RacingDynamoClient()
    val cfg = RtFixtures.config
    val mine = dynamoStores(client, cfg)
    val other = dynamoStores(client, cfg) // another query-api process, same table
    RtHarness.using(RtHarness(storesOverride = Some(mine))) { h =>
      val req = QueryRequest.parse(Bodies.path()).toOption.get
      val hash = QueryRequest.requestHash(req)
      client.beforeNextPut = Some(() =>
        assert(other.idempotency.claim("race-key-1", hash, "qry-race-other", Instant.now()).isRight)
      )
      val r = h.postQuery(Bodies.path(), "Idempotency-Key" -> "race-key-1")
      error(r, ApiErrorCode.IDEMPOTENCY_IN_PROGRESS)
      assertEquals(client.conditionalFailures, 1, "our create lost the condition once")
      assertEquals(h.llmClient.get.requests, Vector.empty, "the loser ran no workflow")
      assertEquals(h.queue.snapshot.main, Vector.empty)
      // The winner's record is intact.
      assertEquals(
        other.idempotency.get("race-key-1").toOption.flatten.map(_.queryId),
        Some(
          "qry-race-other"
        )
      )
    }
  }

  test("DynamoDB race on an Idempotency-Key with a different body: 409 IDEMPOTENCY_CONFLICT") {
    val client = RacingDynamoClient()
    val cfg = RtFixtures.config
    val mine = dynamoStores(client, cfg)
    val other = dynamoStores(client, cfg)
    RtHarness.using(RtHarness(storesOverride = Some(mine))) { h =>
      val otherHash = QueryRequest.requestHash(
        QueryRequest.parse(Bodies.path(question = "A different question?")).toOption.get
      )
      client.beforeNextPut = Some(() =>
        assert(
          other.idempotency.claim("race-key-2", otherHash, "qry-race-x", Instant.now()).isRight
        )
      )
      error(
        h.postQuery(Bodies.path(), "Idempotency-Key" -> "race-key-2"),
        ApiErrorCode.IDEMPOTENCY_CONFLICT
      )
      assertEquals(h.llmClient.get.requests, Vector.empty)
    }
  }

  test("DynamoDB race on a job claim: exactly one worker gets the job") {
    val client = RacingDynamoClient()
    val cfg = RtFixtures.config
    val a = dynamoStores(client, cfg)
    val b = dynamoStores(client, cfg)
    val now = Instant.now()
    val hash = QueryRequest.requestHash(QueryRequest.parse(Bodies.path()).toOption.get)
    assert(a.jobs.create(JobRecord.queued("job-race-1", "qry-race-1", hash, now)).isRight)
    var otherClaim: Option[JobUpdate] = None
    client.beforeNextPut =
      Some(() => otherClaim = b.jobs.claim("job-race-1", now, Duration.ofMinutes(5)).toOption)
    val mine = a.jobs.claim("job-race-1", now, Duration.ofMinutes(5))
    assert(otherClaim.exists(_.isInstanceOf[JobUpdate.Applied]), otherClaim)
    assert(mine.exists(_.isInstanceOf[JobUpdate.Refused]), mine)
    val stored = a.jobs.get("job-race-1").toOption.flatten.get
    assertEquals(stored.state, JobState.RUNNING)
    assertEquals(stored.attempts, 1, "the job was claimed once, not twice")
  }

  // ---- S3 Vectors throttling and transient failures --------------------------------------------

  private val docs = Vector(
    RtSemantic.Doc(VectorDocumentType.RESEARCHER_PROFILE, Ada, All, "Ada works on systems."),
    RtSemantic.Doc(VectorDocumentType.PAPER_ABSTRACT, W1, All, "We study graphs.")
  )

  test("S3 Vectors: transient failures within the retry budget succeed; beyond it fail closed") {
    val (store, backend, _) = RtSemantic.stores(docs)
    val index = RtFixtures.config.storage.s3Vectors.indexes.all.head
    val q = Vector(1f, 0f, 0f, 0f)
    val baseline = store.queryVectorsV2(
      scholarchain.core.semantic.SemanticDocumentContract
        .indexFor(
          VectorDocumentType.RESEARCHER_PROFILE,
          RtFixtures.config.storage.s3Vectors.indexes
        ),
      q,
      5,
      Map.empty
    )
    assert(baseline.exists(_.nonEmpty), baseline)
    val before = store.retries
    backend.failNext(2) // throttled twice, then served (3 attempts allowed)
    val ok = store.queryVectorsV2(index, q, 5, Map.empty)
    assert(ok.isRight, ok)
    assertEquals(store.retries - before, 2L)
    backend.failNext(3) // every attempt throttled
    val failed = store.queryVectorsV2(index, q, 5, Map.empty)
    assert(failed.left.exists(_.contains("after retries")), failed)
    backend.failNext(0)
  }

  test("S3 Vectors: a put retried after a transient failure is idempotent (no duplicate vectors)") {
    val (store, backend, _) = RtSemantic.stores(Vector.empty)
    val (seeded, seededBackend, _) = RtSemantic.stores(docs)
    val profile = scholarchain.core.semantic.SemanticDocumentContract
      .indexFor(VectorDocumentType.RESEARCHER_PROFILE, RtFixtures.config.storage.s3Vectors.indexes)
    // Records of the seeded store, written again into a fresh one with a failure in between.
    assertEquals(seededBackend.size(profile), 1)
    val recs = seeded
      .queryVectorsV2(profile, Vector(1f, 0f, 0f, 0f), 5, Map.empty)
      .toOption
      .get
      .map(_.key)
    val full = seeded.getVectorsV2(profile, recs).toOption.get
    backend.failNext(1)
    val first = store.putVectorsV2(profile, full)
    val second = store.putVectorsV2(profile, full)
    assertEquals(first.failureCount, 0L, first)
    assertEquals(backend.size(profile), 1)
    assertEquals(second.written, 0L, second)
    assertEquals(second.unchanged, 1L, second)
  }

  test("through the services: throttling within the retry budget is absorbed by the adapter") {
    RtHarness.using(RtHarness(llmReply = None, semanticDocs = Some(docs))) { h =>
      h.vectorBackend.failNext(2)
      val a = answer(h.postQuery(Bodies.teamSemantic(dryRun = true)))
      assert(!a.answer.abstained, a.answer)
      assert(a.answer.verifiedClaims.nonEmpty, a.answer)
      val list = Wire.decode[EvidenceList](h.getQuery(a.links.evidence).body).toOption.get
      assert(list.items.exists(_.semantic.isDefined), "semantic evidence after the retries")
    }
  }

  test("through the services: a vector store failing past its retries fails the query closed") {
    RtHarness.using(RtHarness(llmReply = None, semanticDocs = Some(docs))) { h =>
      h.vectorBackend.failNext(1000)
      val r = h.postQuery(Bodies.teamSemantic(dryRun = true))
      val a = answer(r)
      // By design the semantic stage fails closed (SemanticContextAgent.retrieve): the query
      // abstains with no evidence rather than answer without the requested context. A store
      // failing past its retries is a retryable stage failure (Phase 14 retrieval repair), not
      // EMPTY_EVIDENCE.
      assert(a.answer.abstained, a.answer)
      assertEquals(
        a.answer.abstentionReasons.map(_.toString),
        Vector("RETRIEVAL_STAGE_UNAVAILABLE")
      )
      assert(a.answer.uncertaintyNotes.exists(_.contains("retrieval stage failed")), a.answer)
      assertEquals(a.answer.verifiedClaims ++ a.answer.labelledClaims, Vector.empty)
      assertEquals(a.answer.evidenceBundleId, None)
      // The store's own failure text is not exposed.
      assert(!r.body.contains("simulated transient failure"), r.body)
      h.vectorBackend.failNext(0)
      // The service recovers on the next query.
      assert(!answer(h.postQuery(Bodies.teamSemantic(dryRun = true))).answer.abstained)
    }
  }

  // ---- replayed workflow and idempotent repeat -------------------------------------------------

  test("idempotent repeat: three identical requests run the workflow once and replay twice") {
    RtHarness.using(RtHarness()) { h =>
      val rs = (1 to 3).map(_ => h.postQuery(Bodies.path(), "Idempotency-Key" -> "repeat-1"))
      rs.foreach(r => assertEquals(r.status, 200, r.body))
      assertEquals(rs.map(_.body).distinct.size, 1)
      assertEquals(
        rs.map(_.header("Idempotent-Replayed")),
        Vector(None, Some("true"), Some("true"))
      )
      assertEquals(h.llmClient.get.requests.size, 1)
      assertEquals(h.queryMetrics.counter("idempotency.replays"), 2L)
    }
  }

  test("replayed job delivery: a finished job is not run again; a tampered message fails its job") {
    RtHarness.using(RtHarness()) { h =>
      val body = Bodies.path(mode = "async", dryRun = true)
      val acc = Wire.decode[QueryAccepted](h.postQuery(body).body).toOption.get
      assertEquals(h.worker.pollOnce(), Vector(JobOutcome.Succeeded))
      val first = h.getQuery(ApiPaths.jobResult(acc.jobId))
      assertEquals(first.status, 200, first.body)
      // The same message delivered again (at-least-once queue): deleted, not rerun.
      val req = QueryRequest.parse(body).toOption.get
      h.queue.send(JobMessage.of(acc.jobId, acc.queryId, Http.newTraceId(), req, Instant.now()))
      assertEquals(h.worker.pollOnce(), Vector(JobOutcome.Duplicate))
      assertEquals(h.getQuery(ApiPaths.jobResult(acc.jobId)).body, first.body)
      assertEquals(h.queue.snapshot.main, Vector.empty)
      // A message that names a queued job but carries another request fails that job.
      val acc2 = Wire.decode[QueryAccepted](h.postQuery(body).body).toOption.get
      assertEquals(h.queue.snapshot.main.size, 1)
      // Hold the genuine message (received, so invisible for the visibility timeout), then let
      // the worker take a tampered message for the same job.
      val genuine = h.queue.receive(1).toOption.get
      assertEquals(genuine.size, 1)
      val other =
        QueryRequest.parse(Bodies.path(question = "Tampered?", dryRun = true)).toOption.get
      h.queue.send(JobMessage.of(acc2.jobId, acc2.queryId, Http.newTraceId(), other, Instant.now()))
      assertEquals(h.worker.pollOnce(), Vector(JobOutcome.Failed))
      val job = Wire.decode[JobRecord](h.getQuery(ApiPaths.job(acc2.jobId)).body).toOption.get
      assertEquals(job.state, JobState.FAILED)
      assertEquals(h.llmClient.get.requests, Vector.empty, "dry runs and refusals call no LLM")
    }
  }

  // ---- configuration omissions -----------------------------------------------------------------

  test("configuration omissions fail fast and name the missing key or variable") {
    val root = RtFixtures.repoRoot
    def msgs(env: Map[String, String], dir: java.nio.file.Path = root): String =
      ConfigLoader.load(env, dir).fold(_.map(_.message).mkString("\n"), _ => fail(s"loaded: $env"))
    assert(msgs(Map.empty).contains("SCHOLARCHAIN_ENVIRONMENT"), msgs(Map.empty))
    // A configuration file that does not exist.
    val missingFile =
      msgs(RtFixtures.MinimalEnv + ("SCHOLARCHAIN_CONFIG_FILE" -> "config/absent.conf"))
    assert(missingFile.contains("does not exist"), missingFile)
    // A versioned file with a required key removed.
    val dir = RtFixtures.tempDir("p11-config")
    Files.createDirectories(dir.resolve("config"))
    val text = Files.readString(root.resolve("config/scholarchain.conf"), StandardCharsets.UTF_8)
    val line = "    synchronousDeadlineMs = 15000\n"
    assert(text.contains(line), "the default line moved; update this test")
    Files.writeString(dir.resolve("config/scholarchain.conf"), text.replace(line, ""))
    val removed = msgs(RtFixtures.MinimalEnv, dir)
    assert(removed.contains("synchronousDeadlineMs"), removed)
    assert(removed.contains("SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS"), removed)
    // A value of the wrong type is refused, not defaulted.
    val bad = msgs(RtFixtures.MinimalEnv + ("SCHOLARCHAIN_SYNCHRONOUS_DEADLINE_MS" -> "soon"))
    assert(bad.contains("synchronousDeadlineMs") || bad.contains("SYNCHRONOUS_DEADLINE"), bad)
    // An emulator endpoint outside the emulator environment is refused at load.
    val emu =
      msgs(RtFixtures.MinimalEnv + ("SCHOLARCHAIN_EMULATOR_S3_ENDPOINT" -> "http://127.0.0.1:9297"))
    assert(emu.toLowerCase.contains("emulator"), emu)
  }
