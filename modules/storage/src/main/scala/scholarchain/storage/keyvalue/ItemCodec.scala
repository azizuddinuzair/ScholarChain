package scholarchain.storage.keyvalue

import scholarchain.core.storage.*
import scholarchain.core.validation.ValidationError

/** How one item type of dynamodb-items-v1 is encoded, decoded, keyed, and written.
  *
  * @param volatileAttributes
  *   attributes that record when an item was written (never part of a key or of the content). Two
  *   items that differ only in these hold the same content: a reload that differs only in them
  *   reports Unchanged and writes nothing.
  */
final case class ItemCodec[A](
    table: DynamoTable,
    encode: A => Either[Vector[ValidationError], Item],
    decode: Item => Either[Vector[ValidationError], A],
    condition: A => PutCondition,
    volatileAttributes: Set[String]
):
  def sameContent(a: Item, b: Item): Boolean =
    a.removedAll(volatileAttributes) == b.removedAll(volatileAttributes)

  /** A SHA-256 of the content (volatile attributes removed), for duplicate detection in one load.
    */
  def contentDigest(item: Item): String =
    scholarchain.storage.Digests.sha256Hex(
      DynamoContract.itemLine(item.removedAll(volatileAttributes))
    )

/** The codecs of the five tables, built from the core contracts (encode and decode both validate).
  */
object ItemCodecs:
  private val RecordedAt = Set("recordedAt")

  val runLedger: ItemCodec[RunLedgerItem] =
    ItemCodec(
      RunLedgerItem.Table,
      RunLedgerItem.encode,
      RunLedgerItem.fromItem,
      _.putCondition,
      RecordedAt
    )

  val entityLinkCache: ItemCodec[EntityLinkCacheItem] =
    ItemCodec(
      EntityLinkCacheItem.Table,
      EntityLinkCacheItem.encode,
      EntityLinkCacheItem.fromItem,
      _.putCondition,
      Set.empty
    )

  val querySession: ItemCodec[QuerySessionItem] =
    ItemCodec(
      QuerySessionItem.Table,
      QuerySessionItem.encode,
      QuerySessionItem.fromItem,
      _.putCondition,
      Set.empty
    )

  val evidenceBundle: ItemCodec[EvidenceBundleItem] =
    ItemCodec(
      EvidenceBundleItem.Table,
      EvidenceBundleItem.encode,
      EvidenceBundleItem.fromItem,
      _.putCondition,
      RecordedAt
    )

  val artifactRegistry: ItemCodec[ArtifactRegistryItem] =
    ItemCodec(
      ArtifactRegistryItem.Table,
      ArtifactRegistryItem.encode,
      ArtifactRegistryItem.fromItem,
      _.putCondition,
      Set.empty
    )
