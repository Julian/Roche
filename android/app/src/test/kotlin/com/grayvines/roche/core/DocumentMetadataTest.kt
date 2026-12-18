package com.grayvines.roche.core

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DocumentMetadataTest {
    @Test
    fun `normalizeDoi and normalizeIsbn canonicalize valid inputs and reject junk`() {
        assertEquals(
            "10.1145/359545.359563",
            normalizeDoi("https://doi.org/10.1145/359545.359563."),
        )
        assertEquals(
            "10.4007/annals.2021.193.2.4",
            normalizeDoi("DOI: 10.4007/ANNALS.2021.193.2.4"),
        )
        assertNull(normalizeDoi("not-a-doi"))
        assertNull(normalizeDoi("10.1/short"))

        assertEquals("9780306406157", normalizeIsbn("ISBN-13: 978-0-306-40615-7"))
        assertEquals("0306406152", normalizeIsbn("0-306-40615-2"))
        assertEquals("080442957X", normalizeIsbn("0-8044-2957-x"))
        assertNull(normalizeIsbn("12345"))
    }

    @Test
    fun `extractDoiFromText and extractArxivIdFromText locate embedded identifiers`() {
        assertEquals(
            "10.48550/arxiv.2301.07041",
            extractDoiFromText(
                "Published version available at doi:10.48550/arXiv.2301.07041, 2023."
            ),
        )
        assertEquals(
            "2301.07041v2",
            extractArxivIdFromText("Preprint arXiv:2301.07041v2 [cs.DS] 18 Jan 2023"),
        )
        assertNull(extractArxivIdFromText("No identifiers on this page"))
    }

    @Test
    fun `parsePdfDate and parsePublicationDateStr parse pdf, iso, ymd, bare year, and natural dates`() {
        val pdfDate = parsePdfDate("D:20261020103249+11'00'")!!
        assertEquals(2026, pdfDate.releaseYear)
        assertEquals("2026-10-19T23:32:49Z", pdfDate.publishedAt)

        val iso = parsePublicationDateStr("2021-03-15")!!
        assertEquals(2021, iso.releaseYear)
        assertEquals("2021-03-15T12:00:00Z", iso.publishedAt)

        val natural = parsePublicationDateStr("October 20, 2026")!!
        assertEquals(2026, natural.releaseYear)
        assertEquals("2026-10-20T12:00:00Z", natural.publishedAt)

        val bareYear = parsePublicationDateStr("1999")!!
        assertEquals(1999, bareYear.releaseYear)
        assertNull(bareYear.publishedAt)

        assertNull(parsePublicationDateStr("not a date"))
    }

    @Test
    fun `parseCrossrefWorkJson extracts title, authors, publication date, doi, and clean abstract`() {
        val json =
            listOf(
                    """{"message":{""",
                    """"title":["Integer multiplication in time O(n log n)"],""",
                    """"author":[{"given":"David","family":"Harvey"},{"given":"Joris","family":"van der Hoeven"}],""",
                    """"published-print":{"date-parts":[[2021,3,1]]},""",
                    """"DOI":"10.4007/ANNALS.2021.193.2.4",""",
                    """"abstract":"<jats:p>We prove an <jats:italic>O(n log n)</jats:italic> bound.</jats:p>"""",
                    """}}""",
                )
                .joinToString("")
        val parsed = parseCrossrefWorkJson(json)!!
        assertEquals("Integer multiplication in time O(n log n)", parsed.title)
        assertEquals(listOf("David Harvey", "Joris van der Hoeven"), parsed.authors)
        assertEquals(2021, parsed.releaseYear)
        assertEquals("2021-03-01T12:00:00Z", parsed.publishedAt)
        assertEquals("10.4007/annals.2021.193.2.4", parsed.doi)
        assertEquals("We prove an O(n log n) bound.", parsed.summary)
    }

    @Test
    fun `extractMetadataFromPlainText and extractPdfMetadataFromBytes parse blank-Info LaTeX PDFs`() {
        val streamText =
            listOf(
                    "BT",
                    "/F1 17 Tf",
                    """100 720 Td (Integer multiplication in time O\(n log n\)) Tj""",
                    "/F1 12 Tf",
                    "0 -28 Td (David Harvey and Joris van der Hoeven) Tj",
                    "0 -20 Td (October 20, 2026) Tj",
                    "0 -28 Td (Abstract) Tj",
                    """0 -14 Td (We prove that n-bit integers can be multiplied in O\(n log n\) bit operations.) Tj""",
                    "ET",
                )
                .joinToString("\n")
        val pdfBytes = buildSyntheticFlatePdf(streamText)
        val discovered =
            extractPdfMetadataFromBytes(
                bytes = pdfBytes,
                sourceUrl = "https://web.maths.unsw.edu.au/~davidharvey/research/subnlogn.pdf",
            )
        assertEquals("Integer multiplication in time O(n log n)", discovered.title)
        assertEquals(listOf("David Harvey", "Joris van der Hoeven"), discovered.authors)
        assertEquals(2026, discovered.releaseYear)
        assertTrue(discovered.summary.orEmpty().contains("O(n log n)"))

        // Info + XMP extraction prefers XMP when both present and skips junk Info titles
        val xmpPacket =
            """<x:xmpmeta xmlns:x="adobe:ns:meta/"><dc:title><rdf:Alt><rdf:li>Notes on the Analytical Engine</rdf:li></rdf:Alt></dc:title><prism:doi>10.1000/analytical.1843</prism:doi></x:xmpmeta>"""
                .toByteArray(Charsets.UTF_8)
        val infoAndXmp =
            assembleValidPdf(
                objects =
                    listOf(
                        1 to
                            "<< /Type /Catalog /Pages 2 0 R /Metadata 6 0 R >>"
                                .toByteArray(Charsets.ISO_8859_1),
                        2 to
                            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>"
                                .toByteArray(Charsets.ISO_8859_1),
                        3 to
                            "<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>"
                                .toByteArray(Charsets.ISO_8859_1),
                        4 to streamObject("", ByteArray(0)),
                        5 to
                            "<< /Title (Untitled) /Author (Ada Lovelace) /CreationDate (D:20240501120000Z) >>"
                                .toByteArray(Charsets.ISO_8859_1),
                        6 to streamObject("/Type /Metadata /Subtype /XML", xmpPacket),
                    ),
                rootObj = 1,
                infoObj = 5,
            )
        val xmpMeta = extractPdfMetadataFromBytes(infoAndXmp)
        assertEquals("Notes on the Analytical Engine", xmpMeta.title)
        assertEquals(listOf("Ada Lovelace"), xmpMeta.authors)
        assertEquals(2024, xmpMeta.releaseYear)
        assertEquals("10.1000/analytical.1843", xmpMeta.doi)
    }

    @Test
    fun `extractPdfMetadataFromBytes decodes PDFDocEncoding titles, WinAnsi content, and scoped ToUnicode CMaps`() {
        // PDF /Info strings use ISO 32000-1 PDFDocEncoding: 0x92 = ™ (trademark), 0x84 = — (emdash)
        val pdfDocTitleDict =
            "<< /Title (Roche".toByteArray(Charsets.ISO_8859_1) +
                byteArrayOf(0x92.toByte(), 0x20.toByte(), 0x84.toByte()) +
                " Algorithms) >>".toByteArray(Charsets.ISO_8859_1)
        val pdfDocBytes =
            assembleValidPdf(
                objects =
                    listOf(
                        1 to "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(Charsets.ISO_8859_1),
                        2 to
                            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>"
                                .toByteArray(Charsets.ISO_8859_1),
                        3 to
                            "<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>"
                                .toByteArray(Charsets.ISO_8859_1),
                        4 to streamObject("", ByteArray(0)),
                        5 to pdfDocTitleDict,
                    ),
                rootObj = 1,
                infoObj = 5,
            )
        assertEquals("Roche™ — Algorithms", extractPdfMetadataFromBytes(pdfDocBytes).title)

        // Page content streams use WinAnsiEncoding (Windows-1252): 0x99 = ™, 0x97 = —
        val winAnsiContent =
            "BT /F1 17 Tf 72 720 Td (Roche".toByteArray(Charsets.ISO_8859_1) +
                byteArrayOf(0x99.toByte(), 0x20.toByte(), 0x97.toByte()) +
                " Algorithms) Tj ET".toByteArray(Charsets.ISO_8859_1)
        val winAnsiContentPdf =
            assembleValidPdf(
                objects =
                    listOf(
                        1 to "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(Charsets.ISO_8859_1),
                        2 to
                            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>"
                                .toByteArray(Charsets.ISO_8859_1),
                        3 to
                            "<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>"
                                .toByteArray(Charsets.ISO_8859_1),
                        4 to streamObject("", winAnsiContent),
                        5 to "<< /Title () >>".toByteArray(Charsets.ISO_8859_1),
                    ),
                rootObj = 1,
                infoObj = 5,
            )
        assertEquals("Roche™ — Algorithms", extractPdfMetadataFromBytes(winAnsiContentPdf).title)
        assertEquals("Alpha Omega", extractPdfMetadataFromBytes(buildScopedCmapPdf()).title)
        assertEquals("10.1002/%3C1661%3E3.0", encodeDoiUrlPath("10.1002/<1661>3.0"))
    }

    private fun buildScopedCmapPdf(): ByteArray {
        val cmapF1 =
            listOf(
                    "beginbfchar",
                    "<0001> <0041>",
                    "<0002> <006C>",
                    "<0003> <0070>",
                    "<0004> <0068>",
                    "<0005> <0061>",
                    "endbfchar",
                )
                .joinToString("\n")
                .toByteArray(Charsets.ISO_8859_1)
        val cmapF2 =
            listOf(
                    "beginbfchar",
                    "<0001> <004F>",
                    "<0002> <006D>",
                    "<0003> <0065>",
                    "<0004> <0067>",
                    "<0005> <0061>",
                    "endbfchar",
                )
                .joinToString("\n")
                .toByteArray(Charsets.ISO_8859_1)
        val stream =
            listOf(
                    "BT",
                    "/F1 16 Tf 72 720 Td <00010002000300040005> Tj",
                    "/F2 16 Tf 60 0 Td <00010002000300040005> Tj",
                    "ET",
                )
                .joinToString("\n")
                .toByteArray(Charsets.ISO_8859_1)
        return assembleValidPdf(
            objects =
                listOf(
                    1 to "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(Charsets.ISO_8859_1),
                    2 to
                        "<< /Type /Pages /Kids [5 0 R] /Count 1 >>"
                            .toByteArray(Charsets.ISO_8859_1),
                    3 to
                        "<< /Type /Font /Subtype /Type0 /BaseFont /AAA+One /ToUnicode 10 0 R >>"
                            .toByteArray(Charsets.ISO_8859_1),
                    4 to
                        "<< /Type /Font /Subtype /Type0 /BaseFont /BBB+Two /ToUnicode 11 0 R >>"
                            .toByteArray(Charsets.ISO_8859_1),
                    5 to
                        "<< /Type /Page /Parent 2 0 R /Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents 12 0 R >>"
                            .toByteArray(Charsets.ISO_8859_1),
                    10 to streamObject("", cmapF1),
                    11 to streamObject("", cmapF2),
                    12 to streamObject("", stream),
                ),
            rootObj = 1,
        )
    }

    @Test
    fun `mergeEntryMetadataJson always retains lexicographical max edited_hlc`() {
        val olderHlc = HlcTimestamp.create(1_780_000_000_000L, 1, "a").encode()
        val newerHlc = HlcTimestamp.create(1_780_000_060_000L, 1, "b").encode()
        val existing = stampEntryEditedHlc("""{"foo":"old"}""", newerHlc)
        val incoming = stampEntryEditedHlc("""{"foo":"new"}""", olderHlc)

        assertTrue(isEntryUserEdited(existing))
        assertFalse(isEntryUserEdited("{}"))

        // Even when incoming HLC is treated as newer for generic keys, edited_hlc keeps the max.
        val incomingObj = parseMetadataJsonObject(incoming)
        val merged = mergeEntryMetadataJson(existing, incomingObj, incomingWins = true)
        assertEquals(newerHlc, extractEntryEditedHlc(merged))
    }

    private fun buildSyntheticFlatePdf(contentStream: String): ByteArray {
        val raw = contentStream.toByteArray(Charsets.ISO_8859_1)
        val deflater = Deflater()
        deflater.setInput(raw)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) out.write(buf, 0, n)
        }
        deflater.end()
        val compressed = out.toByteArray()

        return assembleValidPdf(
            objects =
                listOf(
                    1 to "<< /Type /Catalog /Pages 2 0 R >>".toByteArray(Charsets.ISO_8859_1),
                    2 to
                        "<< /Type /Pages /Kids [3 0 R] /Count 1 >>"
                            .toByteArray(Charsets.ISO_8859_1),
                    3 to
                        "<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>"
                            .toByteArray(Charsets.ISO_8859_1),
                    4 to streamObject("/Filter /FlateDecode", compressed),
                    5 to
                        "<< /Title () /Author () /Producer (pdfTeX-1.40.25) /CreationDate (D:20261020103249+11'00') >>"
                            .toByteArray(Charsets.ISO_8859_1),
                ),
            rootObj = 1,
            infoObj = 5,
        )
    }

    private fun assembleValidPdf(
        objects: List<Pair<Int, ByteArray>>,
        rootObj: Int,
        infoObj: Int? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.5\n".toByteArray(Charsets.ISO_8859_1))
        val offsets = mutableMapOf<Int, Int>()
        for ((num, body) in objects) {
            offsets[num] = out.size()
            out.write("$num 0 obj\n".toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.write("\nendobj\n".toByteArray(Charsets.ISO_8859_1))
        }
        val size = (objects.maxOfOrNull { it.first } ?: 0) + 1
        val xrefPos = out.size()
        val xref =
            StringBuilder().apply {
                appendLine("xref")
                appendLine("0 $size")
                appendLine("0000000000 65535 f ")
            }
        for (objNum in 1 until size) {
            val off = offsets[objNum]
            if (off != null) {
                xref.append(off.toString().padStart(10, '0')).append(" 00000 n \n")
            } else {
                xref.append("0000000000 65535 f \n")
            }
        }
        val infoRef = if (infoObj != null) " /Info $infoObj 0 R" else ""
        xref.appendLine("trailer")
        xref.appendLine("<< /Size $size /Root $rootObj 0 R$infoRef >>")
        xref.appendLine("startxref")
        xref.appendLine(xrefPos)
        xref.appendLine("%%EOF")
        out.write(xref.toString().toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }

    private fun streamObject(extraDict: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val suffix = if (extraDict.isEmpty()) "" else " $extraDict"
        out.write("<< /Length ${data.size}$suffix >>\nstream\n".toByteArray(Charsets.ISO_8859_1))
        out.write(data)
        out.write("\nendstream".toByteArray(Charsets.ISO_8859_1))
        return out.toByteArray()
    }
}
