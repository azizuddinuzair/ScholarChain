package scholarchain.entityresolutionllm.io

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import scholarchain.entityresolutionllm.LlmTestSupport.*

class HadoopSnappyTextSuite extends munit.FunSuite:

  private def bytes(xs: Int*): Array[Byte] = xs.map(_.toByte).toArray

  test("raw snappy: literal plus 1-byte-offset and 2-byte-offset copies") {
    // "abcdabcdabcd": literal "abcd", copy length 8 offset 4 (tag type 1).
    val t1 = bytes(12, 3 << 2, 'a', 'b', 'c', 'd', ((8 - 4) << 2) | 1, 4)
    assertEquals(
      new String(HadoopSnappyText.decompressRaw(t1), StandardCharsets.US_ASCII),
      "abcdabcdabcd"
    )
    // "xyxyxy": literal "xy", copy length 4 offset 2 (tag type 2, 2-byte offset).
    val t2 = bytes(6, 1 << 2, 'x', 'y', ((4 - 1) << 2) | 2, 2, 0)
    assertEquals(
      new String(HadoopSnappyText.decompressRaw(t2), StandardCharsets.US_ASCII),
      "xyxyxy"
    )
    // 61-byte literal with the one-extra-byte length form (tag 60).
    val data = Array.tabulate[Byte](61)(i => ('a' + i % 26).toByte)
    val t3 = bytes(61, 60 << 2, 60) ++ data
    assertEquals(HadoopSnappyText.decompressRaw(t3).toVector, data.toVector)
  }

  test("raw snappy: corrupt inputs are refused, never shortened") {
    intercept[HadoopSnappyText.CorruptInput](HadoopSnappyText.decompressRaw(bytes(5, 0, 'a')))
    intercept[HadoopSnappyText.CorruptInput](
      HadoopSnappyText.decompressRaw(bytes(8, 0, 'a', ((8 - 4) << 2) | 1, 9))
    )
    intercept[HadoopSnappyText.CorruptInput](HadoopSnappyText.decompressRaw(bytes(3, 2 << 2, 'a')))
  }

  test("hadoop block stream: lines spanning blocks and chunks are read in order") {
    val lines = (1 to 200).map(i => s"""{"n":$i,"text":"line $i ü"}""")
    val dir = Files.createTempDirectory("snappy")
    writePart(dir, "part-r-00001.snappy", lines.drop(100))
    writePart(dir, "part-r-00000.snappy", lines.take(100))
    Files.writeString(dir.resolve(".part-r-00000.snappy.crc"), "x")
    Files.writeString(dir.resolve("_SUCCESS"), "")
    assertEquals(HadoopSnappyText.allLines(dir).toVector, lines.toVector)
  }

  test("hadoop block stream: truncation is an error") {
    val full = hadoopSnappy("a\nb\n")
    val dir = Files.createTempDirectory("snappy-trunc")
    Files.write(dir.resolve("part-r-00000.snappy"), full.dropRight(1))
    intercept[HadoopSnappyText.CorruptInput](HadoopSnappyText.allLines(dir).toVector)
    Files.write(dir.resolve("part-r-00000.snappy"), hadoopSnappy("a\nb"))
    intercept[HadoopSnappyText.CorruptInput](HadoopSnappyText.allLines(dir).toVector)
    val empty = Files.createTempDirectory("snappy-empty")
    intercept[HadoopSnappyText.CorruptInput](HadoopSnappyText.partFiles(empty))
  }

  test("blocks: one block per Hadoop block header") {
    val s =
      HadoopSnappyText.blocks(new ByteArrayInputStream(hadoopSnappy("x" * 2500, 1000))).toVector
    assertEquals(s.map(_.length), Vector(1000, 1000, 500))
  }
