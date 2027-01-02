package com.grayvines.roche.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal const val TEST_EPUB_TITLE = "Systems Reading Handbook"
internal const val TEST_EPUB_CREATOR = "Ada Lovelace"
internal const val TEST_EPUB_SUMMARY = "A compact guide to offline reading engines."
internal const val TEST_EPUB_ISBN_RAW = "urn:isbn:978-0-14-312755-0"
internal const val TEST_EPUB_ISBN_NORMALIZED = "9780143127550"
internal const val TEST_EPUB_RELEASE_YEAR = 2025
internal const val TEST_EPUB_COVER_ARCHIVE_PATH = "OEBPS/cover.png"
internal const val TEST_EPUB_DIAGRAM_ARCHIVE_PATH = "OEBPS/diagram.png"
internal const val TEST_EPUB_DIAGRAM_ASSET_URL = "epub-asset://OEBPS/diagram.png"
internal const val TEST_EPUB_SVG_ARCHIVE_PATH = "OEBPS/vector.svg"
internal const val TEST_EPUB_SPOOFED_PNG_ARCHIVE_PATH = "OEBPS/spoofed.png"
internal const val TEST_EPUB_SEARCH_TERM_CH1 = "Nebula"
internal const val TEST_EPUB_SEARCH_TERM_CH2 = "Deterministic"
internal const val TEST_EPUB_LINK_TO_CH2_HREF = "#epub-spine-1--prose-sec-2"

private const val ENTRY_MIMETYPE = "mimetype"
private const val ENTRY_CONTAINER = "META-INF/container.xml"
private const val ENTRY_ENCRYPTION = "META-INF/encryption.xml"
private const val ENTRY_OPF = "OEBPS/content.opf"
private const val ENTRY_NAV = "OEBPS/nav.xhtml"
private const val ENTRY_CH1 = "OEBPS/ch1.xhtml"
private const val ENTRY_CH2 = "OEBPS/ch2.xhtml"
private const val ENTRY_COLOPHON = "OEBPS/colophon.xhtml"
private const val MIMETYPE_VALUE = "application/epub+zip"
private const val PNG_BIT_DEPTH = 8
private const val PNG_COLOR_TYPE_RGB = 2
private const val DEFLATE_BUFFER_SIZE = 128
private const val COVER_RED = 0x22
private const val COVER_GREEN = 0x55
private const val COVER_BLUE = 0x88
private const val DIAGRAM_RED = 0xAA
private const val DIAGRAM_GREEN = 0x33
private const val DIAGRAM_BLUE = 0x44

private val PNG_SIGNATURE: ByteArray =
    byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

internal val TEST_EPUB_COVER_PNG_BYTES: ByteArray =
    buildMinimalOneByOnePng(COVER_RED, COVER_GREEN, COVER_BLUE)

internal val TEST_EPUB_DIAGRAM_PNG_BYTES: ByteArray =
    buildMinimalOneByOnePng(DIAGRAM_RED, DIAGRAM_GREEN, DIAGRAM_BLUE)

internal val TEST_MINIMAL_PDF_BYTES: ByteArray =
    listOf("%PDF-1.7", "1 0 obj", "<< /Type /Catalog >>", "endobj", "%%EOF")
        .joinToString("\n")
        .toByteArray(Charsets.UTF_8)

private const val CONTAINER_XML =
    """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles>
    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
  </rootfiles>
</container>"""

private const val NAV_XHTML =
    """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<body>
  <nav epub:type="toc">
    <ol>
      <li>
        <a href="ch1.xhtml">Chapter 1: Foundations</a>
        <ol>
          <li><a href="ch1.xhtml#sec-intro">Introduction</a></li>
        </ol>
      </li>
      <li>
        <a href="ch2.xhtml">Chapter 2: Architecture</a>
        <ol>
          <li><a href="ch2.xhtml#sec-2">Storage Engine</a></li>
        </ol>
      </li>
      <li><a href="colophon.xhtml">Colophon</a></li>
    </ol>
  </nav>
</body>
</html>"""

private const val CH1_XHTML =
    """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Chapter 1: Foundations</title></head>
<body>
  <h1 id="sec-intro">Chapter 1: Foundations</h1>
  <p>Nebula synchronization keeps reading progress consistent across devices.</p>
  <img src="diagram.png" alt="Architecture diagram"/>
  <p>Continue to <a href="ch2.xhtml#sec-2">Storage Engine</a> for details.</p>
</body>
</html>"""

private const val CH2_XHTML =
    """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Chapter 2: Architecture</title></head>
<body>
  <h1 id="sec-2">Storage Engine</h1>
  <p>Deterministic checksums prevent duplicate book imports across offline libraries.</p>
</body>
</html>"""

private const val COLOPHON_XHTML =
    """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml">
<head><title>Colophon</title></head>
<body>
  <h1>Colophon</h1>
  <p>Typeset for Roche test verification.</p>
</body>
</html>"""

private const val DRM_ENCRYPTION_XML =
    """<?xml version="1.0" encoding="UTF-8"?>
<encryption xmlns="urn:oasis:names:tc:opendocument:xmlns:container"
            xmlns:enc="http://www.w3.org/2001/04/xmlenc#">
  <enc:EncryptedData>
    <enc:EncryptionMethod Algorithm="http://www.w3.org/2001/04/xmlenc#aes128-cbc"/>
    <enc:CipherData>
      <enc:CipherReference URI="OEBPS/ch1.xhtml"/>
    </enc:CipherData>
  </enc:EncryptedData>
</encryption>"""

private const val BAD_SVG_PAYLOAD =
    """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>"""

private const val SPOOFED_HTML_PAYLOAD = "<!DOCTYPE html><html><body>not a png</body></html>"

internal fun buildMinimalTestEpubBytes(
    title: String = TEST_EPUB_TITLE,
    includeMaliciousAssets: Boolean = false,
): ByteArray {
    val entries = buildBaseEpubEntries(title, includeMaliciousAssets)
    return buildZipArchive(entries)
}

internal fun writeMinimalTestEpub(
    targetFile: File,
    title: String = TEST_EPUB_TITLE,
    includeMaliciousAssets: Boolean = false,
): File {
    targetFile.parentFile?.mkdirs()
    targetFile.writeBytes(buildMinimalTestEpubBytes(title, includeMaliciousAssets))
    return targetFile
}

internal fun buildEncryptedDrmTestEpubBytes(title: String = TEST_EPUB_TITLE): ByteArray {
    val entries =
        buildBaseEpubEntries(title, includeMaliciousAssets = false) +
            (ENTRY_ENCRYPTION to DRM_ENCRYPTION_XML.toByteArray(Charsets.UTF_8))
    return buildZipArchive(entries)
}

internal fun writeEncryptedDrmTestEpub(
    targetFile: File,
    title: String = TEST_EPUB_TITLE,
): File {
    targetFile.parentFile?.mkdirs()
    targetFile.writeBytes(buildEncryptedDrmTestEpubBytes(title))
    return targetFile
}

internal fun buildCorruptNonEpubZipBytes(): ByteArray =
    buildZipArchive(listOf("readme.txt" to "Not an EPUB archive".toByteArray(Charsets.UTF_8)))

internal fun writeCorruptNonEpubZip(targetFile: File): File {
    targetFile.parentFile?.mkdirs()
    targetFile.writeBytes(buildCorruptNonEpubZipBytes())
    return targetFile
}

private fun buildBaseEpubEntries(
    title: String,
    includeMaliciousAssets: Boolean,
): List<Pair<String, ByteArray>> {
    val opfXml = buildContentOpf(title, includeMaliciousAssets)
    val base =
        mutableListOf(
            ENTRY_MIMETYPE to MIMETYPE_VALUE.toByteArray(Charsets.US_ASCII),
            ENTRY_CONTAINER to CONTAINER_XML.toByteArray(Charsets.UTF_8),
            ENTRY_OPF to opfXml.toByteArray(Charsets.UTF_8),
            ENTRY_NAV to NAV_XHTML.toByteArray(Charsets.UTF_8),
            ENTRY_CH1 to CH1_XHTML.toByteArray(Charsets.UTF_8),
            ENTRY_CH2 to CH2_XHTML.toByteArray(Charsets.UTF_8),
            ENTRY_COLOPHON to COLOPHON_XHTML.toByteArray(Charsets.UTF_8),
            TEST_EPUB_COVER_ARCHIVE_PATH to TEST_EPUB_COVER_PNG_BYTES,
            TEST_EPUB_DIAGRAM_ARCHIVE_PATH to TEST_EPUB_DIAGRAM_PNG_BYTES,
        )
    if (includeMaliciousAssets) {
        base += TEST_EPUB_SVG_ARCHIVE_PATH to BAD_SVG_PAYLOAD.toByteArray(Charsets.UTF_8)
        base +=
            TEST_EPUB_SPOOFED_PNG_ARCHIVE_PATH to SPOOFED_HTML_PAYLOAD.toByteArray(Charsets.UTF_8)
    }
    return base
}

private fun buildContentOpf(title: String, includeMaliciousAssets: Boolean): String {
    val lines = buildList {
        add("""<?xml version="1.0" encoding="UTF-8"?>""")
        add(
            """<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="uid">"""
        )
        add("""  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">""")
        add("""    <dc:identifier id="uid">$TEST_EPUB_ISBN_RAW</dc:identifier>""")
        add("""    <dc:title>$title</dc:title>""")
        add("""    <dc:creator id="c1">$TEST_EPUB_CREATOR</dc:creator>""")
        add("""    <meta refines="#c1" property="role">aut</meta>""")
        add("""    <dc:language>en</dc:language>""")
        add("""    <dc:date>$TEST_EPUB_RELEASE_YEAR-04-01</dc:date>""")
        add("""    <dc:description>$TEST_EPUB_SUMMARY</dc:description>""")
        add("""    <meta name="cover" content="cover-img"/>""")
        add("""  </metadata>""")
        add("""  <manifest>""")
        add(
            """    <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>"""
        )
        add(
            """    <item id="cover-img" href="cover.png" media-type="image/png" properties="cover-image"/>"""
        )
        add("""    <item id="diagram-img" href="diagram.png" media-type="image/png"/>""")
        if (includeMaliciousAssets) {
            add("""    <item id="vector-svg" href="vector.svg" media-type="image/svg+xml"/>""")
            add("""    <item id="spoofed-png" href="spoofed.png" media-type="image/png"/>""")
        }
        add("""    <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>""")
        add("""    <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>""")
        add(
            """    <item id="colophon" href="colophon.xhtml" media-type="application/xhtml+xml"/>"""
        )
        add("""  </manifest>""")
        add("""  <spine>""")
        add("""    <itemref idref="ch1" linear="yes"/>""")
        add("""    <itemref idref="ch2" linear="yes"/>""")
        add("""    <itemref idref="colophon" linear="no"/>""")
        add("""  </spine>""")
        add("""</package>""")
    }
    return lines.joinToString("\n")
}

private fun buildZipArchive(entries: List<Pair<String, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        for ((name, data) in entries) {
            val entry = ZipEntry(name)
            if (name == ENTRY_MIMETYPE) {
                val crc = CRC32()
                crc.update(data)
                entry.method = ZipEntry.STORED
                entry.size = data.size.toLong()
                entry.compressedSize = data.size.toLong()
                entry.crc = crc.value
            } else {
                entry.method = ZipEntry.DEFLATED
            }
            zip.putNextEntry(entry)
            zip.write(data)
            zip.closeEntry()
        }
    }
    return out.toByteArray()
}

private fun buildMinimalOneByOnePng(red: Int, green: Int, blue: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val dataOut = DataOutputStream(out)
    dataOut.write(PNG_SIGNATURE)
    val ihdrOut = ByteArrayOutputStream()
    val ihdrData = DataOutputStream(ihdrOut)
    ihdrData.writeInt(1)
    ihdrData.writeInt(1)
    ihdrData.writeByte(PNG_BIT_DEPTH)
    ihdrData.writeByte(PNG_COLOR_TYPE_RGB)
    ihdrData.writeByte(0)
    ihdrData.writeByte(0)
    ihdrData.writeByte(0)
    writePngChunk(dataOut, "IHDR", ihdrOut.toByteArray())
    val rawScanline = byteArrayOf(0, red.toByte(), green.toByte(), blue.toByte())
    writePngChunk(dataOut, "IDAT", zlibCompress(rawScanline))
    writePngChunk(dataOut, "IEND", ByteArray(0))
    return out.toByteArray()
}

private fun writePngChunk(out: DataOutputStream, type: String, payload: ByteArray) {
    val typeBytes = type.toByteArray(Charsets.US_ASCII)
    val crc = CRC32()
    crc.update(typeBytes)
    crc.update(payload)
    out.writeInt(payload.size)
    out.write(typeBytes)
    out.write(payload)
    out.writeInt(crc.value.toInt())
}

private fun zlibCompress(input: ByteArray): ByteArray {
    val deflater = Deflater()
    try {
        deflater.setInput(input)
        deflater.finish()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFLATE_BUFFER_SIZE)
        while (!deflater.finished()) {
            val written = deflater.deflate(buffer)
            if (written > 0) {
                out.write(buffer, 0, written)
            }
        }
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}
