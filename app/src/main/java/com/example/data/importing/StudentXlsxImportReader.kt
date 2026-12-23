package com.example.data.importing

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reads the first worksheet from a standard .xlsx workbook and converts its cell
 * values to RFC-4180-style CSV for the existing validation pipeline.
 *
 * The reader deliberately has no spreadsheet-library dependency. It accepts
 * shared strings, inline strings, numeric/string cached values and sparse cells.
 */
object StudentXlsxImportReader {
    private const val MAX_UNCOMPRESSED_BYTES = 25 * 1024 * 1024
    private const val MAX_ZIP_ENTRIES = 1_000
    private const val MAX_WORKSHEET_ROWS = 10_000

    fun toCsv(input: InputStream): String {
        val entries = readWorkbookEntries(input)
        val workbookBytes = entries["xl/workbook.xml"]
            ?: throw IllegalArgumentException("This Excel file is missing its workbook definition.")
        val workbook = parseXml(workbookBytes)
        val firstSheet = workbook.getElementsByTagName("sheet").item(0) as? Element
            ?: throw IllegalArgumentException("The Excel workbook does not contain a worksheet.")
        val relationshipId = firstSheet.getAttribute("r:id")
            .ifBlank { firstSheet.getAttribute("id") }
        val relationshipBytes = entries["xl/_rels/workbook.xml.rels"]
            ?: throw IllegalArgumentException("This Excel file is missing its worksheet references.")
        val relationships = parseXml(relationshipBytes)
        val relationNodes = relationships.getElementsByTagName("Relationship")
        val target = (0 until relationNodes.length)
            .mapNotNull { relationNodes.item(it) as? Element }
            .firstOrNull { it.getAttribute("Id") == relationshipId }
            ?.getAttribute("Target")
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("The first worksheet could not be located.")
        val worksheetPath = normalizeWorkbookPath(target)
        val worksheetBytes = entries[worksheetPath]
            ?: throw IllegalArgumentException("The first worksheet is missing from this Excel file.")

        val sharedStrings = entries["xl/sharedStrings.xml"]?.let(::readSharedStrings).orEmpty()
        return worksheetToCsv(worksheetBytes, sharedStrings)
    }

    private fun readWorkbookEntries(input: InputStream): Map<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        var totalBytes = 0
        var count = 0
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                count++
                require(count <= MAX_ZIP_ENTRIES) { "The Excel file contains too many internal files." }
                if (!entry.isDirectory) {
                    val buffer = ByteArray(8 * 1024)
                    val output = java.io.ByteArrayOutputStream()
                    while (true) {
                        val read = zip.read(buffer)
                        if (read < 0) break
                        totalBytes += read
                        require(totalBytes <= MAX_UNCOMPRESSED_BYTES) {
                            "The Excel file is too large to safely import (maximum 25 MB uncompressed)."
                        }
                        output.write(buffer, 0, read)
                    }
                    entries[entry.name.replace('\\', '/')] = output.toByteArray()
                }
                zip.closeEntry()
            }
        }
        require(entries.isNotEmpty()) { "The selected file is not a valid Excel workbook." }
        return entries
    }

    private fun parseXml(bytes: ByteArray): org.w3c.dom.Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            setXIncludeAware(false)
            isExpandEntityReferences = false
        }
        return factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
    }

    private fun readSharedStrings(bytes: ByteArray): List<String> {
        val document = parseXml(bytes)
        val items = document.getElementsByTagName("si")
        return (0 until items.length).map { index ->
            val item = items.item(index) as Element
            val textNodes = item.getElementsByTagName("t")
            buildString {
                for (textIndex in 0 until textNodes.length) {
                    append(textNodes.item(textIndex).textContent.orEmpty())
                }
            }
        }
    }

    private fun worksheetToCsv(bytes: ByteArray, sharedStrings: List<String>): String {
        val document = parseXml(bytes)
        val rowNodes = document.getElementsByTagName("row")
        require(rowNodes.length <= MAX_WORKSHEET_ROWS) {
            "The Excel worksheet exceeds the 10,000-row import limit."
        }
        val output = StringBuilder()
        for (rowIndex in 0 until rowNodes.length) {
            val row = rowNodes.item(rowIndex) as Element
            val cells = row.getElementsByTagName("c")
            val values = sortedMapOf<Int, String>()
            var maxColumn = -1
            for (cellIndex in 0 until cells.length) {
                val cell = cells.item(cellIndex) as Element
                val column = columnIndex(cell.getAttribute("r"))
                if (column < 0) continue
                val type = cell.getAttribute("t")
                val value = when (type) {
                    "inlineStr" -> cell.getElementsByTagName("is").item(0)?.textContent.orEmpty()
                    else -> cell.getElementsByTagName("v").item(0)?.textContent.orEmpty()
                }
                val resolved = if (type == "s") {
                    val sharedIndex = value.toIntOrNull()
                        ?: throw IllegalArgumentException("The Excel file contains an invalid shared-string reference.")
                    sharedStrings.getOrNull(sharedIndex)
                        ?: throw IllegalArgumentException("The Excel file references a missing shared string.")
                } else value
                values[column] = resolved
                if (column > maxColumn) maxColumn = column
            }
            if (maxColumn >= 0) {
                output.append((0..maxColumn).joinToString(",") { column ->
                    escapeCsv(values[column].orEmpty())
                }).append('\n')
            }
        }
        return output.toString()
    }

    private fun columnIndex(cellReference: String): Int {
        val letters = cellReference.takeWhile { it.isLetter() }.uppercase()
        if (letters.isEmpty()) return -1
        var result = 0
        for (char in letters) result = result * 26 + (char - 'A' + 1)
        return result - 1
    }

    private fun normalizeWorkbookPath(target: String): String {
        val combined = if (target.startsWith("/")) target.drop(1) else "xl/$target"
        val parts = mutableListOf<String>()
        combined.split('/').forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(part)
            }
        }
        return parts.joinToString("/")
    }

    private fun escapeCsv(value: String): String =
        if (value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else value
}
