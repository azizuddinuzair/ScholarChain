package scholarchain.hadoop.dblp

import java.io.{ByteArrayInputStream, StringReader}
import javax.xml.XMLConstants
import javax.xml.parsers.{SAXParser, SAXParserFactory}

import scala.util.control.NonFatal
import scala.util.matching.Regex

import org.xml.sax.{Attributes, InputSource, SAXException, SAXParseException}
import org.xml.sax.ext.DeclHandler
import org.xml.sax.helpers.DefaultHandler

import scholarchain.hadoop.common.NestingLimits

/** General entities declared in the committed DBLP DTD (`datasets/samples/dblp/dblp.dtd`), read
  * with the JDK XML parser's declaration handler. Parameter entities are skipped.
  */
object DtdEntities:
  private val CharRef: Regex = "&#(x[0-9A-Fa-f]+|[0-9]+);".r

  /** Expands numeric character references (some parsers report entity values unexpanded). */
  def expandCharRefs(s: String): String =
    CharRef.replaceAllIn(
      s,
      m =>
        val ref = m.group(1)
        val cp =
          if ref.startsWith("x") then Integer.parseInt(ref.drop(1), 16) else Integer.parseInt(ref)
        Regex.quoteReplacement(new String(Character.toChars(cp)))
    )

  /** Entity name -> replacement text, for every general entity the DTD declares. The DTD is read
    * from `dtd` only: any other external reference fails.
    */
  def load(dtd: Array[Byte]): Map[String, String] =
    val factory = SAXParserFactory.newInstance()
    factory.setNamespaceAware(false)
    factory.setValidating(false)
    val parser = factory.newSAXParser()
    val found = Map.newBuilder[String, String]
    val decl = new DeclHandler:
      override def elementDecl(name: String, model: String): Unit = ()
      override def attributeDecl(
          eName: String,
          aName: String,
          `type`: String,
          mode: String,
          value: String
      ): Unit = ()
      override def internalEntityDecl(name: String, value: String): Unit =
        if !name.startsWith("%") then found += name -> expandCharRefs(value)
      override def externalEntityDecl(name: String, publicId: String, systemId: String): Unit =
        ()
    parser.setProperty("http://xml.org/sax/properties/declaration-handler", decl)
    val handler = new DefaultHandler:
      override def resolveEntity(publicId: String, systemId: String): InputSource =
        if systemId != null && systemId.endsWith("/dblp.dtd") || systemId == "dblp.dtd" then
          val src = new InputSource(new ByteArrayInputStream(dtd))
          src.setSystemId(systemId)
          src
        else throw new SAXException(s"external reference not allowed: $systemId")
    val doc = """<?xml version="1.0"?><!DOCTYPE dblp SYSTEM "dblp.dtd"><dblp/>"""
    val source = new InputSource(new StringReader(doc))
    source.setSystemId("file:///scholarchain/dblp-entities/doc.xml")
    parser.parse(source, handler)
    found.result()

/** One author or editor of a DBLP record. */
final case class DblpPerson(name: String, orcid: Option[String])

/** One parsed top-level DBLP record.
  *
  * @param fields
  *   text of every child element other than author and editor, by element name, in document order.
  *   Text is the element's full text content (markup such as `<i>` or `<sub>` inside a title is
  *   dropped, its text kept), with whitespace runs (including line breaks) collapsed to one space.
  */
final case class DblpRecord(
    recordType: String,
    key: Option[String],
    mdate: Option[String],
    publtype: Option[String],
    authors: Vector[DblpPerson],
    editors: Vector[DblpPerson],
    fields: Map[String, Vector[String]]
):
  def first(field: String): Option[String] =
    fields.getOrElse(field, Vector.empty).find(_.nonEmpty)
  def all(field: String): Vector[String] = fields.getOrElse(field, Vector.empty)

/** Parses one DBLP record. Entity references declared in the DTD are replaced by numeric character
  * references before parsing; an undeclared entity therefore fails as malformed XML. The parser
  * refuses DOCTYPE declarations and external entities inside records. One instance per task (it is
  * not thread-safe).
  */
final class DblpRecordParser(entities: Map[String, String]):
  private val parser: SAXParser =
    val f = SAXParserFactory.newInstance()
    f.setNamespaceAware(false)
    f.setValidating(false)
    f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    f.setFeature("http://xml.org/sax/features/external-general-entities", false)
    f.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    f.newSAXParser()

  private val Predefined = Set("amp", "lt", "gt", "quot", "apos")
  private val EntityRef: Regex = "&([A-Za-z_][A-Za-z0-9._\\-]*);".r

  private val numeric: Map[String, String] = entities.map { (name, value) =>
    val refs = value.codePoints.toArray.map(cp => s"&#$cp;").mkString
    name -> refs
  }

  def expandEntities(text: String): String =
    if text.indexOf('&') < 0 then text
    else
      EntityRef.replaceAllIn(
        text,
        m =>
          val name = m.group(1)
          if Predefined.contains(name) then Regex.quoteReplacement(m.matched)
          else Regex.quoteReplacement(numeric.getOrElse(name, m.matched))
      )

  def parse(text: String): Either[String, DblpRecord] =
    val handler = new RecordHandler
    try
      parser.reset()
      parser.parse(new InputSource(new StringReader(expandEntities(text))), handler)
      handler.result
    catch
      case e: SAXParseException =>
        Left(s"line ${e.getLineNumber} column ${e.getColumnNumber}: ${e.getMessage}")
      case _: StackOverflowError => Left(NestingLimits.TooDeep)
      case NonFatal(e)           => Left(String.valueOf(e.getMessage))

  private final class RecordHandler extends DefaultHandler:
    private var depth = 0
    private var recordType: String = null
    private var key: Option[String] = None
    private var mdate: Option[String] = None
    private var publtype: Option[String] = None
    private var field: String = null
    private var orcid: Option[String] = None
    private val text = new java.lang.StringBuilder
    private val authors = Vector.newBuilder[DblpPerson]
    private val editors = Vector.newBuilder[DblpPerson]
    private val fields = scala.collection.mutable.LinkedHashMap.empty[String, Vector[String]]

    private def attr(a: Attributes, n: String): Option[String] =
      Option(a.getValue(n)).map(_.trim).filter(_.nonEmpty)

    override def startElement(uri: String, local: String, qName: String, a: Attributes): Unit =
      depth += 1
      // Review Q1: a record nested deeper than the limit is malformed input, rejected here.
      if depth > NestingLimits.MaxDepth then throw new SAXException(NestingLimits.TooDeep)
      if depth == 1 then
        recordType = qName
        key = attr(a, "key")
        mdate = attr(a, "mdate")
        publtype = attr(a, "publtype")
      else if depth == 2 then
        field = qName
        orcid = attr(a, "orcid")
        text.setLength(0)

    override def characters(ch: Array[Char], start: Int, length: Int): Unit =
      if depth >= 2 && field != null then text.append(ch, start, length)

    override def endElement(uri: String, local: String, qName: String): Unit =
      if depth == 2 && field != null then
        val v = DblpRecordParser.collapse(text.toString)
        field match
          case "author" => authors += DblpPerson(v, orcid)
          case "editor" => editors += DblpPerson(v, orcid)
          case f        => fields.update(f, fields.getOrElse(f, Vector.empty) :+ v)
        field = null
      depth -= 1

    def result: Either[String, DblpRecord] =
      if recordType == null then Left("no record element")
      else
        Right(
          DblpRecord(
            recordType,
            key,
            mdate,
            publtype,
            authors.result(),
            editors.result(),
            fields.toMap
          )
        )

object DblpRecordParser:
  /** Collapses every whitespace run (including line breaks) to one space and trims. */
  def collapse(s: String): String = s.replaceAll("\\s+", " ").trim
