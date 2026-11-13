package scholarchain.core.model

import upickle.default.ReadWriter

// Evidence, query, answer, and run-manifest records.
//
// EvidenceItem and EvidenceBundle carry data provenance. QueryPlan, AnswerClaim, and
// AnswerResponse are runtime records: they do not come from a source dataset, so instead of a
// Provenance they carry their evidence links (evidence IDs, the evidence bundle ID) and the
// prompt, model, and dataset-snapshot versions that produced them. RunManifest is the root of
// provenance itself: every Provenance.runId points at one.

/** One metric value used as evidence. */
@upickle.implicits.allowUnknownKeys(false)
final case class MetricValue(
    metric: CollaborationMetric,
    value: Double,
    subjectId: String,
    window: TimeWindow
) derives ReadWriter

/** One piece of evidence supporting a runtime claim.
  *
  * @param evidenceId
  *   `EvidenceId.of(evidenceType, subjectIds, sourceVersion, contentHash)`, form
  *   `sc:evidence:<64 hex>`.
  * @param workId
  *   work the evidence comes from, when it comes from one.
  * @param sourceUri
  *   locator of the source record or stored text (for example an S3 URI or source URL).
  * @param graphPath
  *   ordered node IDs of a coauthorship path, when the evidence is a path.
  * @param score
  *   retrieval or ranking score; finite and non-negative.
  * @param text
  *   bounded excerpt or generated path summary. When present, `textHash` must be its hash.
  * @param textHash
  *   `sha256:<64 hex>` of the UTF-8 text (see `TextHash`).
  */
@upickle.implicits.allowUnknownKeys(false)
final case class EvidenceItem(
    schemaVersion: String,
    evidenceId: String,
    evidenceType: EvidenceType,
    workId: Option[String],
    researcherIds: Vector[String],
    edgeIds: Vector[String],
    sourceUri: String,
    chunkId: Option[String],
    graphPath: Option[Vector[String]],
    metric: Option[MetricValue],
    score: Double,
    text: Option[String],
    textHash: Option[String],
    provenance: Provenance
) derives ReadWriter

/** The bounded evidence set for one query.
  *
  * @param bundleId
  *   `EvidenceBundleId.of(queryId, items.map(_.evidenceId))`.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class EvidenceBundle(
    schemaVersion: String,
    bundleId: String,
    queryId: String,
    items: Vector[EvidenceItem],
    provenance: Provenance
) derives ReadWriter

/** A normalized, validated query plan. Limits are requested values; the service caps them with
  * configured maxima.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class QueryPlan(
    schemaVersion: String,
    queryId: String,
    operations: Vector[QueryOperation],
    window: TimeWindow,
    rankingMetric: Option[CollaborationMetric],
    researcherIds: Vector[String],
    topics: Vector[String],
    institutions: Vector[String],
    venues: Vector[String],
    graphLimit: Int,
    vectorLimit: Int,
    maxPathDepth: Int,
    plannerPromptVersion: Option[String],
    plannerModelVersion: Option[String]
) derives ReadWriter

/** One claim in an answer. VERIFIED claims cite at least one evidence ID; UNCERTAIN claims state
  * their uncertainty.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class AnswerClaim(
    schemaVersion: String,
    claimId: String,
    text: String,
    evidenceIds: Vector[String],
    verificationStatus: VerificationStatus,
    uncertainty: Option[String]
) derives ReadWriter

/** One ranked researcher in an answer, with the measures named in the course spec. */
@upickle.implicits.allowUnknownKeys(false)
final case class RankedResearcher(
    rank: Int,
    researcherId: String,
    displayName: String,
    publicationCount: Long,
    distinctCoauthorCount: Long,
    weightedDegree: Long,
    averageCoauthorsPerPaper: Double,
    maximumCoauthorsOnOnePaper: Long,
    maximumTeamWorkIds: Vector[String],
    componentId: Option[String],
    communityId: Option[String],
    bridgeMetric: Option[MetricValue],
    claimIds: Vector[String]
) derives ReadWriter

/** A complete answer. Every claim ID referenced by a ranked researcher appears in `claims`.
  *
  * @param window
  *   temporal boundary used for every metric in the answer.
  * @param promptVersions
  *   prompt version by agent or step name.
  * @param modelVersions
  *   model ID/version by agent or step name.
  * @param datasetSnapshots
  *   dataset snapshot by dataset name.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class AnswerResponse(
    schemaVersion: String,
    queryId: String,
    summary: String,
    window: TimeWindow,
    researchers: Vector[RankedResearcher],
    claims: Vector[AnswerClaim],
    evidenceBundleId: String,
    promptVersions: Map[String, String],
    modelVersions: Map[String, String],
    datasetSnapshots: Map[String, String]
) derives ReadWriter

/** The content of one pipeline run that its run ID is computed from: every [[RunManifest]] field
  * except `runId` and `attempt`. Not a wire record.
  */
final case class RunInputs(
    schemaVersion: String,
    pipeline: String,
    codeVersion: String,
    configHash: String,
    inputSnapshots: Map[String, String],
    policyVersions: Map[String, String],
    parameters: Map[String, String]
)

/** Immutable manifest of one pipeline run. `runId = RunId.of(inputs, attempt)`: it depends only on
  * the manifest content and the explicit attempt number, never on a clock. Build manifests with
  * [[RunManifest.create]].
  *
  * @param pipeline
  *   job or pipeline name.
  * @param codeVersion
  *   source revision (for example a Git commit) of the code that ran.
  * @param configHash
  *   `sha256:<64 hex>` of the resolved configuration.
  * @param inputSnapshots
  *   snapshot label by dataset name.
  * @param policyVersions
  *   policy version by policy name.
  * @param parameters
  *   remaining run parameters by name.
  * @param attempt
  *   attempt number (>= 1) allocated by the Phase 13 automation scripts (infra-engineer), never by
  *   core and never defaulted. A deliberate re-execution with identical inputs uses a new attempt
  *   number and so gets a new run ID.
  */
@upickle.implicits.allowUnknownKeys(false)
final case class RunManifest(
    schemaVersion: String,
    runId: String,
    pipeline: String,
    codeVersion: String,
    configHash: String,
    inputSnapshots: Map[String, String],
    policyVersions: Map[String, String],
    parameters: Map[String, String],
    attempt: Int
) derives ReadWriter:
  /** The content hashed into `runId` (everything except `runId` and `attempt`). */
  def inputs: RunInputs =
    RunInputs(
      schemaVersion,
      pipeline,
      codeVersion,
      configHash,
      inputSnapshots,
      policyVersions,
      parameters
    )

object RunManifest:
  /** Builds a manifest whose `runId` is `RunId.of(inputs, attempt)`.
    *
    * @param attempt
    *   required, no default; allocated by the Phase 13 automation scripts (infra-engineer).
    */
  def create(
      inputs: RunInputs,
      attempt: Int
  ): Either[scholarchain.core.validation.ValidationError, RunManifest] =
    scholarchain.core.ids.RunId
      .of(inputs, attempt)
      .map(id =>
        RunManifest(
          inputs.schemaVersion,
          id,
          inputs.pipeline,
          inputs.codeVersion,
          inputs.configHash,
          inputs.inputSnapshots,
          inputs.policyVersions,
          inputs.parameters,
          attempt
        )
      )
