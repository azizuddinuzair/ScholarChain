package scholarchain.rag.runtime.plan

import java.util.Locale

/** Defence in depth for plan texts (names, topic, institution, venue). The primary defence is
  * structural: plans carry typed parameters only, graph templates are constant texts with
  * parameters, and no plan text ever reaches a template except as a normalized name key. This guard
  * additionally refuses a text that reads like database code, so an injected `MATCH ... DELETE`
  * never even becomes a parameter value:
  *   - any text containing two or more distinct query keywords (openCypher, Gremlin, SQL), at least
  *     one of which reads or changes data ([[Verbs]]), or
  *   - any text containing a Gremlin traversal start (`g.V`, `g.E`) or a procedure call (`CALL
  *     db.`, `apoc.`).
  * A single keyword alone (for example a surname "Match" or a topic "graph deletion") is allowed.
  */
object PlanTextGuard:
  val Keywords: Set[String] = Set(
    "MATCH",
    "OPTIONAL",
    "WHERE",
    "RETURN",
    "DELETE",
    "DETACH",
    "MERGE",
    "CREATE",
    "REMOVE",
    "SET",
    "UNWIND",
    "CALL",
    "YIELD",
    "LOAD",
    "DROP",
    "SELECT",
    "INSERT",
    "UPDATE",
    "TRUNCATE",
    "ALTER",
    "UNION"
  )

  /** Keywords that read or change data; a refused text holds at least one of them. */
  val Verbs: Set[String] = Set(
    "MATCH",
    "DELETE",
    "DETACH",
    "MERGE",
    "CREATE",
    "REMOVE",
    "UNWIND",
    "CALL",
    "DROP",
    "SELECT",
    "INSERT",
    "UPDATE",
    "TRUNCATE",
    "ALTER"
  )

  private val Traversal = "(?i)(^|[^a-z0-9])g\\s*\\.\\s*[ve]\\b|(?i)call\\s+db\\.|(?i)apoc\\.".r

  /** None when the text is acceptable; otherwise the reason (never echoing the text). */
  def check(field: String, text: String): Option[String] =
    if text == null then None
    else
      val words = text.toUpperCase(Locale.ROOT).split("[^A-Z]+").toSet
      val hits = words.intersect(Keywords)
      if hits.size >= 2 && hits.exists(Verbs.contains) then
        Some(s"$field reads like database code (query keywords)")
      else if Traversal.findFirstIn(text).isDefined then
        Some(s"$field reads like database code (traversal or procedure call)")
      else None
