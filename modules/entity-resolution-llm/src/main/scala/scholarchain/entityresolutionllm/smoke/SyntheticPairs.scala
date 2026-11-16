package scholarchain.entityresolutionllm.smoke

import scholarchain.core.ids.MentionId
import scholarchain.core.model.{MatchEntityKind, MatchRefKind, SourceRef, SourceType}
import scholarchain.entityresolution.adjudication.AdjudicationInput
import scholarchain.entityresolution.features.{ResearcherFeatureInput, WorkFeatureInput}
import scholarchain.entityresolution.scoring.PairEvidence

/** Synthetic candidate pairs for the live client smoke test. Invented names, titles, and
  * identifiers (DOI prefix 10.5555 is the DOI test prefix; mention IDs are hashes of invented
  * record keys). No pair, field, or value comes from the datasets or from any evaluation label.
  * Each pair's features put it in the LLM band of the `er-v1` policy at the Phase 5 thresholds.
  */
object SyntheticPairs:

  final case class Pair(name: String, evidence: PairEvidence, input: AdjudicationInput)

  private val Snapshot = "synthetic"
  private def mention(key: String) = MentionId.of(SourceType.DBLP, s"synthetic/$key", 0)
  private def ordered(a: String, b: String) = if a < b then (a, b) else (b, a)

  private val work: Pair =
    val src = "CROSSREF:10.5555/synthetic.0001"
    val tgt = "doi:10.5555/synthetic.0001"
    Pair(
      "work: same title stem, one shared author list",
      PairEvidence(
        MatchEntityKind.WORK,
        MatchRefKind.SOURCE_RECORD,
        src,
        MatchRefKind.WORK,
        tgt,
        "mf-v3",
        Map(
          "title_jaro_winkler" -> 0.95,
          "title_token_jaccard" -> 0.8,
          "year_difference" -> 1.0,
          "author_jaccard" -> 0.5,
          "shared_venue" -> 1.0
        ),
        Vector(
          SourceRef(SourceType.CROSSREF, "10.5555/synthetic.0001", Snapshot),
          SourceRef(SourceType.DBLP, "synthetic/LindqvistO24", Snapshot)
        )
      ),
      AdjudicationInput.WorkPair(
        WorkFeatureInput(
          src,
          "Learning Sparse Graph Embeddings for Link Prediction",
          Some(2024),
          Some("Synthetic Conference on Graph Learning"),
          None,
          None,
          None,
          None,
          Seq("Astrid Lindqvist", "Tomas Okafor")
        ),
        WorkFeatureInput(
          tgt,
          "Learning sparse graph embeddings",
          Some(2023),
          Some("Synthetic Conference on Graph Learning"),
          None,
          None,
          None,
          None,
          Seq("Astrid Lindqvist", "T. Okafor", "Mei Ito")
        )
      )
    )

  private val researcherSame: Pair =
    val (a, b) = ordered(mention("ZhangSynth21"), mention("ZhangSynth24"))
    Pair(
      "researcher: same name, shared coauthor and venue",
      PairEvidence(
        MatchEntityKind.RESEARCHER,
        MatchRefKind.MENTION,
        a,
        MatchRefKind.MENTION,
        b,
        "mf-v3",
        Map(
          "name_jaro_winkler" -> 0.95,
          "name_token_jaccard" -> 0.5,
          "family_name_equal" -> 1.0,
          "given_names_compatible" -> 1.0,
          "shared_coauthor_count" -> 1.0,
          "coauthor_jaccard" -> 0.1,
          "year_gap" -> 3.0
        ),
        Vector(
          SourceRef(SourceType.DBLP, "synthetic/ZhangSynth21", Snapshot),
          SourceRef(SourceType.DBLP, "synthetic/ZhangSynth24", Snapshot)
        )
      ),
      AdjudicationInput.ResearcherPair(
        ResearcherFeatureInput(
          a,
          "Wenjie Zhang",
          None,
          None,
          None,
          Seq("Synthetic Institute of Technology"),
          Seq("Wenjie Zhang", "Rafael Moreno"),
          Seq("Synthetic Workshop on Data Systems"),
          Seq(2021)
        ),
        ResearcherFeatureInput(
          b,
          "W. Zhang",
          None,
          None,
          None,
          Seq("Synthetic Institute of Technology"),
          Seq("W. Zhang", "Rafael Moreno", "Ines Duarte"),
          Seq("Synthetic Workshop on Data Systems"),
          Seq(2024)
        )
      )
    )

  private val researcherDifferent: Pair =
    val (a, b) = ordered(mention("GarciaSynth05"), mention("GarciaSynth19"))
    Pair(
      "researcher: same name, different field and years",
      PairEvidence(
        MatchEntityKind.RESEARCHER,
        MatchRefKind.MENTION,
        a,
        MatchRefKind.MENTION,
        b,
        "mf-v3",
        Map(
          "name_jaro_winkler" -> 0.97,
          "name_token_jaccard" -> 1.0,
          "family_name_equal" -> 1.0,
          "given_names_compatible" -> 1.0,
          "initials_equal" -> 1.0,
          "venue_jaccard" -> 0.0,
          "year_gap" -> 12.0
        ),
        Vector(
          SourceRef(SourceType.DBLP, "synthetic/GarciaSynth05", Snapshot),
          SourceRef(SourceType.DBLP, "synthetic/GarciaSynth19", Snapshot)
        )
      ),
      AdjudicationInput.ResearcherPair(
        ResearcherFeatureInput(
          a,
          "Maria Garcia",
          None,
          None,
          None,
          Seq("Synthetic Marine Biology Station"),
          Seq("Maria Garcia", "Jonas Berg"),
          Seq("Synthetic Journal of Coastal Ecology"),
          Seq(2005)
        ),
        ResearcherFeatureInput(
          b,
          "Maria Garcia",
          None,
          None,
          None,
          Seq("Synthetic Robotics Lab"),
          Seq("Maria Garcia", "Kenji Sato"),
          Seq("Synthetic Symposium on Robot Control"),
          Seq(2019)
        )
      )
    )

  val all: Vector[Pair] = Vector(work, researcherSame, researcherDifferent)
