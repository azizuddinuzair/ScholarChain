package scholarchain.entityresolution.adjudication

import scholarchain.entityresolution.adjudication.JValue.*

class StrictJsonSuite extends munit.FunSuite:

  private def ok(s: String): JValue = StrictJson.parse(s).fold(e => fail(s"$s: $e"), identity)
  private def bad(s: String): Unit = assert(StrictJson.parse(s).isLeft, s)

  test("values, member order, and surrounding JSON whitespace") {
    assertEquals(
      ok(" \t\r\n{\"b\":[1,-0.5e2,true,false,null],\"a\":\"x\"}\n"),
      JObj(
        Vector(
          "b" -> JArr(
            Vector(
              JNum("1", 1),
              JNum("-0.5e2", BigDecimal("-50")),
              JBool(true),
              JBool(false),
              JNull
            )
          ),
          "a" -> JStr("x")
        )
      )
    )
    assertEquals(ok("{}"), JObj(Vector.empty))
    assertEquals(ok("[]"), JArr(Vector.empty))
  }

  test("number grammar is exact") {
    for s <- Vector("0", "-0", "1.5", "1e5", "1E-5", "12.0e+3") do ok(s)
    for s <- Vector(
        "01",
        "+1",
        "1.",
        ".5",
        "1e",
        "-",
        "NaN",
        "Infinity",
        "-Infinity",
        "0x1",
        "1_000"
      )
    do bad(s)
  }

  test("strings: escapes, surrogate pairs, and refused raw control characters") {
    assertEquals(ok("\"a\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00e9\""), JStr("a\"\\/\b\f\n\r\té"))
    assertEquals(ok("\"\\ud83d\\ude00\""), JStr("\ud83d\ude00"))
    for s <- Vector(
        "\"a\u0001\"",
        "\"tab\there\"",
        "\"\\ud83d\"",
        "\"\\ude00\"",
        "\"\\x41\"",
        "\"\\u12\"",
        "\"open"
      )
    do bad(s)
  }

  test("duplicate keys, trailing content, and non-JSON syntax are refused") {
    for s <- Vector(
        "{\"a\":1,\"a\":2}",
        "{\"a\":1} {\"b\":2}",
        "{\"a\":1} trailing",
        "```json\n{\"a\":1}\n```",
        "Here is the answer: {\"a\":1}",
        "{'a':1}",
        "{\"a\":1,}",
        "[1,]",
        "{\"a\" 1}",
        "\uFEFF{\"a\":1}",
        "{\"a\":1 /* c */}",
        "",
        "   "
      )
    do bad(s)
  }

  test("depth and size limits") {
    ok("[" * StrictJson.MaxDepth + "]" * StrictJson.MaxDepth)
    bad("[" * (StrictJson.MaxDepth + 1) + "]" * (StrictJson.MaxDepth + 1))
    bad("\"" + "a" * StrictJson.MaxChars + "\"")
  }
