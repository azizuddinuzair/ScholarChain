package scholarchain.core.wire

import scala.util.control.NonFatal

import upickle.default.{read, write, ReadWriter}

import scholarchain.core.model.*
import scholarchain.core.validation.ValidationError
import scholarchain.core.validation.ValidationError.*
import scholarchain.core.validation.Validators

/** The wire contract of one record type: JSON codec (uPickle), current schema version, whether the
  * record carries provenance, and its validator.
  */
final case class WireContract[T](
    recordType: String,
    schemaVersion: String,
    hasProvenance: Boolean,
    validate: T => Vector[ValidationError]
)(using val rw: ReadWriter[T]):
  def supportedVersions: Set[String] = SchemaVersions.supported(schemaVersion)

object WireContract:
  given WireContract[WorkRecord] =
    WireContract("WorkRecord", SchemaVersions.Work, true, Validators.work)
  given WireContract[CanonicalResearcher] = WireContract(
    "CanonicalResearcher",
    SchemaVersions.CanonicalResearcher,
    true,
    Validators.canonicalResearcher
  )
  given WireContract[AuthorshipRecord] =
    WireContract("AuthorshipRecord", SchemaVersions.Authorship, true, Validators.authorship)
  given WireContract[PublicationTeam] = WireContract(
    "PublicationTeam",
    SchemaVersions.PublicationTeam,
    true,
    Validators.publicationTeam
  )
  given WireContract[CoauthorPairCandidate] = WireContract(
    "CoauthorPairCandidate",
    SchemaVersions.CoauthorPairCandidate,
    true,
    Validators.coauthorPairCandidate
  )
  given WireContract[CoauthorEdge] =
    WireContract("CoauthorEdge", SchemaVersions.CoauthorEdge, true, Validators.coauthorEdge)
  given WireContract[ResearcherMetrics] = WireContract(
    "ResearcherMetrics",
    SchemaVersions.ResearcherMetrics,
    true,
    Validators.researcherMetrics
  )
  given WireContract[Venue] = WireContract("Venue", SchemaVersions.Venue, true, Validators.venue)
  given WireContract[Institution] =
    WireContract("Institution", SchemaVersions.Institution, true, Validators.institution)
  given WireContract[Topic] = WireContract("Topic", SchemaVersions.Topic, true, Validators.topic)
  given WireContract[MatchCandidate] =
    WireContract("MatchCandidate", SchemaVersions.MatchCandidate, true, Validators.matchCandidate)
  given WireContract[MatchDecision] =
    WireContract("MatchDecision", SchemaVersions.MatchDecision, true, Validators.matchDecision)
  given WireContract[GraphNode] =
    WireContract("GraphNode", SchemaVersions.GraphNode, true, Validators.graphNode)
  given WireContract[GraphEdge] =
    WireContract("GraphEdge", SchemaVersions.GraphEdge, true, Validators.graphEdge)
  given WireContract[EvidenceItem] =
    WireContract("EvidenceItem", SchemaVersions.EvidenceItem, true, Validators.evidenceItem)
  given WireContract[EvidenceBundle] =
    WireContract("EvidenceBundle", SchemaVersions.EvidenceBundle, true, Validators.evidenceBundle)
  given WireContract[QueryPlan] =
    WireContract("QueryPlan", SchemaVersions.QueryPlan, false, Validators.queryPlan)
  given WireContract[AnswerClaim] =
    WireContract("AnswerClaim", SchemaVersions.AnswerClaim, false, Validators.answerClaim)
  given WireContract[AnswerResponse] =
    WireContract("AnswerResponse", SchemaVersions.AnswerResponse, false, Validators.answerResponse)
  given WireContract[RunManifest] =
    WireContract("RunManifest", SchemaVersions.RunManifest, false, Validators.runManifest)
  given WireContract[AuthorPaperRecord] =
    WireContract("AuthorPaperRecord", SchemaVersions.AuthorPaper, true, Validators.authorPaper)
  given WireContract[MentionTeam] =
    WireContract("MentionTeam", SchemaVersions.MentionTeam, true, Validators.mentionTeam)
  given WireContract[MentionPairCandidate] = WireContract(
    "MentionPairCandidate",
    SchemaVersions.MentionPairCandidate,
    true,
    Validators.mentionPairCandidate
  )
  given WireContract[SourceAuthorProfile] = WireContract(
    "SourceAuthorProfile",
    SchemaVersions.SourceAuthorProfile,
    true,
    Validators.sourceAuthorProfile
  )
  given WireContract[WorkText] =
    WireContract("WorkText", SchemaVersions.WorkText, true, Validators.workText)
  given WireContract[RejectRecord] =
    WireContract("RejectRecord", SchemaVersions.Reject, false, Validators.reject)

  // Phase 6 graph contracts.
  given WireContract[MentionResolution] = WireContract(
    "MentionResolution",
    SchemaVersions.MentionResolution,
    true,
    Validators.mentionResolution
  )
  given WireContract[CoauthorEdgeSupport] = WireContract(
    "CoauthorEdgeSupport",
    SchemaVersions.CoauthorEdgeSupport,
    true,
    Validators.coauthorEdgeSupport
  )
  given WireContract[ComponentSummary] = WireContract(
    "ComponentSummary",
    SchemaVersions.ComponentSummary,
    true,
    Validators.componentSummary
  )
  given WireContract[CommunityRecord] =
    WireContract("CommunityRecord", SchemaVersions.Community, true, Validators.community)
  given WireContract[CommunityLink] =
    WireContract("CommunityLink", SchemaVersions.CommunityLink, true, Validators.communityLink)
  given WireContract[PathEvidence] =
    WireContract("PathEvidence", SchemaVersions.PathEvidence, true, Validators.pathEvidence)
  given WireContract[DistanceEstimate] = WireContract(
    "DistanceEstimate",
    SchemaVersions.DistanceEstimate,
    true,
    Validators.distanceEstimate
  )
  given WireContract[TemporalTrendRow] =
    WireContract("TemporalTrendRow", SchemaVersions.TemporalTrend, true, Validators.temporalTrend)
  given WireContract[ResearcherTemporalDelta] = WireContract(
    "ResearcherTemporalDelta",
    SchemaVersions.ResearcherTemporalDelta,
    true,
    Validators.researcherTemporalDelta
  )
  given WireContract[ResearcherFact] =
    WireContract("ResearcherFact", SchemaVersions.ResearcherFact, true, Validators.researcherFact)
  given WireContract[CommunityFact] =
    WireContract("CommunityFact", SchemaVersions.CommunityFact, true, Validators.communityFact)
  given WireContract[PathFact] =
    WireContract("PathFact", SchemaVersions.PathFact, true, Validators.pathFact)
  given WireContract[WorkFact] =
    WireContract("WorkFact", SchemaVersions.WorkFact, true, Validators.workFact)
  given WireContract[GraphRunManifest] = WireContract(
    "GraphRunManifest",
    SchemaVersions.GraphRunManifest,
    false,
    Validators.graphRunManifest
  )
  given WireContract[LoadManifest] =
    WireContract("LoadManifest", SchemaVersions.LoadManifest, false, Validators.loadManifest)

/** Validated JSON encoding and decoding for wire records. Decoding checks, in order: the text is a
  * JSON object; `schemaVersion` is present and supported; `provenance` is present (for records that
  * carry it); the object matches the record shape (unknown keys are rejected); the object is in
  * canonical wire form (it equals the re-encoded record); and the record passes its validator.
  * Encoding validates before writing.
  */
object Wire:
  def encode[T](value: T)(using c: WireContract[T]): Either[Vector[ValidationError], String] =
    val errors = c.validate(value)
    if errors.nonEmpty then Left(errors) else Right(write(value)(using c.rw))

  def decode[T](json: String)(using c: WireContract[T]): Either[Vector[ValidationError], T] =
    def fail(e: ValidationError) = Left(Vector(e))
    val parsed =
      try Right(ujson.read(json))
      catch case NonFatal(e) => Left(e.getMessage)
    parsed match
      case Left(msg)             => fail(MalformedJson(c.recordType, String.valueOf(msg)))
      case Right(obj: ujson.Obj) =>
        obj.value.get("schemaVersion") match
          case None | Some(ujson.Null) => fail(MissingSchemaVersion(c.recordType))
          case Some(ujson.Str(v)) if !c.supportedVersions.contains(v) =>
            fail(UnsupportedSchemaVersion(c.recordType, v, c.supportedVersions))
          case Some(ujson.Str(_)) =>
            val provenance = obj.value.get("provenance")
            if c.hasProvenance && (provenance.isEmpty || provenance.contains(ujson.Null)) then
              fail(MissingProvenance(c.recordType))
            else
              try
                val value = read[T](obj)(using c.rw)
                // Strict wire form: the record must re-encode to the same JSON value. This
                // rejects lenient inputs uPickle would otherwise accept, such as a numeric
                // string for a number or an omitted optional field instead of null.
                if ujson.read(write(value)(using c.rw)) != obj then
                  fail(MalformedJson(c.recordType, "not in canonical wire form"))
                else
                  val errors = c.validate(value)
                  if errors.nonEmpty then Left(errors) else Right(value)
              catch
                case NonFatal(e) => fail(MalformedJson(c.recordType, String.valueOf(e.getMessage)))
          case Some(other) =>
            fail(
              InvalidField(
                "schemaVersion",
                s"must be a string, found ${other.getClass.getSimpleName}"
              )
            )
      case Right(_) => fail(MalformedJson(c.recordType, "expected a JSON object"))
