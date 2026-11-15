package scholarchain.tests.adversarial

import java.nio.file.Path

import org.apache.hadoop.fs.{Path => HPath}
import org.apache.hadoop.io.{LongWritable, Text}
import org.apache.hadoop.mapreduce.Mapper

import scholarchain.core.model.*
import scholarchain.entityresolution.blocking.BlockingKey
import scholarchain.hadoop.blocking.{BlockRecord, BlockingKeyJob, CandidateJoinJob}
import scholarchain.hadoop.common.*
import scholarchain.hadoop.exact.ExactIdentifierIndexJob

/** Test-only mapper: each input line `<key>\t<value>` is emitted unchanged as one map output
  * record. It replaces the J03 and J05 mappers so that the J03 and J05 reducers receive keys that
  * `BlockingKey.parse` cannot read: the production mappers already refuse to emit such keys, so a
  * reducer sees one only through a defect upstream (repair 04, finding M5, defence in depth).
  */
class InjectKeysMapper extends Mapper[LongWritable, Text, Text, Text]:
  private val k = new Text()
  private val v = new Text()
  override def map(
      key: LongWritable,
      value: Text,
      context: Mapper[LongWritable, Text, Text, Text]#Context
  ): Unit =
    val line = value.toString
    val tab = line.indexOf('\t')
    if tab > 0 then
      k.set(line.substring(0, tab))
      v.set(line.substring(tab + 1))
      context.write(k, v)

/** Unparseable blocking and exact-identifier keys in J03, J05, and J06 (Phase 4 repair 04 step 6,
  * regression cases for review finding M5). A key that `BlockingKey.parse` cannot read back, or an
  * intermediate line that cannot be read, becomes a `CONTRACT_VALIDATION_FAILED` reject that is a
  * valid reject-v1 record with no excerpt and no raw hash; the job completes, and the readable
  * groups still give their output. Behaviour under test: `modules/hadoop` J03, J05, J06
  * (`hadoop-engineer`).
  */
class UnparseableKeysSuite extends munit.FunSuite:
  import AdversarialSupport.*

  override val munitTimeout = scala.concurrent.duration.Duration(10, "min")

  private val emSpace = cps(0x2003)
  private val ideographicSpace = cps(0x3000)

  /** Keys `BlockingKey.parse` refuses: an ASCII space, a Unicode space (`Character.isWhitespace`),
    * an unknown key-type code, too few segments, an empty value, and a bad policy version.
    */
  private def badKeys(code: String): Vector[String] = Vector(
    s"er-v1/$code/bad space",
    s"er-v1/$code/bad${emSpace}em",
    s"er-v1/$code/x${ideographicSpace}",
    "er-v1/ZZ/unknown-code",
    s"er-v1/$code",
    s"er-v1/$code/",
    s"not a version/$code/value"
  )

  test("the bad keys really are refused by BlockingKey.parse") {
    (badKeys("WD") ++ badKeys("WT")).foreach(k => assert(BlockingKey.parse(k).isLeft, k))
  }

  private def work(key: String, title: String, doi: Option[String] = None): WorkRecord =
    accepted(
      article(key, title, extra = doi.fold("")(d => s"<ee>https://doi.org/$d</ee>"))
    )

  private def ref(w: WorkRecord): EntityRef = EntityRefs.fromWork(w, 100)._1

  private def injectedInput(dir: Path, lines: Seq[String]): InputSpec =
    val f = write(dir.resolve("in/injected.tsv"), lines.mkString("\n") + "\n")
    InputSpec("injected", f.toString, InputMode.LINES, None, "run")

  private def checkGroupRejects(
      rej: Vector[RejectRecord],
      r: JobResult,
      bad: Vector[String],
      membersPerBadKey: Int,
      memberIds: Set[String]
  ): Unit =
    assertEquals(rej.size, bad.size, rej.map(_.detail).mkString("\n"))
    assertEquals(rej.map(_.reasonCode).distinct, Vector(RejectReason.CONTRACT_VALIDATION_FAILED))
    assertEquals(rej.flatMap(_.sourceRecordKey).sorted, bad.map(_.trim).sorted)
    rej.foreach { x =>
      assert(x.detail.contains("cannot be read back"), x.detail)
      assert(memberIds.exists(x.detail.contains), s"no member named: ${x.detail}")
      assertEquals(x.excerpt, None, x.toString)
      assertEquals(x.rawHash, None, x.toString)
      assertEquals(x.runId, runId)
    }
    assertEquals(r.counter(Counters.Rejected), bad.size.toLong)
    assertEquals(r.counter("UNREADABLE_KEY_GROUPS", Counters.DetailGroup), bad.size.toLong)
    assertEquals(
      r.counter("UNREADABLE_KEY_GROUP_MEMBERS", Counters.DetailGroup),
      bad.size.toLong * membersPerBadKey
    )
    assertEquals(r.counter("REJECTS_FALLBACK_ENCODED", Counters.DetailGroup), 0L)

  test("J03: an exact key the reducer cannot read is a group reject; readable keys still index") {
    val root = workDir("unparseable-j03")
    val a = ref(work("journals/unp/A20", "Exact A", Some("10.5555/unp.1")))
    val b = ref(work("journals/unp/B20", "Exact B", Some("10.5555/unp.1")))
    val good = "er-v1/WD/doi:10.5555/unp.1"
    assert(BlockingKey.parse(good).isRight)
    val bad = badKeys("WD")
    val injected = (bad :+ good).flatMap(k => Vector(s"$k\t${a.json}", s"$k\t${b.json}"))
    val s = settings()
    val job =
      ExactIdentifierIndexJob.configure(
        conf(root),
        s,
        Vector(injectedInput(root, injected)),
        stageDir(root, Stage.J03)
      )
    job.setMapperClass(classOf[InjectKeysMapper])
    val out = stageDir(root, Stage.J03)
    val r = JobSupport.run(job, Stage.J03, out)
    val c = job.getConfiguration
    checkGroupRejects(rejects(c, out), r, bad, 2, Set(a.id, b.id))
    val index = lines(c, new HPath(out, OutputNames.ExactIndex))
    assertEquals(index.map(l => ujson.read(l)("key").str), Vector(good))
    assertEquals(
      ujson.read(index.head)("entries").arr.map(_("id").str).toVector.sorted,
      Vector(a.id, b.id).sorted
    )
    assertEquals(r.counter(Counters.Accepted), 1L)
  }

  test(
    "J05: a primary key the reducer cannot read is a group reject; readable groups still block"
  ) {
    val root = workDir("unparseable-j05")
    val policy = settings().blockingPolicy.toOption.get
    val wa = work("journals/unp/T20", "Unparseable keys in blocking reducers")
    val wb = work("journals/unp/T21", "Unparseable keys in blocking reducers")
    val (a, b) = (ref(wa), ref(wb))
    val ka = a.keys(policy)
    val good = ka.primary.get.render
    assertEquals(b.keys(policy).primary.map(_.render), Some(good))
    val (ja, jb) = (a.withRefinements(ka).json, b.withRefinements(b.keys(policy)).json)
    val bad = badKeys(good.split("/")(1))
    val injected = (bad :+ good).flatMap(k => Vector(s"$k\t$ja", s"$k\t$jb"))
    val s = settings()
    val out = stageDir(root, Stage.J05)
    val job = BlockingKeyJob.configure(conf(root), s, Vector(injectedInput(root, injected)), out)
    job.setMapperClass(classOf[InjectKeysMapper])
    val r = JobSupport.run(job, Stage.J05, out)
    val c = job.getConfiguration
    checkGroupRejects(rejects(c, out), r, bad, 2, Set(a.id, b.id))
    val blocks = lines(c, new HPath(out, OutputNames.Blocks))
    assertEquals(blocks.map(l => ujson.read(l)("primaryKey").str), Vector(good))
    val groups = lines(c, new HPath(out, OutputNames.Groups))
    assertEquals(groups.map(l => ujson.read(l)("primaryKey").str), Vector(good))
    assertEquals(r.counter(Counters.Accepted), 1L)
  }

  test("J06: unreadable block lines and unparseable block keys are rejects; good blocks pair") {
    val root = workDir("unparseable-j06")
    val a = ref(work("journals/unp/P20", "Pairs survive bad blocks"))
    val b = ref(work("journals/unp/P21", "Pairs survive bad blocks"))
    val c2 = ref(work("journals/unp/Q20", "Another readable block"))
    val d = ref(work("journals/unp/Q21", "Another readable block"))
    val good = "er-v1/WT/pairs_survive_bad"
    assert(BlockingKey.parse(good).isRight)
    def block(key: String, primary: String, members: Vector[EntityRef]) =
      upickle.default.write(BlockRecord(key, primary, members))
    val bad = badKeys("WT")
    val input = Vector("{not json", "{\"key\": 1}", "[]") ++
      bad.map(k => block(k, k, Vector(a, b))) ++
      Vector(
        block(good, good, Vector(a, b)),
        // Only `key` is parsed; an unreadable primaryKey label does not stop the block.
        block("er-v1/WT/another_readable", "er-v1/WT/another readable", Vector(c2, d))
      )
    val f = write(root.resolve("in/blocks.jsonl"), input.mkString("\n") + "\n")
    val s = settings()
    val r = runJ06Input(root, s, f)
    val rej = rejects(r.c, r.dir)
    // "{not json", a wrongly typed key, "[]", and each bad key: one reject each.
    val expected = 3 + bad.size
    assertEquals(rej.size, expected, rej.map(_.detail).mkString("\n"))
    assertEquals(rej.map(_.reasonCode).distinct, Vector(RejectReason.CONTRACT_VALIDATION_FAILED))
    assertEquals(rej.count(_.detail.contains("cannot be read back")), bad.size)
    assertEquals(rej.count(_.detail.startsWith("unreadable")), 3)
    rej.foreach { x =>
      assertEquals(x.excerpt, None, x.toString)
      assertEquals(x.rawHash, None, x.toString)
      assert(x.byteOffset.isDefined, x.toString)
    }
    assertEquals(rej.flatMap(_.byteOffset).distinct.size, expected, "each reject locates its line")
    assertEquals(r.result.counter(Counters.Rejected), expected.toLong)
    assertEquals(r.result.counter(Counters.SchemaFailure), expected.toLong)
    assertEquals(
      r.result.counter("UNREADABLE_INTERNAL_RECORDS", Counters.DetailGroup),
      expected.toLong
    )
    val cands = records[MatchCandidate](r.c, new HPath(r.dir, OutputNames.Candidates))
    assertEquals(
      cands.map(_.provenance.sources.map(_.sourceRecordId).sorted.mkString(" ")).sorted,
      Vector("journals/unp/P20 journals/unp/P21", "journals/unp/Q20 journals/unp/Q21")
    )
    cands.foreach(x => assert(BlockingKey.parse(x.blockingKey).isRight, x.blockingKey))
    assertEquals(r.result.counter(Counters.EmittedPair), 2L)
  }

  private def runJ06Input(root: Path, s: PipelineSettings, f: Path): Ran =
    val c = conf(root)
    val out = stageDir(root, Stage.J06)
    val in = Vector(InputSpec("blocks", f.toString, InputMode.LINES, None, "run"))
    Ran(c, out, JobSupport.run(CandidateJoinJob.configure(c, s, in, out), Stage.J06, out))
