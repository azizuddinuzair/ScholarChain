package scholarchain.storage

import java.nio.file.{Files, Path}

import scholarchain.core.config.{ConfigLoader, ScholarChainConfig}
import scholarchain.core.storage.*
import scholarchain.storage.Fixtures.*
import scholarchain.storage.SubsetFixtures.*
import scholarchain.storage.graph.LocalGraphMain
import scholarchain.storage.objectstore.*

/** The graph run of the configured vector subset (`LocalGraphMain.graphRunFromSubset`) for both
  * serving sources (Phase 14 window repair 03, R1): with `vectorSubset.serving.source = s3` it
  * comes from the manifest in the RAG bucket, so an AWS-mode service needs no local folder; the
  * local source keeps its behaviour and never touches the object store. Fakes only, no AWS.
  */
class GraphRunFromSubsetSuite extends munit.FunSuite:
  private val tmp = FunFixture[Path](_ => Files.createTempDirectory("sc-graphrun"), deleteTree)

  private val Prefix = s"vector-subsets/run_id=$GraphHex/"
  private val ManifestKey = Prefix + VectorSubsetContract.ManifestFileName

  private def configWith(env: Map[String, String]): ScholarChainConfig =
    ConfigLoader
      .load(MinimalEnv ++ env, repoRoot)
      .fold(es => throw IllegalStateException(es.map(_.message).mkString("; ")), identity)

  private def s3Config(key: String = ManifestKey): ScholarChainConfig =
    configWith(
      Map(
        "SCHOLARCHAIN_VECTOR_SUBSET_SOURCE" -> "s3",
        "SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY" -> key
      )
    )

  /** An in-memory RAG bucket holding the small snapshot under [[Prefix]]. */
  private def uploaded(dir: Path): (ObjectStore, VectorSubsetManifest) =
    val snap = dir.resolve("s")
    val (manifest, _) = writeSmallSnapshot(snap)
    val (objects, _) = ObjectStore.inMemory(storage.retry)
    val prov = ObjectProvenance(GraphRunId, "vector-subset-v1", "vector-subset/test")
    Files.walk(snap).filter(Files.isRegularFile(_)).forEach { p =>
      val rel = snap.relativize(p).toString
      objects.put(S3Location(BucketRole.RAG, Prefix + rel), Files.readAllBytes(p), prov)
    }
    (objects, manifest)

  tmp.test("s3 source: the graph run comes from the RAG-bucket manifest, with no local folder") {
    dir =>
      val (objects, manifest) = uploaded(dir)
      val config = s3Config()
      assertEquals(config.vectorSubset.serving.localDir, None)
      val r = LocalGraphMain.graphRunFromSubset(config, () => Right(objects))
      assertEquals(r, Right(manifest.graphRunId))
      assertEquals(r, Right(GraphRunId))
  }

  test("s3 source without s3ManifestKey is refused with the variable name") {
    val config = configWith(Map("SCHOLARCHAIN_VECTOR_SUBSET_SOURCE" -> "s3"))
    var called = false
    val r = LocalGraphMain.graphRunFromSubset(
      config,
      () =>
        called = true
        Left("unused")
    )
    assert(clue(r).left.exists(_.contains("SCHOLARCHAIN_VECTOR_SUBSET_S3_KEY")))
    assert(!called)
  }

  tmp.test("s3 source: an absent manifest, a bad key, or a store failure is refused") { dir =>
    val (objects, _) = uploaded(dir)
    val absent = LocalGraphMain.graphRunFromSubset(
      s3Config(s"vector-subsets/x/${VectorSubsetContract.ManifestFileName}"),
      () => Right(objects)
    )
    assert(clue(absent).left.exists(_.contains("absent")))
    val badKey =
      LocalGraphMain.graphRunFromSubset(s3Config(Prefix + "other.json"), () => Right(objects))
    assert(clue(badKey).left.exists(_.contains(VectorSubsetContract.ManifestFileName)))
    val down = LocalGraphMain.graphRunFromSubset(s3Config(), () => Left("no Region configured"))
    assertEquals(down, Left("no Region configured"))
  }

  tmp.test("s3 source: a manifest that is not a vector-subset manifest is refused") { dir =>
    val (objects, _) = ObjectStore.inMemory(storage.retry)
    val prov = ObjectProvenance(GraphRunId, "vector-subset-v1", "vector-subset/test")
    objects.put(S3Location(BucketRole.RAG, ManifestKey), "{}".getBytes("UTF-8"), prov)
    val r = LocalGraphMain.graphRunFromSubset(s3Config(), () => Right(objects))
    assert(clue(r).left.exists(_.startsWith(ManifestKey)))
  }

  tmp.test("local source keeps its behaviour and never calls the object store") { dir =>
    val snap = dir.resolve("s")
    val (manifest, _) = writeSmallSnapshot(snap)
    var called = false
    val store = () =>
      called = true
      Left("unused")
    val ok = LocalGraphMain.graphRunFromSubset(
      configWith(Map("SCHOLARCHAIN_VECTOR_SUBSET_DIR" -> snap.toString)),
      store
    )
    assertEquals(ok, Right(manifest.graphRunId))
    val missing = LocalGraphMain.graphRunFromSubset(config, store)
    assertEquals(
      missing,
      Left(
        "no --graph-run-id and no vectorSubset.serving.localDir (SCHOLARCHAIN_VECTOR_SUBSET_DIR)"
      )
    )
    assert(!called)
  }
