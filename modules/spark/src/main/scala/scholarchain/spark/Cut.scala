package scholarchain.spark

import org.apache.spark.sql.DataFrame

/** A DataFrame cut from its lineage by an iterative loop, with the IDs of the RDDs that the cut
  * persisted in executor block storage.
  *
  * Why this exists: `Dataset.localCheckpoint` persists its RDD (memory and disk, in local mode
  * inside the driver JVM) and Spark frees those blocks only when the driver garbage-collects the
  * RDD object and the ContextCleaner runs (`spark.cleaner.periodicGC.interval`, 30 minutes by
  * default). A loop that local-checkpoints every iteration and never releases the previous one
  * keeps every iteration's table, so retained blocks grow with iterations times windows (the Phase
  * 6 step 4 inspection). Each loop therefore releases the previous iteration's cut once the next
  * one is materialized, and releases its loop-invariant cuts when it ends. A released cut must not
  * be read again: its blocks are gone and its lineage was truncated.
  */
final case class Cut(df: DataFrame, persistedRddIds: Set[Int]):

  /** Unpersists the RDDs this cut persisted (blocking, so the memory is free when it returns). */
  def release(): Unit =
    if persistedRddIds.nonEmpty then
      val live = df.sparkSession.sparkContext.getPersistentRDDs
      persistedRddIds.foreach(id => live.get(id).foreach(_.unpersist(blocking = true)))

  /** Releases this cut except the RDDs that `keep` also holds. */
  def releaseExcept(keep: Cut): Unit = Cut(df, persistedRddIds -- keep.persistedRddIds).release()

object Cut:

  /** Eager local checkpoint (executor block storage). */
  def local(df: DataFrame): Cut = track(df)(_.localCheckpoint(eager = true))

  /** The per-iteration cut of every iterative loop: an eager reliable checkpoint to the configured
    * checkpoint directory on every `checkpointInterval`-th iteration, a local checkpoint otherwise.
    */
  def step(df: DataFrame, iteration: Int, checkpointInterval: Int): Cut =
    if iteration % checkpointInterval == 0 then track(df)(_.checkpoint(eager = true))
    else local(df)

  /** Runs `f` and records which RDDs it added to the SparkContext's persistent set. The driver
    * plans one job at a time, so nothing else persists in between.
    */
  private def track(df: DataFrame)(f: DataFrame => DataFrame): Cut =
    val sc = df.sparkSession.sparkContext
    val before = sc.getPersistentRDDs.keySet.toSet
    val out = f(df)
    Cut(out, sc.getPersistentRDDs.keySet.toSet -- before)
