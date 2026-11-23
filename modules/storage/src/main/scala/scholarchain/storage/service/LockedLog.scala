package scholarchain.storage.service

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardOpenOption}
import java.util.concurrent.ConcurrentHashMap

/** An append-only JSON-lines file shared by several processes (the local service stores and the
  * shared local job queue, Phase 10). Every operation runs under an exclusive lock: a JVM-wide
  * monitor per file (so two instances in one JVM never overlap) and an OS file lock (so the
  * query-api and job-worker processes never overlap). Inside the lock the instance first applies
  * every line other writers appended since its last operation, then runs the operation, whose
  * appended lines are applied and flushed to disk before the lock is released.
  *
  * Lines are never rewritten, truncated, or deleted. A torn last line (a writer died mid-append) is
  * refused when read, never silently skipped.
  *
  * @param apply
  *   applies one line to the caller's in-memory state; Left refuses the file as corrupt.
  */
final class LockedLog(val path: Path, apply: String => Either[String, Unit]) extends AutoCloseable:
  private val file = path.toAbsolutePath.normalize
  private val monitor = LockedLog.monitorOf(file)
  private var channel: FileChannel = null
  private var offset = 0L

  private def open(): FileChannel =
    if channel == null then
      Option(file.getParent).foreach(Files.createDirectories(_))
      channel = FileChannel.open(
        file,
        StandardOpenOption.CREATE,
        StandardOpenOption.READ,
        StandardOpenOption.WRITE
      )
    channel

  private def catchUp(ch: FileChannel): Unit =
    val size = ch.size()
    if size > offset then
      val len = size - offset
      if len > Int.MaxValue then throw IOException(s"$file: too much unread data")
      val buf = ByteBuffer.allocate(len.toInt)
      var read = 0
      while read < len do
        val n = ch.read(buf, offset + read)
        if n < 0 then throw IOException(s"$file: unexpected end of file")
        read += n
      val text = String(buf.array(), StandardCharsets.UTF_8)
      if !text.endsWith("\n") then throw IOException(s"$file: torn last line (incomplete write)")
      text.split("\n", -1).dropRight(1).foreach { line =>
        apply(line).left.foreach(e => throw IOException(s"$file: unreadable line: $e"))
      }
      offset = size

  /** Runs `op` under the lock after catching up. `op` appends lines through the function it gets;
    * each appended line is applied to the in-memory state immediately, and all are forced to disk
    * before the lock is released. Throws IOException on an unreadable file.
    */
  def locked[A](op: (String => Unit) => A): A = monitor.synchronized {
    synchronized {
      val ch = open()
      val lock = ch.lock()
      try
        catchUp(ch)
        var wrote = false
        val append: String => Unit = line =>
          require(!line.contains('\n') && !line.contains('\r'), "a log line has no line break")
          val bytes = (line + "\n").getBytes(StandardCharsets.UTF_8)
          val buf = ByteBuffer.wrap(bytes)
          var pos = ch.size()
          while buf.hasRemaining do pos += ch.write(buf, pos)
          offset = pos
          wrote = true
          // Written first, applied second: a failed write leaves the in-memory state unchanged.
          apply(line).left.foreach(e => throw IllegalStateException(s"own line refused: $e"))
        val result = op(append)
        if wrote then ch.force(false)
        result
      finally lock.release()
    }
  }

  /** Catches up with other writers without appending. */
  def refresh(): Unit = locked(_ => ())

  def close(): Unit = monitor.synchronized {
    synchronized {
      if channel != null then
        channel.close()
        channel = null
    }
  }

object LockedLog:
  private val monitors = ConcurrentHashMap[Path, Object]()

  private def monitorOf(p: Path): Object = monitors.computeIfAbsent(p, _ => Object())
