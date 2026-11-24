package scholarchain.tests.emulator

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.{Duration, Instant}

import scala.collection.mutable
import scala.jdk.CollectionConverters.*

import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.{
  AttributeDefinition,
  BillingMode,
  CreateTableRequest,
  KeySchemaElement,
  KeyType,
  ScalarAttributeType
}
import software.amazon.awssdk.services.s3.model.{CreateBucketConfiguration, CreateBucketRequest}
import software.amazon.awssdk.services.s3vectors.S3VectorsClient
import software.amazon.awssdk.services.s3vectors.model.{
  CreateIndexRequest,
  CreateVectorBucketRequest,
  DataType,
  DistanceMetric,
  MetadataConfiguration
}
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.{
  CreateQueueRequest,
  GetQueueAttributesRequest,
  QueueAttributeName
}

import scholarchain.core.api.*
import scholarchain.core.config.{AwsService, EmbeddingConfig, EmbeddingDtype, EmbeddingProvider}
import scholarchain.core.ids.TextHash
import scholarchain.core.model.*
import scholarchain.core.storage.*
import scholarchain.storage.{Retrier, WriteOutcome}
import scholarchain.storage.graph.{GraphAccess, NeptuneGraphStore, RankMetric, SdkNeptuneDataClient}
import scholarchain.storage.keyvalue.{ItemKey, KeyValueTables, LiveDynamoBackend}
import scholarchain.storage.objectstore.*
import scholarchain.storage.service.*
import scholarchain.storage.vector.*
import scholarchain.tests.emulator.EmulatorProfile.Names
import scholarchain.tests.runtime.RtFixtures

/** Phase 11 step 2: the project's own AWS adapters driven through the AWS Emulator.
  *
  * Runs only with SCHOLARCHAIN_ENVIRONMENT=emulator (otherwise ignored, so `sbt check` never needs
  * the emulator):
  * {{{
  * SCHOLARCHAIN_ENVIRONMENT=emulator sbt "tests/testOnly scholarchain.tests.emulator.AwsEmulatorSuite"
  * }}}
  *
  * Every test is one row of the per-operation table (service, operation, adapter method, result).
  * An operation the emulator answers with 501 or a not-implemented error is recorded as UNSUPPORTED
  * and the test passes: unsupported operations are results, not suite failures. A wrong result is
  * FAIL and the test fails. The table is printed and written to
  * `tests/target/emulator-results/operations.md`; the upload record to `upload.md`.
  *
  * Fixtures (buckets, tables, queues, the vector bucket and index) are created with plain SDK
  * clients that use the project's emulator client settings plus static dummy credentials, because
  * the adapters never create resources. Nothing is deleted.
  */
class AwsEmulatorSuite extends munit.FunSuite:
  override def munitIgnore: Boolean = !EmulatorProfile.enabled
  override val munitTimeout = scala.concurrent.duration.Duration(600, "s")

  import EmulatorProfile.config as cfg

  private val table = OpTable()
  private val fixtures = mutable.LinkedHashMap.empty[String, Either[String, String]]
  private val uploadRecord = mutable.ArrayBuffer.empty[String]
  private val resultsDir: Path = RtFixtures.repoRoot.resolve("tests/target/emulator-results")

  override def beforeAll(): Unit =
    if EmulatorProfile.enabled then EmulatorProfile.installDummyCredentials()

  override def afterAll(): Unit =
    if EmulatorProfile.enabled then
      table.write(resultsDir.resolve("operations.md"))
      Files.createDirectories(resultsDir)
      Files.writeString(
        resultsDir.resolve("upload.md"),
        uploadRecord.mkString("", "\n", "\n"),
        StandardCharsets.UTF_8
      )
      val counts = table.all.groupBy(_.result).view.mapValues(_.size).toMap
      println(s"[emulator] run tag ${EmulatorProfile.runTag}; results $counts")
      println(table.markdown)
      uploadRecord.foreach(l => println(s"[emulator upload] $l"))

  // ---- helpers ---------------------------------------------------------------------------------

  /** Runs one operation and records its row. */
  private def op(service: String, operation: String, method: String)(body: => String): Unit =
    try
      val notes = body
      table.add(OpRow(service, operation, method, "PASS", notes))
    catch
      case u: Unsupported =>
        table.add(OpRow(service, operation, method, "UNSUPPORTED", u.detail))
      case t: Throwable =>
        (Unsupported.detail(t), AuthRejected.detail(t)) match
          case (Some(d), _) => table.add(OpRow(service, operation, method, "UNSUPPORTED", d))
          case (_, Some(a)) =>
            val why = s"not evaluated: the emulator rejected the static dummy credentials ($a)"
            table.add(OpRow(service, operation, method, "FAIL", why))
            throw t
          case _ =>
            val why = s"${t.getClass.getSimpleName}: ${Option(t.getMessage).getOrElse("")}"
            table.add(OpRow(service, operation, method, "FAIL", why.take(400)))
            throw t

  /** Creates one fixture with a plain SDK call; records success, unsupported, or failure. */
  private def fixture(name: String)(body: => Unit): Unit =
    val r =
      try
        body
        Right("created")
      catch
        case t: Throwable =>
          (Unsupported.detail(t), AuthRejected.detail(t)) match
            case (Some(d), _) => Left(s"unsupported: $d")
            case (_, Some(a)) =>
              Left(s"failed: the emulator rejected the static dummy credentials ($a)")
            case _ => Left(s"failed: ${t.getClass.getSimpleName}: ${t.getMessage}")
    fixtures(name) = r
    // Recorded without throwing, so every fixture of a group is attempted; the group's test fails
    // afterwards through [[fixturesCreated]].
    val (result, notes) = r match
      case Right(_)                                 => ("PASS", "created with a unique name")
      case Left(m) if m.startsWith("unsupported: ") =>
        ("UNSUPPORTED", m.stripPrefix("unsupported: "))
      case Left(m) => ("FAIL", m.take(400))
    table.add(OpRow("fixture", name, "plain SDK client (test setup)", result, notes))

  /** Fails the current fixture test when one of `names` failed (unsupported is not a failure). */
  private def fixturesCreated(names: Iterable[String]): Unit =
    val failed = names.toVector.flatMap(n =>
      fixtures.get(n).collect { case Left(m) if !m.startsWith("unsupported: ") => s"$n: $m" }
    )
    assert(failed.isEmpty, failed.mkString("\n"))

  /** Stops an operation whose fixture is missing: UNSUPPORTED when the fixture was unsupported. */
  private def needs(names: String*): Unit =
    names.foreach { n =>
      fixtures.get(n) match
        case Some(Right(_))                                 => ()
        case Some(Left(m)) if m.startsWith("unsupported: ") =>
          throw Unsupported(s"fixture $n: ${m.stripPrefix("unsupported: ")}")
        case Some(Left(m)) => fail(s"fixture $n $m")
        case None          => fail(s"fixture $n was not run")
    }

  private def right[A](what: String)(e: Either[String, A]): A =
    e.fold(
      m =>
        (Unsupported.detail(m), AuthRejected.detail(m)) match
          case (Some(d), _) => throw Unsupported(d)
          case (_, Some(a)) => fail(s"$what: $a (Sign the request with the emulator credentials)")
          case _            => fail(s"$what: $m")
      ,
      identity
    )

  private def rightV[A](what: String)(e: Either[Vector[String], A]): A =
    right(what)(e.left.map(_.mkString("; ")))

  private def rightS[A](what: String)(e: Either[StoreError, A]): A =
    right(what)(e.left.map(err => s"${err.kind} ${err.message}"))

  private def rightC[A](what: String)(
      e: Either[Vector[scholarchain.core.config.ConfigError], A]
  ): A =
    e.fold(es => fail(s"$what refused: ${es.map(_.message).mkString("; ")}"), identity)

  // ---- shared adapters (built lazily, after the dummy credentials are installed) ----------------

  private lazy val objects: ObjectStore = rightC("S3ObjectBackend.store")(
    S3ObjectBackend.store(cfg.storage, cfg.emulator)
  )
  private lazy val s3Backend: S3ObjectBackend = rightC("S3ObjectBackend.create")(
    S3ObjectBackend.create(cfg.storage, cfg.emulator)
  )
  private lazy val kv: KeyValueTables = rightC("KeyValueTables.live")(
    KeyValueTables.live(cfg.storage, cfg.emulator)
  )
  private lazy val serviceStores: ServiceStores = rightC("ServiceStores.aws")(
    ServiceStores.aws(cfg)
  )
  private lazy val vectors: CheckedVectorStore = rightC("S3VectorsBackend.store")(
    S3VectorsBackend.store(cfg.storage, cfg.emulator)
  )
  private lazy val graph: NeptuneGraphStore = rightC("NeptuneGraphStore.create")(
    NeptuneGraphStore.create(cfg.storage, GraphAccess.READ, cfg.emulator)
  )

  /** Queue settings for the emulator run: 2 s visibility, 2 receives before dead-letter, 1 s wait.
    * (The configured 300 s visibility is a production value; the adapter takes the settings.)
    */
  private val queueSettings = JobQueueSettings(2, 2, 1, 100)
  private lazy val queue: SqsJobQueue =
    val client = rightC("SqsJobQueue.client")(SqsJobQueue.client(cfg))
    right("SqsJobQueue.connect")(
      SqsJobQueue.connect(
        client,
        Names.jobsQueue,
        Names.deadLetterQueue,
        queueSettings,
        Retrier.system(cfg.storage.retry),
        cfg.storage.apiCallTimeoutMs
      )
    )

  // ---- fixed data --------------------------------------------------------------------------------

  private val GraphRunId = RtFixtures.GraphRunId
  private val GraphHex = GraphRunId.stripPrefix("sc:run:")
  private val T0 = Instant.parse("2026-11-23T12:00:00Z")
  private val prov = ObjectProvenance(GraphRunId, "semantic-templates-v1", "fact-files/x.jsonl")
  private def loc(role: BucketRole, key: String) = S3Location(role, key)

  // ==== 0. profile and credentials ===============================================================

  test("profile: the loader activates the emulator profile with loopback endpoints only") {
    op("profile", "ConfigLoader.load (emulator profile)", "ConfigLoader.load") {
      assert(cfg.emulator.active)
      AwsService.values.foreach { s =>
        val e = cfg.emulator.endpointFor(s).getOrElse(fail(s"no endpoint for $s"))
        val host = java.net.URI.create(e).getHost
        assert(host == "127.0.0.1" || host == "localhost" || host == "::1", s"$s -> $e")
      }
      assertEquals(cfg.storage.targets.region, Some("us-east-2"))
      s"emulator active; 5 endpoint overrides on ${EmulatorProfile.endpoint}; Region us-east-2"
    }
  }

  test("credentials: every adapter client resolves the static dummy key, never another") {
    op("profile", "credential resolution", "S3/DynamoDB/S3 Vectors/SQS/Neptune client factories") {
      val clients: Vector[(String, software.amazon.awssdk.core.SdkClient)] = Vector(
        "S3ObjectBackend.client" -> rightC("s3")(S3ObjectBackend.client(cfg.storage, cfg.emulator)),
        "LiveDynamoBackend.client" ->
          rightC("ddb")(LiveDynamoBackend.client(cfg.storage, cfg.emulator)),
        "S3VectorsBackend.client" ->
          rightC("vec")(S3VectorsBackend.client(cfg.storage, cfg.emulator)),
        "SqsJobQueue.client" -> rightC("sqs")(SqsJobQueue.client(cfg)),
        "SdkNeptuneDataClient.sdkClient" -> rightC("nep")(
          SdkNeptuneDataClient.sdkClient(
            "us-east-2",
            None,
            cfg.storage.neptune.port,
            cfg.storage.apiCallTimeoutMs,
            cfg.emulator
          )
        )
      )
      try
        clients.foreach { (name, c) =>
          val conf = c.serviceClientConfiguration()
          val aws = conf.asInstanceOf[software.amazon.awssdk.awscore.AwsServiceClientConfiguration]
          val id = aws.credentialsProvider().resolveIdentity().join()
          assertEquals(id.accessKeyId(), EmulatorProfile.DummyAccessKeyId, name)
          assertEquals(
            conf.endpointOverride().map(_.toString).orElse(""),
            EmulatorProfile.endpoint,
            name
          )
        }
      finally clients.foreach(_._2.close())
      "5 of 5 adapter clients: endpoint override = emulator, access key = static dummy " +
        "(via the aws.accessKeyId system property, the first link of the SDK default chain)"
    }
  }

  test("profile: TLS through the emulator trust store, then request authentication") {
    val s3 = EmulatorProfile.fixtureS3()
    try
      val r = scala.util.Try(s3.listBuckets())
      op("profile", "TLS handshake (trust store from the profile)", "AwsClients.trustManagers") {
        // Any HTTP answer (even a 403) proves the TLS handshake against the emulator CA.
        r match
          case scala.util.Success(_) => "handshake ok"
          case scala.util.Failure(
                e: software.amazon.awssdk.awscore.exception.AwsServiceException
              ) =>
            s"handshake ok (HTTP ${e.statusCode} answer)"
          case scala.util.Failure(e) => fail(s"no HTTP answer: $e")
      }
      op("profile", "request authentication (static dummy credentials)", "S3 ListBuckets") {
        r.get
        "the emulator accepts the static dummy credentials"
      }
    finally s3.close()
  }

  // ==== 1. fixtures ==============================================================================

  test("fixtures: S3 buckets") {
    val s3 = EmulatorProfile.fixtureS3()
    try
      Vector(Names.rawBucket, Names.curatedBucket, Names.graphBucket, Names.ragBucket).foreach {
        b =>
          fixture(s"S3 CreateBucket $b") {
            s3.createBucket(
              CreateBucketRequest
                .builder()
                .bucket(b)
                .createBucketConfiguration(
                  CreateBucketConfiguration.builder().locationConstraint("us-east-2").build()
                )
                .build()
            )
          }
      }
    finally s3.close()
    fixturesCreated(fixtures.keys.filter(_.startsWith("S3 CreateBucket")))
  }

  private val kvTables: Vector[(DynamoTable, String)] = Vector(
    DynamoTable.RUN_LEDGER -> Names.runLedger,
    DynamoTable.ENTITY_LINK_CACHE -> Names.entityLinkCache,
    DynamoTable.QUERY_SESSION -> Names.querySession,
    DynamoTable.EVIDENCE_BUNDLE -> Names.evidenceBundle,
    DynamoTable.ARTIFACT_REGISTRY -> Names.artifactRegistry
  )

  test("fixtures: DynamoDB tables (five dynamodb-items-v1 tables, idempotency, jobs)") {
    val ddb = EmulatorProfile.fixtureClient(DynamoDbClient.builder(), AwsService.DYNAMODB)
    def attr(n: String) =
      AttributeDefinition.builder().attributeName(n).attributeType(ScalarAttributeType.S).build()
    def key(n: String, t: KeyType) = KeySchemaElement.builder().attributeName(n).keyType(t).build()
    try
      kvTables.foreach { (t, name) =>
        fixture(s"DynamoDB CreateTable ${t.logicalName}") {
          ddb.createTable(
            CreateTableRequest
              .builder()
              .tableName(name)
              .billingMode(BillingMode.PAY_PER_REQUEST)
              .attributeDefinitions(attr(t.partitionKey), attr(t.sortKey))
              .keySchema(key(t.partitionKey, KeyType.HASH), key(t.sortKey, KeyType.RANGE))
              .build()
          )
        }
      }
      Vector("idempotency" -> Names.idempotency, "jobs" -> Names.jobs).foreach { (n, name) =>
        fixture(s"DynamoDB CreateTable $n") {
          ddb.createTable(
            CreateTableRequest
              .builder()
              .tableName(name)
              .billingMode(BillingMode.PAY_PER_REQUEST)
              .attributeDefinitions(attr(DynamoVersionedTable.PartitionKey))
              .keySchema(key(DynamoVersionedTable.PartitionKey, KeyType.HASH))
              .build()
          )
        }
      }
    finally ddb.close()
    fixturesCreated(fixtures.keys.filter(_.startsWith("DynamoDB CreateTable")))
  }

  test("fixtures: SQS dead-letter queue and job queue with a redrive policy") {
    val sqs = EmulatorProfile.fixtureClient(SqsClient.builder(), AwsService.SQS)
    try
      var dlqArn = ""
      fixture("SQS CreateQueue dead-letter") {
        val url = sqs
          .createQueue(CreateQueueRequest.builder().queueName(Names.deadLetterQueue).build())
          .queueUrl()
        dlqArn = sqs
          .getQueueAttributes(
            GetQueueAttributesRequest
              .builder()
              .queueUrl(url)
              .attributeNames(QueueAttributeName.QUEUE_ARN)
              .build()
          )
          .attributes()
          .get(QueueAttributeName.QUEUE_ARN)
        assert(dlqArn != null && dlqArn.endsWith(s":${Names.deadLetterQueue}"), dlqArn)
      }
      fixture("SQS CreateQueue jobs (RedrivePolicy maxReceiveCount 2)") {
        needs("SQS CreateQueue dead-letter")
        val policy = ujson.write(
          ujson.Obj("deadLetterTargetArn" -> dlqArn, "maxReceiveCount" -> "2")
        )
        sqs.createQueue(
          CreateQueueRequest
            .builder()
            .queueName(Names.jobsQueue)
            .attributes(
              Map(
                QueueAttributeName.REDRIVE_POLICY -> policy,
                QueueAttributeName.VISIBILITY_TIMEOUT -> "2"
              ).asJava
            )
            .build()
        )
      }
      fixture("SQS CreateQueue without redrive policy (refusal case)") {
        sqs.createQueue(CreateQueueRequest.builder().queueName(Names.jobsQueue + "-plain").build())
      }
    finally sqs.close()
    fixturesCreated(fixtures.keys.filter(_.startsWith("SQS CreateQueue")))
  }

  private val Dim = 4
  private lazy val indexNames = cfg.storage.s3Vectors.indexes
  private lazy val profileIndex: String = indexNames.researcherProfile

  test("fixtures: S3 Vectors bucket and researcher-profile index (dimension 4, cosine)") {
    val sv = EmulatorProfile.fixtureClient(S3VectorsClient.builder(), AwsService.S3_VECTORS)
    try
      fixture("S3 Vectors CreateVectorBucket") {
        sv.createVectorBucket(
          CreateVectorBucketRequest.builder().vectorBucketName(Names.vectorBucket).build()
        )
      }
      fixture(s"S3 Vectors CreateIndex $profileIndex") {
        needs("S3 Vectors CreateVectorBucket")
        sv.createIndex(
          CreateIndexRequest
            .builder()
            .vectorBucketName(Names.vectorBucket)
            .indexName(profileIndex)
            .dataType(DataType.FLOAT32)
            .dimension(Dim)
            .distanceMetric(DistanceMetric.COSINE)
            .metadataConfiguration(
              MetadataConfiguration
                .builder()
                .nonFilterableMetadataKeys("textKey", "textHash", "runId")
                .build()
            )
            .build()
        )
      }
    finally sv.close()
    fixturesCreated(fixtures.keys.filter(_.startsWith("S3 Vectors")))
  }

  // ==== 2. S3 ====================================================================================

  private val S3Buckets = Vector(
    s"S3 CreateBucket ${Names.rawBucket}",
    s"S3 CreateBucket ${Names.graphBucket}",
    s"S3 CreateBucket ${Names.ragBucket}"
  )
  private val objKey = s"load-files/run_id=$GraphHex/dynamodb/EntityLinkCache.jsonl"
  private val objBytes = "line one\nline two\n".getBytes(StandardCharsets.UTF_8)

  test("S3: put (conditional create with checksum and provenance metadata)") {
    op("S3", "HeadObject + PutObject (If-None-Match *, x-amz-checksum-sha256)", "ObjectStore.put") {
      needs(S3Buckets*)
      objects.put(loc(BucketRole.GRAPH, objKey), objBytes, prov) match
        case PutResult.Written(sha) => s"Written sha256 $sha"
        case other                  => right("put")(Left(other.toString))
    }
  }

  test("S3: repeated put of identical bytes is Unchanged; different bytes are a Conflict") {
    op("S3", "HeadObject (compare recorded sc-sha256)", "ObjectStore.put (repeat)") {
      needs(S3Buckets*)
      val again = objects.put(loc(BucketRole.GRAPH, objKey), objBytes, prov)
      assert(again.isInstanceOf[PutResult.Unchanged], again.toString)
      val other = objects.put(loc(BucketRole.GRAPH, objKey), "different".getBytes, prov)
      assert(other.isInstanceOf[PutResult.Conflict], other.toString)
      val stored = right("get")(objects.get(loc(BucketRole.GRAPH, objKey))).get
      assertEquals(stored.byteArray.toVector, objBytes.toVector, "content never overwritten")
      "identical: Unchanged; different: Conflict; stored bytes unchanged"
    }
  }

  test("S3: the create-only condition is enforced by the store itself (If-None-Match)") {
    op("S3", "PutObject If-None-Match * on an existing key", "S3ObjectBackend.putIfAbsent") {
      needs(S3Buckets*)
      val k = loc(BucketRole.GRAPH, s"load-files/run_id=$GraphHex/neptune/nodes.csv")
      val b1 = "a,b\n".getBytes
      val b2 = "c,d\n".getBytes
      def b64(b: Array[Byte]) =
        java.util.Base64.getEncoder.encodeToString(
          java.security.MessageDigest.getInstance("SHA-256").digest(b)
        )
      assertEquals(s3Backend.putIfAbsent(k, b1, Map("sc-sha256" -> "x"), b64(b1)), true)
      val second = s3Backend.putIfAbsent(k, b2, Map("sc-sha256" -> "y"), b64(b2))
      val (bytes, _) = s3Backend.get(k).get
      assert(!second, "the second create-only put must be refused (412)")
      assertEquals(bytes.toVector, b1.toVector, "the first object must survive")
      "second put -> 412 PreconditionFailed -> false; first object intact"
    }
  }

  test("S3: a put whose bytes do not match the SHA-256 checksum is rejected by the store") {
    op("S3", "PutObject with a wrong x-amz-checksum-sha256", "S3ObjectBackend.putIfAbsent") {
      needs(S3Buckets*)
      val k = loc(BucketRole.GRAPH, s"load-files/run_id=$GraphHex/neptune/edges.csv")
      val wrong = java.util.Base64.getEncoder.encodeToString(Array.fill[Byte](32)(7))
      val r = scala.util.Try(s3Backend.putIfAbsent(k, "x,y\n".getBytes, Map.empty, wrong))
      r.failed.toOption.flatMap(Unsupported.detail).foreach(d => throw Unsupported(d))
      assert(r.isFailure, s"a checksum mismatch was accepted: $r")
      assertEquals(s3Backend.head(k), None, "nothing stored")
      s"rejected: ${r.failed.get.getClass.getSimpleName}; nothing stored"
    }
  }

  test("S3: get verifies bytes against the recorded SHA-256 and returns provenance") {
    op("S3", "GetObject", "ObjectStore.get") {
      needs(S3Buckets*)
      val o = right("get")(objects.get(loc(BucketRole.GRAPH, objKey))).getOrElse(fail("absent"))
      assertEquals(o.byteArray.toVector, objBytes.toVector)
      assertEquals(o.provenance, prov)
      assertEquals(right("absent get")(objects.get(loc(BucketRole.GRAPH, objKey + ".none"))), None)
      s"${objBytes.length} bytes, sha256 verified, provenance intact; absent key -> None (404)"
    }
  }

  test("S3: head returns size, recorded SHA-256 and provenance (user metadata)") {
    op("S3", "HeadObject", "ObjectStore.head") {
      needs(S3Buckets*)
      val h = right("head")(objects.head(loc(BucketRole.GRAPH, objKey))).getOrElse(fail("absent"))
      assertEquals(h.size, objBytes.length.toLong)
      assert(h.sha256.isDefined)
      assertEquals(h.provenance, Some(prov))
      "size, sc-sha256, sc-run-id, sc-schema-version, sc-source round-trip"
    }
  }

  test("S3: list returns the keys under a prefix in key order, bounded by maxKeys") {
    op("S3", "ListObjectsV2", "ObjectStore.list") {
      needs(S3Buckets*)
      val prefix = s"curated/dataset=dblp/run_id=$GraphHex/"
      val keys = (1 to 5).map(i => s"${prefix}part-0000$i.jsonl").toVector
      keys.foreach(k => objects.put(loc(BucketRole.RAW, k), k.getBytes, prov))
      val all = right("list")(objects.list(loc(BucketRole.RAW, prefix), 100))
      assertEquals(all.map(_.location.key), keys.sorted)
      val three = right("list 3")(objects.list(loc(BucketRole.RAW, prefix), 3))
      assertEquals(three.map(_.location.key), keys.sorted.take(3))
      val none = right("list none")(objects.list(loc(BucketRole.RAW, "nothing-here/"), 10))
      assertEquals(none, Vector.empty)
      "5 keys in order; maxKeys 3 -> first 3; empty prefix -> none"
    }
  }

  // Semantic texts in the RAG bucket read by their s3-vectors-metadata-v2 textKey.
  private def textOf(entity: String) = s"researcher-profile text of $entity"
  private def textBytes(text: String): Array[Byte] =
    ujson
      .write(ujson.Obj("textHash" -> TextHash.of(text), "renderedText" -> text))
      .getBytes(StandardCharsets.UTF_8)
  private def textKey(index: String, textHash: String): String =
    s"texts/$index/run_id=$GraphHex/${textHash.stripPrefix("sha256:")}.json"

  test("S3: metadata v2 textKey: a text put under its textKey reads back hash-verified") {
    op("S3", "PutObject + GetObject (RAG bucket, v2 textKey)", "TextStore.overObjects.read") {
      needs(S3Buckets*)
      val text = textOf("openalex:A9001")
      val h = TextHash.of(text)
      val key = textKey(profileIndex, h)
      val put = objects.put(loc(BucketRole.RAG, key), textBytes(text), prov)
      assert(put.isInstanceOf[PutResult.Written], put.toString)
      val ts = TextStore.overObjects(objects, Set(Names.ragBucket))
      assertEquals(ts.read(key, h), Right(text))
      assert(ts.read(key, TextHash.of("other")).isLeft, "a different expected hash is refused")
      assert(
        ts.read(s"s3://${Names.ragBucket}/$key", h).left.exists(_.contains("refused")),
        "a URI instead of a key is refused"
      )
      val absent = TextHash.of("never stored")
      assert(ts.read(textKey(profileIndex, absent), absent).left.exists(_.contains("absent")))
      "text read by textKey, SHA-256 verified; wrong hash, s3:// URI, absent key refused"
    }
  }

  // ==== 3. DynamoDB ==============================================================================

  private def mentionId(i: Int) = s"sc:mention:${RtFixtures.sha(s"mention-$i")}"
  private val R1 = "orcid:0000-0002-1825-0097"
  private def linkItem(i: Int, confidence: Double = 0.97): EntityLinkCacheItem =
    EntityLinkCacheItem(
      mentionId(i),
      R1,
      "doi:10.5555/scholarchain.test.0001",
      i % 7,
      s"Josiah Carberry ${"%04d".format(i % 3 + 1)}",
      ResolutionPath.ACCEPTED_LINK_MERGE,
      MergeStatus.MERGED,
      MatchOutcome.ACCEPTED,
      confidence,
      Vector(MatchPath.EXACT_ID),
      2,
      0,
      0,
      1,
      "graph-v1",
      GraphRunId
    )

  test("DynamoDB: EntityLinkCache conditional create, read back, repeat and conflict") {
    op(
      "DynamoDB",
      "PutItem attribute_not_exists + GetItem (consistent)",
      "KeyValueTable[EntityLinkCacheItem].put/get"
    ) {
      needs("DynamoDB CreateTable EntityLinkCache")
      val t = kv.entityLinkCache
      val item = linkItem(1)
      assertEquals(t.put(item), WriteOutcome.Written)
      assertEquals(rightV("get")(t.get(ItemKey(item.mentionId, item.researcherId))), Some(item))
      assertEquals(t.put(item), WriteOutcome.Unchanged)
      val changed = t.put(linkItem(1, confidence = 0.5))
      assert(changed.isInstanceOf[WriteOutcome.Conflict], changed.toString)
      assertEquals(rightV("get")(t.get(ItemKey(item.mentionId, item.researcherId))), Some(item))
      assertEquals(rightV("absent")(t.get(ItemKey(mentionId(999), R1))), None)
      "Written; read back equal; repeat Unchanged; changed content Conflict (not overwritten)"
    }
  }

  test("DynamoDB: EntityLinkCache batch write and query by mentionId") {
    op("DynamoDB", "BatchWriteItem + Query", "KeyValueTable.putAll/query") {
      needs("DynamoDB CreateTable EntityLinkCache")
      val t = kv.entityLinkCache
      val items = (10 until 40).map(i => linkItem(i)).toVector
      val rep = t.putAll(items, _.mentionId)
      assertEquals((rep.newWrites, rep.failureCount), (30L, 0L), rep.toString)
      val q = rightV("query")(t.query(mentionId(17), None, 10))
      assertEquals(q, Vector(linkItem(17)))
      val again = t.putAll(items, _.mentionId)
      assertEquals(again.unchanged, 30L, again.toString)
      s"30 items written (${rep.toString.take(80)}); query(mentionId) -> 1; reload 30 Unchanged"
    }
  }

  test("DynamoDB: RunLedger query with a sort-key prefix (begins_with)") {
    op("DynamoDB", "Query begins_with(entryKey)", "KeyValueTable[RunLedgerItem].query") {
      needs("DynamoDB CreateTable RunLedger")
      val t = kv.runLedger
      val rows = Vector(
        RunLedgerItem(
          GraphRunId,
          LedgerEntryKey.Manifest,
          LedgerStatus.RECORDED,
          "{}",
          Some(1),
          0,
          0,
          T0.toString
        ),
        RunLedgerItem(
          GraphRunId,
          LedgerEntryKey.Step(1),
          LedgerStatus.SUCCEEDED,
          "{}",
          None,
          0,
          0,
          T0.toString
        ),
        RunLedgerItem(
          GraphRunId,
          LedgerEntryKey.Step(2),
          LedgerStatus.FAILED,
          "{}",
          None,
          0,
          1,
          T0.toString
        )
      )
      rows.foreach(r => assertEquals(t.put(r), WriteOutcome.Written))
      val steps = rightV("query steps")(t.query(GraphRunId, Some("step#"), 10))
      assertEquals(steps.map(_.entryKey.render), Vector("step#001", "step#002"))
      val all = rightV("query all")(t.query(GraphRunId, None, 10))
      assertEquals(all.size, 3)
      "3 rows written; begins_with(step#) -> 2 in step order; all -> 3"
    }
  }

  test("DynamoDB: idempotency store claim, in-progress, conflict, complete, replay") {
    op(
      "DynamoDB",
      "GetItem + PutItem (create / version-conditional replace)",
      "IdempotencyStore.claim/complete/get"
    ) {
      needs("DynamoDB CreateTable idempotency", "DynamoDB CreateTable jobs")
      val s = serviceStores.idempotency
      val hashA = QueryRequest.requestHash(QueryRequest.question("Who coauthored most?"))
      val hashB = QueryRequest.requestHash(QueryRequest.question("Who bridges communities?"))
      rightS("claim")(s.claim("idem-1", hashA, "qry-a", T0)) match
        case IdempotencyClaim.Created(r) => assertEquals(r.state, IdempotencyState.IN_PROGRESS)
        case other                       => fail(s"expected Created, got $other")
      assert(
        rightS("claim2")(s.claim("idem-1", hashA, "qry-b", T0.plusSeconds(1)))
          .isInstanceOf[IdempotencyClaim.InProgress]
      )
      assertEquals(
        rightS("claim3")(s.claim("idem-1", hashB, "qry-b", T0.plusSeconds(1))),
        IdempotencyClaim.Conflict
      )
      val ref = ResponseRef.accepted("qry-a", "job-a")
      assertEquals(
        rightS("complete")(s.complete("idem-1", ref, T0.plusSeconds(2))).state,
        IdempotencyState.COMPLETED
      )
      rightS("replay")(s.claim("idem-1", hashA, "qry-c", T0.plusSeconds(3))) match
        case IdempotencyClaim.Replay(_, got) => assertEquals(got, ref)
        case other                           => fail(s"expected Replay, got $other")
      // FAILED -> a retry takes the key over, keeping the original query ID.
      rightS("claim4")(s.claim("idem-2", hashA, "qry-x", T0))
      assertEquals(
        rightS("fail")(s.fail("idem-2", T0.plusSeconds(1))).state,
        IdempotencyState.FAILED
      )
      rightS("retake")(s.claim("idem-2", hashA, "qry-y", T0.plusSeconds(2))) match
        case IdempotencyClaim.Created(r) => assertEquals(r.queryId, "qry-x")
        case other                       => fail(s"expected Created, got $other")
      assertEquals(rightS("get")(s.get("idem-none")), None)
      "Created; InProgress; Conflict; COMPLETED; Replay of the stored ref; FAILED key taken over"
    }
  }

  test("DynamoDB: concurrent claims of one idempotency key: exactly one owner") {
    op("DynamoDB", "PutItem attribute_not_exists under contention", "IdempotencyStore.claim") {
      needs("DynamoDB CreateTable idempotency", "DynamoDB CreateTable jobs")
      val s = serviceStores.idempotency
      val hashA = QueryRequest.requestHash(QueryRequest.question("Who coauthored most?"))
      val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
      try
        val fs =
          (1 to 6).map(i => pool.submit(() => s.claim("idem-race", hashA, s"qry-race-$i", T0)))
        val got = fs.map(_.get(60, java.util.concurrent.TimeUnit.SECONDS))
        val created = got.collect { case Right(IdempotencyClaim.Created(r)) => r.queryId }
        assertEquals(created.size, 1, got.toString)
        assertEquals(rightS("get")(s.get("idem-race")).map(_.queryId), Some(created.head))
        s"6 concurrent claims -> 1 Created, ${got.size - 1} InProgress/contended"
      finally pool.shutdownNow()
    }
  }

  test("DynamoDB: job store transitions QUEUED -> RUNNING -> SUCCEEDED, terminal never changes") {
    op("DynamoDB", "PutItem #v = :expected (optimistic)", "JobStore.create/claim/succeed/fail") {
      needs("DynamoDB CreateTable idempotency", "DynamoDB CreateTable jobs")
      val s = serviceStores.jobs
      val hashA = QueryRequest.requestHash(QueryRequest.question("Who coauthored most?"))
      val hashB = QueryRequest.requestHash(QueryRequest.question("Who bridges communities?"))
      val q = JobRecord.queued("job-1", "qry-job-1", hashA, T0)
      val stale = Duration.ofSeconds(300)
      assertEquals(rightS("create")(s.create(q)), JobCreate.Created(q))
      assertEquals(rightS("create again")(s.create(q)), JobCreate.Created(q))
      assertEquals(
        rightS("create other")(s.create(JobRecord.queued("job-1", "qry-other", hashB, T0))),
        JobCreate.Exists(q)
      )
      val running = rightS("claim")(s.claim("job-1", T0.plusSeconds(1), stale)) match
        case JobUpdate.Applied(r) => r
        case other                => fail(s"expected Applied, got $other")
      assertEquals((running.state, running.attempts), (JobState.RUNNING, 1))
      assert(
        rightS("dup claim")(s.claim("job-1", T0.plusSeconds(2), stale))
          .isInstanceOf[JobUpdate.Refused]
      )
      rightS("stage")(s.reportStage("job-1", "CLAIM_VERIFICATION", T0.plusSeconds(3)))
      val ok = rightS("succeed")(s.succeed("job-1", T0.plusSeconds(4))) match
        case JobUpdate.Applied(r) => r
        case other                => fail(s"expected Applied, got $other")
      assertEquals(ok.state, JobState.SUCCEEDED)
      val err = ApiError.of(ApiErrorCode.values.head, "x", "trace-1")
      assert(
        rightS("fail terminal")(s.fail("job-1", err, T0.plusSeconds(5)))
          .isInstanceOf[JobUpdate.Refused]
      )
      assertEquals(rightS("get")(s.get("job-1")), Some(ok))
      rightS("create 2")(s.create(JobRecord.queued("job-2", "qry-job-2", hashA, T0)))
      assert(
        rightS("fail queued")(s.fail("job-2", err, T0.plusSeconds(1)))
          .isInstanceOf[JobUpdate.Applied]
      )
      "QUEUED; identical create repeats; different record Exists; RUNNING; duplicate claim " +
        "Refused; stage; SUCCEEDED; terminal Refused; QUEUED -> FAILED (dead-letter)"
    }
  }

  test("DynamoDB: query answer store is write-once; the readiness probe reads") {
    op(
      "DynamoDB",
      "PutItem attribute_not_exists + GetItem",
      "QueryAnswerStore.put/get, ServiceStores.ping"
    ) {
      needs("DynamoDB CreateTable idempotency", "DynamoDB CreateTable jobs")
      val answer = upickle.default.read[QueryAnswer](
        Files.readString(
          RtFixtures.repoRoot.resolve("modules/core/src/test/resources/wire/query-answer-v1.json")
        )
      )
      val a = serviceStores.answers
      assertEquals(rightS("put")(a.put(answer, T0)), AnswerPut.Stored)
      assertEquals(rightS("put again")(a.put(answer, T0)), AnswerPut.Stored)
      assertEquals(rightS("get")(a.get(answer.queryId)), Some(answer))
      assertEquals(rightS("ping")(serviceStores.ping()), ())
      "answer stored, repeat idempotent, read back equal; ping Right"
    }
  }

  // ==== 4. SQS ===================================================================================

  private val SqsFixtures = Vector(
    "SQS CreateQueue dead-letter",
    "SQS CreateQueue jobs (RedrivePolicy maxReceiveCount 2)"
  )
  private def message(jobId: String) =
    JobMessage.of(
      jobId,
      s"qry-$jobId",
      "trace-1",
      QueryRequest.question("Who coauthored most?"),
      T0
    )

  test("SQS: connect resolves both queue URLs and checks the redrive policy") {
    op("SQS", "GetQueueUrl x2 + GetQueueAttributes(RedrivePolicy)", "SqsJobQueue.connect") {
      needs(SqsFixtures*)
      assert(queue.queueUrl.contains(Names.jobsQueue), queue.queueUrl)
      assert(queue.deadLetterQueueUrl.contains(Names.deadLetterQueue))
      assertEquals(right("ping")(queue.ping().left.map(_.message)), ())
      "both URLs resolved; RedrivePolicy targets the DLQ with maxReceiveCount 2; ping Right"
    }
  }

  test("SQS: connect refuses a queue without a redrive policy") {
    op("SQS", "GetQueueAttributes(RedrivePolicy) absent", "SqsJobQueue.connect (refusal)") {
      needs(SqsFixtures :+ "SQS CreateQueue without redrive policy (refusal case)"*)
      val client = rightC("client")(SqsJobQueue.client(cfg))
      try
        val r = SqsJobQueue.connect(
          client,
          Names.jobsQueue + "-plain",
          Names.deadLetterQueue,
          queueSettings,
          Retrier.system(cfg.storage.retry),
          cfg.storage.apiCallTimeoutMs
        )
        assert(r.left.exists(_.contains("RedrivePolicy")), r.toString)
        s"refused: ${r.left.toOption.get}"
      finally client.close()
    }
  }

  test("SQS: send, receive (visibility timeout hides it), redelivery, delete") {
    op("SQS", "SendMessage + ReceiveMessage + DeleteMessage", "SqsJobQueue.send/receive/delete") {
      needs(SqsFixtures*)
      val m = message("job-sqs-1")
      val id = right("send")(queue.send(m).left.map(_.message))
      val first = right("receive")(queue.receive(1).left.map(_.message))
      assertEquals(first.size, 1)
      assertEquals(first.head.message, Right(m))
      assertEquals(first.head.messageId, id)
      assertEquals(first.head.receiveCount, 1)
      val hidden = right("receive hidden")(queue.receive(1).left.map(_.message))
      assertEquals(hidden.size, 0, "a received message is invisible for the visibility timeout")
      Thread.sleep(3000)
      val second = right("receive again")(queue.receive(1).left.map(_.message))
      assertEquals(second.map(_.messageId), Vector(id), "visible again after the timeout")
      assertEquals(second.head.receiveCount, 2)
      assertEquals(right("delete")(queue.delete(second.head.receipt).left.map(_.message)), ())
      Thread.sleep(3000)
      val gone = right("receive after delete")(queue.receive(1).left.map(_.message))
      assertEquals(gone.size, 0)
      "sent; received (count 1, body decoded equal); hidden while invisible; redelivered " +
        "after 2 s (count 2); deleted; not redelivered"
    }
  }

  test("SQS: a message received maxReceiveCount times moves to the dead-letter queue") {
    op(
      "SQS",
      "redrive after maxReceiveCount + ReceiveMessage on the DLQ",
      "SqsJobQueue.receiveDeadLetters"
    ) {
      needs(SqsFixtures*)
      val m = message("job-sqs-dlq")
      val id = right("send")(queue.send(m).left.map(_.message))
      val counts = mutable.ArrayBuffer.empty[Int]
      var attempts = 0
      var moved = false
      while !moved && attempts < 6 do
        attempts += 1
        val got = right("receive")(queue.receive(1).left.map(_.message))
        got.foreach(r => counts += r.receiveCount)
        if got.isEmpty && counts.size >= 2 then moved = true
        else Thread.sleep(2500)
      assert(counts.size >= 2, s"receive counts $counts")
      val dl = right("dlq")(queue.receiveDeadLetters(10).left.map(_.message))
      assertEquals(dl.map(_.messageId), Vector(id), s"main-queue receive counts $counts")
      assertEquals(dl.head.message, Right(m))
      assertEquals(
        right("delete dlq")(queue.deleteDeadLetter(dl.head.receipt).left.map(_.message)),
        ()
      )
      s"received ${counts.mkString(",")} on the job queue, then moved; read from the DLQ and deleted"
    }
  }

  // ==== 5. S3 Vectors ============================================================================

  private lazy val modelVersion: String =
    EmbeddingConfig.modelVersion(EmbeddingProvider.FAKE, "voyage-4", Dim, EmbeddingDtype.FLOAT)
  private val EmbedRunId = s"sc:run:${RtFixtures.sha("embedding-run")}"
  private def entity(i: Int) = s"openalex:A${2000 + i}"
  private def dataOf(i: Int): Vector[Float] =
    if i == 0 then Vector(1f, 0f, 0f, 0f)
    else
      val a = 0.4 + i * 0.05
      Vector(math.cos(a).toFloat, math.sin(a).toFloat, 0.5f, ((i % 5) * 0.1).toFloat)

  /** 100 researcher-profile v2 records whose texts live in the RAG bucket. */
  private lazy val records: Vector[VectorRecordV2] = (0 until 100).toVector.map { i =>
    val h = TextHash.of(textOf(entity(i)))
    val m = VectorMetadata(
      entity(i),
      "all-years",
      VectorDocumentType.RESEARCHER_PROFILE,
      SourceType.DBLP,
      modelVersion,
      h,
      s"s3://${Names.ragBucket}/${textKey(profileIndex, h)}",
      EmbedRunId
    )
    val key = VectorMetadataContract.keyOf(m).fold(e => fail(e.message), identity)
    val v2 =
      VectorMetadataV2Contract.fromV1(m, Names.ragBucket).fold(es => fail(es.toString), identity)
    VectorRecordV2(key, dataOf(i), v2)
  }
  private val VecFixtures = Vector("S3 Vectors CreateVectorBucket")
  private def vecFixtures = VecFixtures :+ s"S3 Vectors CreateIndex $profileIndex"

  test("S3 Vectors: put 100 v2 vectors (GetIndex for the dimension, PutVectors in batches)") {
    op("S3 Vectors", "GetIndex + GetVectors + PutVectors", "CheckedVectorStore.putAllV2") {
      needs(vecFixtures*)
      val t0 = System.nanoTime
      val rep = vectors.putAllV2(profileIndex, records)
      val ms = (System.nanoTime - t0) / 1000000
      rep.problems.headOption.foreach(p =>
        Unsupported.detail(p.toString).foreach(d => throw Unsupported(d))
      )
      assertEquals((rep.written, rep.failureCount), (100L, 0L), rep.toString.take(600))
      s"100 written in $ms ms (batch size ${cfg.storage.s3Vectors.batchSize})"
    }
  }

  test("S3 Vectors: re-put is Unchanged; changed data under a stored key is a Conflict") {
    op("S3 Vectors", "GetVectors (compare) + PutVectors", "CheckedVectorStore.putAllV2 (repeat)") {
      needs(vecFixtures*)
      val again = vectors.putAllV2(profileIndex, records.take(10))
      assertEquals((again.unchanged, again.failureCount), (10L, 0L), again.toString.take(400))
      val changed = records(5).copy(data = Vector(0f, 0f, 1f, 0f))
      val c = vectors.putAllV2(profileIndex, Vector(changed))
      assertEquals(c.conflicts, 1L, c.toString.take(400))
      val stored = right("get")(vectors.getVectorsV2(profileIndex, Vector(records(5).key)))
      assertEquals(stored.map(_.data), Vector(records(5).data), "never overwritten")
      "10 identical re-puts Unchanged; changed data Conflict; stored vector unchanged"
    }
  }

  test("S3 Vectors: get returns data and v2 metadata (textKey, textHash) by key") {
    op("S3 Vectors", "GetVectors (returnData, returnMetadata)", "CheckedVectorStore.getVectorsV2") {
      needs(vecFixtures*)
      val keys = records.take(3).map(_.key)
      val got = right("get")(vectors.getVectorsV2(profileIndex, keys))
      assertEquals(got.sortBy(_.key), records.take(3).sortBy(_.key))
      val meta = right("meta")(vectors.getMetadataV2(profileIndex, keys :+ "absent-key"))
      assertEquals(meta.keySet, keys.toSet)
      "3 of 3 records equal (data and metadata); absent key omitted"
    }
  }

  test("S3 Vectors: query returns nearest neighbours with source pointers (textKey)") {
    op(
      "S3 Vectors",
      "QueryVectors (topK, $eq filter, returnMetadata, returnDistance)",
      "CheckedVectorStore.queryVectorsV2"
    ) {
      needs(vecFixtures*)
      val hits =
        right("query")(vectors.queryVectorsV2(profileIndex, Vector(1f, 0f, 0f, 0f), 5, Map.empty))
      assertEquals(hits.size, 5)
      assertEquals(hits.head.key, records(0).key, hits.map(h => (h.key, h.distance)).toString)
      assert(hits.head.distance < 1e-3, hits.head.distance.toString)
      hits.foreach { h =>
        val r = records.find(_.key == h.key).getOrElse(fail(s"unknown key ${h.key}"))
        assertEquals(h.textKey, r.metadata.textKey)
        assert(VectorMetadataV2Contract.TextKeyForm.matches(h.textKey), h.textKey)
      }
      // The source pointer resolves to the stored text when the text exists in the RAG bucket.
      val filtered = right("filtered")(
        vectors.queryVectorsV2(
          profileIndex,
          Vector(1f, 0f, 0f, 0f),
          3,
          Map("entityId" -> entity(42))
        )
      )
      assertEquals(filtered.map(_.key), Vector(records(42).key))
      s"top-5 by cosine, nearest = exact match (distance ${hits.head.distance}); every hit " +
        "carries its v2 textKey; entityId filter -> 1 hit"
    }
  }

  // ==== 6. Neptune data API ======================================================================

  private val Rid = s"sc:researcher:sc-id-v1:${RtFixtures.sha("Ada Lovelace")}"
  private val Rid2 = s"sc:researcher:sc-id-v1:${RtFixtures.sha("Grace Hopper")}"

  private def neptune(template: String, method: String)(
      call: NeptuneGraphStore => Either[String, ?]
  ): Unit =
    op("Neptune data", s"ExecuteOpenCypherQuery ($template)", method) {
      val r = call(graph)
      val v = right(template)(r)
      s"empty graph -> $v".take(200)
    }

  test("Neptune: T1 researcherById") {
    neptune("T1", "NeptuneGraphStore.researcherById")(_.researcherById(Rid))
  }
  test("Neptune: T2 researchersByNameKey") {
    neptune("T2", "NeptuneGraphStore.researchersByNameKey")(
      _.researchersByNameKey("ada lovelace", 5)
    )
  }
  test("Neptune: T3 metrics") {
    neptune("T3", "NeptuneGraphStore.metrics")(_.metrics(Rid, "all-years"))
  }
  test("Neptune: T4 coauthors") {
    neptune("T4", "NeptuneGraphStore.coauthors")(_.coauthors(Rid, "all-years", 10))
  }
  test("Neptune: T5 shortestPath") {
    neptune("T5", "NeptuneGraphStore.shortestPath")(_.shortestPath(Rid, Rid2, "all-years", 3))
  }
  test("Neptune: T6 communityMembers") {
    neptune("T6", "NeptuneGraphStore.communityMembers")(
      _.communityMembers(s"sc:community:${RtFixtures.sha("k1")}", "all-years", 10)
    )
  }
  test("Neptune: T7 topResearchers") {
    neptune("T7", "NeptuneGraphStore.topResearchers")(
      _.topResearchers(RankMetric.values.head, "all-years", 5)
    )
  }
  test("Neptune: T8 workById") {
    neptune("T8", "NeptuneGraphStore.workById")(_.workById("doi:10.5555/scholarchain.p11.0001"))
  }
  test("Neptune: T9 institutions") {
    neptune("T9", "NeptuneGraphStore.institutions")(_.institutions(Rid, 5))
  }
  test("Neptune: researcherGraphRunIds") {
    neptune("graph run IDs", "NeptuneGraphStore.researcherGraphRunIds")(_.researcherGraphRunIds(5))
  }

  // ==== 7. Vector subset upload (100-vector sample) into the emulator's S3 =====================

  test("upload: the vector subset uploader puts a 100-vector snapshot and its texts into S3") {
    op("S3", "HeadObject + PutObject x103 (+ RunLedger PutItem x2)", "SubsetUploader.upload") {
      needs(S3Buckets :+ "DynamoDB CreateTable RunLedger"*)
      val dir = Files.createTempDirectory("p11-emulator-upload")
      val snap = dir.resolve("snapshot")
      val header = VectorSubsetSnapshot.Header(
        EmbedRunId,
        RtFixtures.sha("embedding-manifest"),
        GraphRunId,
        modelVersion,
        Dim,
        "vector-subset-selection-v1",
        "sha256:" + RtFixtures.sha("selection"),
        100,
        T0.toString
      )
      val (manifest, manifestSha) = VectorSubsetSnapshot
        .write(snap, header, Vector((profileIndex, VectorDocumentType.RESEARCHER_PROFILE, records)))
        .fold(e => fail(e), identity)
      // The local text source: one semantic text object per vector.
      val (local, _) = LocalObjectBackend.store(dir.resolve("objects"), cfg.storage.retry)
      records.foreach { r =>
        val p = local.put(
          loc(BucketRole.RAG, r.metadata.textKey),
          textBytes(textOf(r.metadata.entityId)),
          prov
        )
        assert(p.isInstanceOf[PutResult.Written], p.toString)
      }
      val expect = SnapshotExpectations(modelVersion, Dim, indexNames, Set(Names.ragBucket))
      val manifestKey = s"vector-subsets/run_id=$GraphHex/${VectorSubsetContract.ManifestFileName}"
      val t0 = System.nanoTime
      val first = right("upload")(
        SubsetUploader.upload(snap, expect, manifestKey, objects, local, kv.runLedger)
      )
      val ms1 = math.max(1L, (System.nanoTime - t0) / 1000000)
      assertEquals(first.failureCount, 0L, first.toString.take(800))
      assertEquals(first.texts.written, 100L)
      val t1 = System.nanoTime
      val second = right("upload again")(
        SubsetUploader.upload(snap, expect, manifestKey, objects, local, kv.runLedger)
      )
      val ms2 = math.max(1L, (System.nanoTime - t1) / 1000000)
      assertEquals((second.texts.unchanged, second.textBytesWritten), (100L, 0L))
      // Object counts as seen through the S3 adapter.
      val textObjs = right("list texts")(
        objects.list(loc(BucketRole.RAG, s"texts/$profileIndex/run_id=$GraphHex/"), 1000)
      )
      val snapObjs = right("list snapshot")(
        objects.list(loc(BucketRole.RAG, s"vector-subsets/run_id=$GraphHex/"), 1000)
      )
      // The 101st text (written by the textKey test) shares the prefix.
      assert(textObjs.size == 100 || textObjs.size == 101, textObjs.size.toString)
      val back = right("read back")(VectorSubsetSnapshot.readObjects(objects, manifestKey, expect))
      assertEquals(back.manifestSha256, manifestSha)
      val ledger = rightV("ledger")(kv.runLedger.query(first.runId, None, 10))
      assertEquals(ledger.map(_.entryKey.render).sorted, Vector("load#s3", "step#001"))
      val objs = first.snapshotFiles.written + first.texts.written
      val bytes = first.snapshotBytesWritten + first.textBytesWritten
      uploadRecord ++= Vector(
        s"run tag ${EmulatorProfile.runTag}; RAG bucket ${Names.ragBucket}; subset run ${first.runId}",
        s"sample: ${manifest.totalVectors} vectors (index $profileIndex, dimension $Dim)",
        s"first upload: snapshot files written ${first.snapshotFiles.written} " +
          s"(${first.snapshotBytesWritten} bytes), texts written ${first.texts.written} " +
          s"(${first.textBytesWritten} bytes), total $objs objects, $bytes bytes, $ms1 ms, " +
          f"${objs * 1000.0 / ms1}%.1f objects/s, ${bytes * 1000.0 / ms1 / 1024}%.1f KiB/s",
        s"second upload (idempotent): snapshot unchanged ${second.snapshotFiles.unchanged}, " +
          s"texts unchanged ${second.texts.unchanged}, bytes written " +
          s"${second.snapshotBytesWritten + second.textBytesWritten}, $ms2 ms",
        s"listed through the adapter: ${textObjs.size} text objects under texts/$profileIndex/ " +
          s"(includes the textKey test object when present), ${snapObjs.size} snapshot objects " +
          s"under vector-subsets/; RunLedger rows ${ledger.map(_.entryKey.render).mkString(",")}"
      )
      s"$objs objects, $bytes bytes in $ms1 ms; rerun Unchanged; snapshot reads back from S3"
    }
  }
