package scholarchain.core.validation

/** A contract violation found by validation or wire decoding. `message` is human-readable. */
enum ValidationError:
  case MissingProvenance(recordType: String)
  case MissingSchemaVersion(recordType: String)
  case UnsupportedSchemaVersion(recordType: String, found: String, supported: Set[String])
  case SchemaVersionMismatch(recordType: String, recordVersion: String, provenanceVersion: String)
  case ConfidenceOutOfRange(field: String, value: Double)
  case MalformedStableId(field: String, value: String, expected: String)
  case StableIdMismatch(field: String, found: String, expected: String)
  case NonCanonicalPairOrder(field: String, first: String, second: String)
  case SelfPair(field: String, id: String)
  case InvalidTimeWindow(field: String, startYear: Int, endYear: Int)
  case BlankField(field: String)
  case InvalidField(field: String, reason: String)
  case MalformedJson(recordType: String, reason: String)

  def message: String = this match
    case MissingProvenance(t)                          => s"$t: provenance is missing"
    case MissingSchemaVersion(t)                       => s"$t: schemaVersion is missing"
    case UnsupportedSchemaVersion(t, found, supported) =>
      s"$t: unsupported schemaVersion '$found' (supported: ${supported.toVector.sorted.mkString(", ")})"
    case SchemaVersionMismatch(t, r, p) =>
      s"$t: provenance.schemaVersion '$p' does not match record schemaVersion '$r'"
    case ConfidenceOutOfRange(f, v)           => s"$f: confidence $v is outside [0, 1]"
    case MalformedStableId(f, v, e)           => s"$f: '$v' is not a well-formed $e"
    case StableIdMismatch(f, found, expected) =>
      s"$f: '$found' does not match the stable ID computed from the record ('$expected')"
    case NonCanonicalPairOrder(f, a, b) =>
      s"$f: pair ('$a', '$b') is not in canonical order (first must be lexicographically smaller)"
    case SelfPair(f, id)            => s"$f: self-pair ('$id', '$id') is not allowed"
    case InvalidTimeWindow(f, s, e) => s"$f: start year $s is after end year $e"
    case BlankField(f)              => s"$f: must not be blank"
    case InvalidField(f, r)         => s"$f: $r"
    case MalformedJson(t, r)        => s"$t: malformed JSON: $r"
