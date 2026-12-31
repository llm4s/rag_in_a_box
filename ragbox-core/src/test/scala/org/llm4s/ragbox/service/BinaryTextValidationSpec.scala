package org.llm4s.ragbox.service

import org.llm4s.rag.loader.{DirectoryLoader, LoadResult}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.Files

class BinaryTextValidationSpec extends AnyFlatSpec with Matchers {

  private val binaryBytes: Array[Byte] =
    Array[Byte](0x01, 0x02, 0x00, 0x03, 0x04, 0x00, 0x05, 0x7f, 0x0b, 0x0c, 0x00, 0x10, 0x20, 0x41, 0x42, 0x00, 0x43, 0x44)

  private val utf8Unicode: Array[Byte] =
    "Hello, café! 日本語 — naïve résumé 🚀\n".getBytes(StandardCharsets.UTF_8)

  private val utf16LeBom: Array[Byte] =
    Array[Byte](0xff.toByte, 0xfe.toByte) ++ "Hello UTF-16LE café".getBytes(StandardCharsets.UTF_16LE)

  private val utf16BeBom: Array[Byte] =
    Array[Byte](0xfe.toByte, 0xff.toByte) ++ "Hello UTF-16BE café".getBytes(StandardCharsets.UTF_16BE)

  private val pngHeader: Array[Byte] =
    Array(0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 13).map(_.toByte)

  "DocumentIngestion.extractDocumentText" should "reject unrecognized binary bytes named sample.txt" in {
    val result = DocumentIngestion.extractDocumentText(binaryBytes, "sample.txt")

    result shouldBe Left(InvalidRequestError("'sample.txt' appears to contain binary data, not plain text"))
  }

  it should "reject binary bytes uploaded as .md, .csv, or .json" in {
    for (filename <- Seq("sample.md", "sample.csv", "sample.json")) {
      withClue(s"$filename: ") {
        DocumentIngestion.extractDocumentText(binaryBytes, filename) shouldBe Left(
          InvalidRequestError(s"'$filename' appears to contain binary data, not plain text")
        )
      }
    }
  }

  it should "accept extracted text with a single U+0000 character" in {
    val textWithOneNul = "Hello \u0000 world from a PDF font glyph"
    DocumentIngestion.isBinaryText(textWithOneNul) shouldBe false

    val result = DocumentIngestion.extractDocumentText(textWithOneNul.getBytes(StandardCharsets.UTF_8), "glyph.txt")
    result.map(_._1) shouldBe Right(textWithOneNul)
  }

  it should "still reject a PNG disguised as sample.txt" in {
    val result = DocumentIngestion.extractDocumentText(pngHeader, "sample.txt")

    result.left.toOption.get.message should include("image/png")
  }

  it should "accept valid UTF-8 text with non-ASCII Unicode characters" in {
    val result = DocumentIngestion.extractDocumentText(utf8Unicode, "unicode.txt")

    result.map(_._1.trim) shouldBe Right("Hello, café! 日本語 — naïve résumé 🚀")
    result.map(_._2.get("format")) shouldBe Right(Some("text/plain"))
  }

  it should "accept UTF-16LE and UTF-16BE text with a BOM" in {
    DocumentIngestion.extractDocumentText(utf16LeBom, "utf16le.txt").map(_._1.trim) shouldBe Right("Hello UTF-16LE café")
    DocumentIngestion.extractDocumentText(utf16BeBom, "utf16be.txt").map(_._1.trim) shouldBe Right("Hello UTF-16BE café")
  }

  "DocumentIngestion.isBinaryText" should "use a strict greater-than-10% U+0000 threshold" in {
    DocumentIngestion.isBinaryText("") shouldBe false
    DocumentIngestion.isBinaryText("a" * 9 + "\u0000") shouldBe false
    DocumentIngestion.isBinaryText("a" * 8 + "\u0000") shouldBe true
  }

  it should "flag NUL-containing binary text loaded by DirectoryLoader while keeping valid UTF-8 and UTF-16" in {
    val dir = Files.createTempDirectory("ragbox-bin-check")
    try {
      Files.write(dir.resolve("sample.txt"), binaryBytes)
      Files.write(dir.resolve("utf8.txt"), utf8Unicode)
      Files.write(dir.resolve("utf16le.txt"), utf16LeBom)
      val loader = DirectoryLoader(dir, Set("txt"), recursive = false)
      try {
        val byName = loader.load().toList.collect { case LoadResult.Success(doc) =>
          java.nio.file.Path.of(doc.id).getFileName.toString -> DocumentIngestion.isBinaryText(doc.content)
        }.toMap

        byName shouldBe Map(
          "sample.txt" -> true,
          "utf8.txt" -> false,
          "utf16le.txt" -> false
        )
      } finally loader.close()
    } finally {
      Files.list(dir).forEach(Files.deleteIfExists)
      Files.deleteIfExists(dir)
    }
  }
}
