package scholarchain.spark

import org.apache.spark.sql.types.*

/** Explicit Spark schemas of the inputs (core wire records as JSON Lines) and of shared output
  * structs. Scala 3 has no derived Spark encoders, so every table is read and written with the
  * DataFrame/Row API and these schemas. Field names equal the core record field names, so a row
  * maps to its core record by name ([[RecordRows]]).
  */
object Schemas:
  private def s(name: String): StructField = StructField(name, StringType, nullable = true)
  private def i(name: String): StructField = StructField(name, IntegerType, nullable = true)
  private def d(name: String): StructField = StructField(name, DoubleType, nullable = true)
  private def strings(name: String): StructField =
    StructField(name, ArrayType(StringType, containsNull = true), nullable = true)

  val sourceRef: StructType = StructType(Seq(s("dataset"), s("sourceRecordId"), s("snapshot")))

  /** core `Provenance`. */
  val provenance: StructType = StructType(
    Seq(
      StructField("sources", ArrayType(sourceRef, containsNull = true), nullable = true),
      s("runId"),
      s("policyVersion"),
      s("modelVersion"),
      s("promptVersion"),
      s("schemaVersion")
    )
  )

  private val provenanceField = StructField("provenance", provenance, nullable = true)

  /** core `ExternalId`. */
  val externalId: StructType = StructType(Seq(s("idType"), s("value")))

  val authorMention: StructType = StructType(
    Seq(
      s("mentionId"),
      i("position"),
      s("rawName"),
      s("normalizedName"),
      s("orcid"),
      s("sourceAuthorId"),
      s("affiliationRaw")
    )
  )

  /** work-v2 (`WorkRecord`). */
  val work: StructType = StructType(
    Seq(
      s("schemaVersion"),
      s("workId"),
      s("source"),
      s("sourceRecordId"),
      s("title"),
      s("normalizedTitle"),
      i("year"),
      s("venueId"),
      s("doi"),
      s("arxivId"),
      s("publicationType"),
      StructField("authors", ArrayType(authorMention, containsNull = true), nullable = true),
      strings("topicIds"),
      s("abstractTextRef"),
      provenanceField
    )
  )

  /** author-paper-v1 (`AuthorPaperRecord`). */
  val authorPaper: StructType = StructType(
    Seq(
      s("schemaVersion"),
      s("mentionId"),
      s("workId"),
      i("authorPosition"),
      s("rawName"),
      s("normalizedName"),
      i("year"),
      i("teamSize"),
      s("orcid"),
      s("sourceAuthorId"),
      s("affiliationRaw"),
      provenanceField
    )
  )

  /** mention-team-v1 (`MentionTeam`). */
  val mentionTeam: StructType = StructType(
    Seq(
      s("schemaVersion"),
      s("workId"),
      i("year"),
      strings("mentionIds"),
      i("teamSize"),
      provenanceField
    )
  )

  /** mention-pair-candidate-v1 (`MentionPairCandidate`, Hadoop J08). Read only by the Phase 8
    * read-only cross-check ([[PairCrosscheckJob]]); the graph itself never reads J08.
    */
  val mentionPairCandidate: StructType = StructType(
    Seq(
      s("schemaVersion"),
      s("workId"),
      i("year"),
      i("teamSize"),
      s("mentionA"),
      i("positionA"),
      s("mentionB"),
      i("positionB"),
      provenanceField
    )
  )

  /** venue-v2 (`Venue`). */
  val venue: StructType = StructType(
    Seq(
      s("schemaVersion"),
      s("venueId"),
      s("name"),
      s("normalizedName"),
      s("venueType"),
      strings("issns"),
      provenanceField
    )
  )

  val profileAffiliation: StructType = StructType(
    Seq(
      s("kind"),
      s("organizationName"),
      s("institutionId"),
      s("department"),
      s("role"),
      i("startYear"),
      i("endYear")
    )
  )

  /** source-author-profile-v1 (`SourceAuthorProfile`). */
  val sourceAuthorProfile: StructType = StructType(
    Seq(
      s("schemaVersion"),
      s("profileId"),
      s("sourceType"),
      s("sourceAuthorId"),
      s("displayName"),
      s("givenNames"),
      s("familyName"),
      strings("nameVariants"),
      s("orcid"),
      s("openAlexAuthorId"),
      StructField(
        "affiliations",
        ArrayType(profileAffiliation, containsNull = true),
        nullable = true
      ),
      StructField("externalIds", ArrayType(externalId, containsNull = true), nullable = true),
      provenanceField
    )
  )

  /** topic-v2 (`Topic`). */
  val topic: StructType =
    StructType(
      Seq(s("schemaVersion"), s("topicId"), s("name"), s("parentTopicId"), provenanceField)
    )

  /** institution-v2 (`Institution`). */
  val institution: StructType = StructType(
    Seq(
      s("schemaVersion"),
      s("institutionId"),
      s("name"),
      s("rorId"),
      s("countryCode"),
      provenanceField
    )
  )

  /** The match-decision-v4 (`MatchDecision`) fields the graph reads. The JSON reader ignores the
    * other fields (features, rules, reason codes, decision time).
    */
  val matchDecision: StructType = StructType(
    Seq(
      s("schemaVersion"),
      s("entityKind"),
      s("sourceKind"),
      s("sourceId"),
      s("targetKind"),
      s("targetId"),
      s("matchPath"),
      s("decision"),
      d("confidence"),
      provenanceField
    )
  )
