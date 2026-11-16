package scholarchain.entityresolutionllm.cache

import java.nio.file.{Files, Path}

import scholarchain.entityresolution.adjudication.{
  AdjudicationPort,
  AdjudicationReply,
  AdjudicationRequest,
  UnavailableReason
}
import scholarchain.entityresolutionllm.LlmTestSupport.*

class AdjudicationCacheStoreSuite extends munit.FunSuite:

  private def tmp(): Path = Files.createTempDirectory("er-cache")

  /** A port that records calls and checks the cache file does not exist yet when it is called. */
  private final class CountingPort(
      store: AdjudicationCacheStore,
      reply: AdjudicationRequest => AdjudicationReply
  ) extends AdjudicationPort:
    var calls = 0
    def adjudicate(r: AdjudicationRequest): AdjudicationReply =
      calls += 1
      assert(!Files.exists(store.pathOf(r.cacheKey)), "the model is never called for a cached key")
      reply(r)

  test("a response is written before it is returned, and a cached key never reaches the model") {
    val store = new AdjudicationCacheStore(tmp())
    val (_, req) = bandRequest()
    val inner = CountingPort(store, r => AdjudicationReply.Responded(validResponse(r), Digest))
    val port = new CachingAdjudicationPort(store, inner)
    val first = port.adjudicate(req)
    assertEquals(first, AdjudicationReply.Responded(validResponse(req), Digest))
    val file = store.pathOf(req.cacheKey)
    assert(Files.isRegularFile(file))
    val again =
      new CachingAdjudicationPort(new AdjudicationCacheStore(store.dir), inner).adjudicate(req)
    assertEquals(again, first)
    assertEquals(inner.calls, 1)
    assertEquals((port.cacheHits, port.cacheMisses), (0, 1))
    assertEquals(store.entryFiles, Vector(file))
    val listing = Files.list(file.getParent)
    try assertEquals(listing.count, 1L, "no temporary file is left behind")
    finally listing.close()
  }

  test("the entry holds the four key components and the pair, and no label, score, or feature") {
    val store = new AdjudicationCacheStore(tmp())
    val (_, req) = bandRequest()
    store.put(req, validResponse(req), Digest)
    val js = ujson.read(Files.readString(store.pathOf(req.cacheKey)))
    assertEquals(
      js.obj.keySet.toSet,
      Set(
        "format",
        "cacheKeyId",
        "inputHash",
        "promptVersion",
        "modelDigest",
        "policyVersion",
        "model",
        "entityKind",
        "leftId",
        "rightId",
        "rawResponse",
        "servedModelDigest"
      )
    )
    assertEquals(js("inputHash").str, req.cacheKey.inputHash)
    assertEquals(js("promptVersion").str, "adjudicate-v1")
    assertEquals(js("modelDigest").str, Digest)
    assertEquals(js("policyVersion").str, "er-v1")
  }

  test("unavailable replies are not cached") {
    val store = new AdjudicationCacheStore(tmp())
    val (_, req) = bandRequest()
    val inner = CountingPort(store, _ => AdjudicationReply.Unavailable(UnavailableReason.TIMEOUT))
    val port = new CachingAdjudicationPort(store, inner)
    port.adjudicate(req)
    port.adjudicate(req)
    assertEquals(inner.calls, 2)
    assertEquals(store.entryFiles, Vector.empty)
  }

  test("a mismatched or unreadable entry stops the run instead of calling the model") {
    val store = new AdjudicationCacheStore(tmp())
    val (_, req) = bandRequest()
    val (_, other) = bandRequest(target = "doi:10.5555/t.2")
    store.put(other, validResponse(other), Digest)
    // Put the other pair's entry under this request's key.
    Files.createDirectories(store.pathOf(req.cacheKey).getParent)
    Files.copy(store.pathOf(other.cacheKey), store.pathOf(req.cacheKey))
    val inner = CountingPort(store, _ => fail("must not be called"))
    intercept[CacheStoreFailure](new CachingAdjudicationPort(store, inner).adjudicate(req))
    Files.writeString(store.pathOf(req.cacheKey), "{not json")
    intercept[CacheStoreFailure](new CachingAdjudicationPort(store, inner).adjudicate(req))
    assertEquals(inner.calls, 0)
  }

  test("every key component changes the entry path") {
    val store = new AdjudicationCacheStore(tmp())
    val (_, a) = bandRequest()
    val (_, b) = bandRequest(llm().copy(modelDigest = "b" * 64))
    val (_, c) = bandRequest(target = "doi:10.5555/t.3")
    assertEquals(Set(a, b, c).map(r => store.pathOf(r.cacheKey)).size, 3)
  }
