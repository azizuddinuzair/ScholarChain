package scholarchain.services

import java.nio.charset.StandardCharsets
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

import scala.jdk.CollectionConverters.*

import ch.qos.logback.classic.{Level, LoggerContext}
import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.spi.{ILoggingEvent, LoggingEvent}
import ch.qos.logback.core.ConsoleAppender
import ch.qos.logback.core.status.Status

/** Phase 14 audit fix, work order step 3: the production logging configuration of the services
  * (`modules/services/src/main/resources/logback.xml`, the one file the services jar runs with in
  * local and AWS mode) is root INFO, never enables DEBUG, TRACE, or wire logging, keeps the HTTP
  * client and AWS SDK loggers at WARN or OFF, and writes library lines as JSON without argument
  * values. Before this file existed Logback ran with its built-in default (root DEBUG), so every
  * assertion below fails on the old behavior.
  */
class LoggingConfigSuite extends munit.FunSuite:
  private val Resource = "logback.xml"

  private def configUrl: java.net.URL =
    Option(getClass.getClassLoader.getResource(Resource))
      .getOrElse(fail(s"no $Resource on the services classpath"))

  /** A fresh logger context configured from the production file only (not the global one). */
  private def configured(): LoggerContext =
    val ctx = LoggerContext()
    val jc = JoranConfigurator()
    jc.setContext(ctx)
    jc.doConfigure(configUrl)
    ctx

  private val WireLoggers = Vector(
    "org.apache.hc.client5.http.wire",
    "org.apache.hc.client5.http.headers",
    "org.apache.http.wire",
    "org.apache.http.headers"
  )

  private val LibraryLoggers = Vector(
    "org.apache.hc",
    "org.apache.hc.client5.http.impl.classic.InternalHttpClient",
    "org.apache.hc.core5.http.impl.io",
    "org.apache.http.impl.conn",
    "software.amazon.awssdk",
    "software.amazon.awssdk.request",
    "software.amazon.awssdk.auth.signer.Aws4Signer",
    "software.amazon.awssdk.http.auth.aws.internal.signer",
    "software.amazon.awssdk.core.interceptor.ExecutionInterceptorChain",
    "io.netty.handler.logging.LoggingHandler"
  )

  test("exactly one logback.xml on the classpath, from the services module, and no test override") {
    val all = getClass.getClassLoader.getResources(Resource).asScala.toVector
    assertEquals(all.size, 1, all.mkString(", "))
    assert(all.head.toString.contains("modules/services"), all.head.toString)
    // logback-test.xml would win over logback.xml; none ships in any main resource tree.
    val testOverride = getClass.getClassLoader.getResources("logback-test.xml").asScala.toVector
    assertEquals(testOverride, Vector.empty)
  }

  test("the production configuration loads with no warning or error status") {
    val ctx = configured()
    try
      val bad = ctx.getStatusManager.getCopyOfStatusList.asScala.filter(_.getLevel >= Status.WARN)
      assertEquals(bad.map(_.getMessage).toVector, Vector.empty[String])
    finally ctx.stop()
  }

  test("root is INFO and no logger is DEBUG, TRACE, or ALL") {
    val ctx = configured()
    try
      val root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
      assertEquals(root.getLevel, Level.INFO)
      assert(!root.isDebugEnabled)
      (WireLoggers ++ LibraryLoggers).foreach(ctx.getLogger(_))
      ctx.getLoggerList.asScala.foreach { l =>
        assert(!l.isDebugEnabled, s"${l.getName} enables DEBUG")
        assert(l.getEffectiveLevel.isGreaterOrEqual(Level.INFO), l.getName)
      }
    finally ctx.stop()
  }

  test("wire and header loggers are OFF; HTTP client, AWS SDK, signing, Netty at WARN or OFF") {
    val ctx = configured()
    try
      WireLoggers.foreach { n =>
        assertEquals(ctx.getLogger(n).getEffectiveLevel, Level.OFF, n)
        assert(!ctx.getLogger(n).isErrorEnabled, n)
      }
      LibraryLoggers.foreach { n =>
        val l = ctx.getLogger(n)
        assert(l.getEffectiveLevel.isGreaterOrEqual(Level.WARN), s"$n is ${l.getEffectiveLevel}")
        assert(!l.isInfoEnabled, n)
      }
      // A wire logger below the configured one inherits OFF.
      assertEquals(
        ctx.getLogger("org.apache.hc.client5.http.wire.sub").getEffectiveLevel,
        Level.OFF
      )
    finally ctx.stop()
  }

  test("the file itself: no scan, include, property, conditional, or variable level") {
    val f = DocumentBuilderFactory.newInstance()
    f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    val in = configUrl.openStream()
    val doc =
      try f.newDocumentBuilder().parse(in)
      finally in.close()
    val top = doc.getDocumentElement
    assertEquals(top.getTagName, "configuration")
    assert(!top.getAttribute("scan").equalsIgnoreCase("true"), "scan must be off")
    assert(!top.getAttribute("debug").equalsIgnoreCase("true"), "status debug must be off")
    Seq("include", "property", "variable", "if", "define", "insertFromJNDI", "jmxConfigurator")
      .foreach(tag => assertEquals(doc.getElementsByTagName(tag).getLength, 0, tag))
    val levelled = Seq("logger", "root").flatMap { tag =>
      val nl = doc.getElementsByTagName(tag)
      (0 until nl.getLength).map(i => nl.item(i).asInstanceOf[org.w3c.dom.Element])
    }
    assert(levelled.nonEmpty)
    levelled.foreach { e =>
      val lv = e.getAttribute("level")
      assert(Set("INFO", "WARN", "ERROR", "OFF").contains(lv), s"${e.getAttribute("name")}: $lv")
    }
    val roots = doc.getElementsByTagName("root")
    assertEquals(roots.getLength, 1)
    assertEquals(roots.item(0).asInstanceOf[org.w3c.dom.Element].getAttribute("level"), "INFO")
  }

  test("library lines are one JSON object with the message template only, never argument values") {
    val ctx = configured()
    try
      val root = ctx.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
      val appender = root.getAppender("STDOUT_JSON").asInstanceOf[ConsoleAppender[ILoggingEvent]]
      assert(appender != null, "the root appender is STDOUT_JSON")
      assertEquals(appender.getTarget, "System.out")
      val secret = "planted-argument-value-7f3a"
      val event = LoggingEvent(
        classOf[LoggingConfigSuite].getName,
        ctx.getLogger("software.amazon.awssdk.request"),
        Level.WARN,
        "request failed for {}",
        null,
        Array[AnyRef](secret)
      )
      val line = String(appender.getEncoder.encode(event), StandardCharsets.UTF_8)
      assert(!line.contains(secret), line)
      val lines = line.linesIterator.filter(_.trim.nonEmpty).toVector
      assertEquals(lines.size, 1, line)
      val o = ujson.read(lines.head).obj
      assertEquals(o("level").str, "WARN")
      assertEquals(o("loggerName").str, "software.amazon.awssdk.request")
      assertEquals(o("message").str, "request failed for {}")
      assert(!o.contains("arguments") && !o.contains("formattedMessage"), line)
    finally ctx.stop()
  }
