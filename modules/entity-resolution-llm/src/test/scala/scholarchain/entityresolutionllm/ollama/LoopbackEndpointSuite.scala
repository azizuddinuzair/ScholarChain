package scholarchain.entityresolutionllm.ollama

import java.net.InetAddress

class LoopbackEndpointSuite extends munit.FunSuite:

  private def ip(s: String) = InetAddress.getByName(s)

  test("the three loopback host spellings are accepted and connect to a loopback literal") {
    val a = LoopbackEndpoint.check("http://127.0.0.1:11434").toOption.get
    assertEquals(a.baseUri.toString, "http://127.0.0.1:11434")
    val b = LoopbackEndpoint.check("http://[::1]:11434").toOption.get
    assertEquals(b.baseUri.toString, "http://[0:0:0:0:0:0:0:1]:11434")
    val c = LoopbackEndpoint.check("http://localhost:11434", _ => Seq(ip("127.0.0.1"))).toOption.get
    assertEquals(c.baseUri.toString, "http://127.0.0.1:11434", "the literal, never the name")
    assertEquals(LoopbackEndpoint.check("http://127.0.0.1/").map(_.port), Right(80))
  }

  test("non-loopback hosts are refused before any resolution") {
    var resolved = 0
    val r: String => Seq[InetAddress] = h => { resolved += 1; Seq(ip("127.0.0.1")) }
    Vector(
      "http://192.0.2.10:11434",
      "http://example.com:11434",
      "http://127.0.0.2:11434",
      "http://0.0.0.0:11434",
      "http://[::ffff:127.0.0.1]:11434",
      "http://localhost.example.com:11434"
    ).foreach(e => assert(LoopbackEndpoint.check(e, r).isLeft, e))
    assertEquals(resolved, 0)
  }

  test("a loopback name resolving to any non-loopback address is refused") {
    val mixed: String => Seq[InetAddress] = _ => Seq(ip("127.0.0.1"), ip("192.0.2.10"))
    assert(
      LoopbackEndpoint.check("http://localhost:11434", mixed).left.exists(_.contains("192.0.2.10"))
    )
    assert(LoopbackEndpoint.check("http://localhost:11434", _ => Seq.empty).isLeft)
    assert(
      LoopbackEndpoint
        .check("http://localhost:11434", _ => throw new java.net.UnknownHostException("x"))
        .isLeft
    )
  }

  test("user information, paths, queries, fragments, and other schemes are refused") {
    Vector(
      "http://user@127.0.0.1:11434",
      "http://127.0.0.1:11434/api",
      "http://127.0.0.1:11434?x=1",
      "http://127.0.0.1:11434#f",
      "ftp://127.0.0.1:11434",
      "127.0.0.1:11434",
      "not a uri"
    ).foreach(e => assert(LoopbackEndpoint.check(e).isLeft, e))
  }
