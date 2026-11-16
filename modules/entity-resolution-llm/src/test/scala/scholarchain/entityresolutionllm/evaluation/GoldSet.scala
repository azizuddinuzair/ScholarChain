package scholarchain.entityresolutionllm.evaluation

import java.util.Locale

import scholarchain.core.ids.StableHash
import scholarchain.entityresolution.scoring.CandidatePairId
import scholarchain.entityresolutionllm.io.Csv

/** A human gold label (gold-label rule in `CLAUDE.md`; test code only). */
enum GoldLabel:
  case MATCH, NON_MATCH, UNSURE

final case class GoldRow(pairId: String, label: GoldLabel, notes: String)

/** Reading of the human-owned CSV files of the evaluation (test code only). */
object EvalCsv:

  /** The physical lines of a CSV text: a leading BOM removed, `\r\n` or `\n` line ends, the final
    * empty line dropped. A line with an unbalanced quote is refused (no record spans lines).
    */
  def rows(text: String): Either[String, Vector[Vector[String]]] =
    val lines = text.stripPrefix("﻿").split("\n", -1).toVector.map(_.stripSuffix("\r"))
    val body = if lines.lastOption.contains("") then lines.init else lines
    body.zipWithIndex.find((l, _) => l.count(_ == '"') % 2 != 0) match
      case Some((_, i)) => Left(s"line ${i + 1} has an unbalanced quote")
      case None         => Right(body.map(Csv.parseRow))

  /** Rows as maps from header name to cell. */
  def records(text: String): Either[String, Vector[Map[String, String]]] =
    rows(text).flatMap { rs =>
      rs.headOption.toRight("empty file").flatMap { h =>
        val bad = rs.zipWithIndex.drop(1).find(_._1.size != h.size)
        bad match
          case Some((r, i)) => Left(s"line ${i + 1} has ${r.size} cells, the header ${h.size}")
          case None         => Right(rs.drop(1).map(r => h.zip(r).toMap))
      }
    }

/** Validation of `evaluation/entity-resolution/gold-labels.csv` (work order step 1). */
object GoldSet:

  val Header: Vector[String] = Vector("candidate_pair_id", "label", "notes")

  /** The label of a raw cell: `match`, `non_match`, or `unsure`, case-insensitive, trimmed. */
  def label(raw: String): Option[GoldLabel] =
    raw.trim.toLowerCase(Locale.ROOT) match
      case "match"     => Some(GoldLabel.MATCH)
      case "non_match" => Some(GoldLabel.NON_MATCH)
      case "unsure"    => Some(GoldLabel.UNSURE)
      case _           => None

  /** The gold rows, or every problem found, each naming its data row (1-based) and cells. */
  def validate(
      text: String,
      queueIds: Set[String],
      expectedRows: Int
  ): Either[Vector[String], Vector[GoldRow]] =
    EvalCsv.rows(text) match
      case Left(e)   => Left(Vector(e))
      case Right(rs) =>
        val errors = Vector.newBuilder[String]
        val header = rs.headOption.getOrElse(Vector.empty)
        if header.map(_.trim) != Header then
          errors += s"header is ${header.mkString(",")}, expected ${Header.mkString(",")}"
        val data = rs.drop(1)
        if data.size != expectedRows then
          errors += s"${data.size} data rows, expected $expectedRows"
        val seen = scala.collection.mutable.Map.empty[String, Int]
        val good = Vector.newBuilder[GoldRow]
        data.zipWithIndex.foreach { (r, i) =>
          val n = i + 1
          if r.size != Header.size then
            errors += s"row $n: ${r.size} cells, expected ${Header.size}: ${r.mkString(",")}"
          else
            val id = r(0).trim
            val rowErrors = Vector(
              Option.when(!CandidatePairId.isValid(id))(
                s"row $n: '$id' is not a candidate pair ID"
              ),
              seen.get(id).map(first => s"row $n: $id duplicates row $first"),
              Option.when(!queueIds.contains(id))(s"row $n: $id is not in review-queue.csv"),
              Option.when(label(r(1)).isEmpty)(
                s"row $n: label '${r(1)}' is not match/non_match/unsure"
              )
            ).flatten
            seen.getOrElseUpdate(id, n)
            errors ++= rowErrors
            if rowErrors.isEmpty then good += GoldRow(id, label(r(1)).get, r(2))
        }
        val es = errors.result()
        if es.nonEmpty then Left(es) else Right(good.result())

/** The deterministic dev/test split (work order step 3; gold-label rule: a stable hash of the
  * candidate-pair ID).
  */
object Split:

  val Seed = "20261116"

  val Method: String =
    "Within each entity_kind (stratum), pairs are ordered by h = lower-case hex SHA-256 of the " +
      "UTF-8 bytes of \"<seed>:<candidate_pair_id>\" (ties by candidate_pair_id); the first " +
      "floor(n/2) pairs of the stratum are dev, the rest test."

  val Header: Vector[String] =
    Vector("candidate_pair_id", "entity_kind", "sha256", "rank_in_kind", "split")

  final case class Assignment(
      pairId: String,
      entityKind: String,
      hash: String,
      rank: Int,
      split: String
  )

  def hash(seed: String, pairId: String): String = StableHash.plainSha256(s"$seed:$pairId")

  /** Assignments of `(pairId, entityKind)` pairs, ordered by entity kind and rank. */
  def assign(seed: String, pairs: Seq[(String, String)]): Vector[Assignment] =
    pairs.distinct
      .groupBy(_._2)
      .toVector
      .sortBy(_._1)
      .flatMap { (kind, members) =>
        val ordered = members.map((id, _) => (hash(seed, id), id)).sorted
        val dev = ordered.size / 2
        ordered.zipWithIndex.map { case ((h, id), i) =>
          Assignment(id, kind, h, i, if i < dev then "dev" else "test")
        }
      }
      .toVector

  def render(as: Seq[Assignment]): String =
    (Csv.row(Header) +: as.map(a =>
      Csv.row(Vector(a.pairId, a.entityKind, a.hash, a.rank.toString, a.split))
    )).mkString("", "\n", "\n")

  /** Reads a rendered split file back. */
  def parse(text: String): Either[String, Vector[Assignment]] =
    EvalCsv.rows(text).flatMap { rs =>
      if rs.headOption.contains(Header) then
        val bad = rs
          .drop(1)
          .find(r =>
            r.size != Header.size || r(3).toIntOption.isEmpty || !Set("dev", "test").contains(r(4))
          )
        bad match
          case Some(r) => Left(s"bad split row: ${r.mkString(",")}")
          case None    =>
            Right(rs.drop(1).map(r => Assignment(r(0), r(1), r(2), r(3).toInt, r(4))))
      else Left("split file header differs")
    }
