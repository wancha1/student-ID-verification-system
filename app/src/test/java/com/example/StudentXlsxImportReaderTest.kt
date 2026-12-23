package com.example

import com.example.data.importing.StudentCsvImportValidator
import com.example.data.importing.StudentXlsxImportReader
import com.example.data.local.SchoolClassEntity
import com.example.data.local.SchoolStreamEntity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudentXlsxImportReaderTest {
    @Test
    fun readsSharedStringsAndConvertsFirstWorksheetForExistingValidator() {
        val csv = StudentXlsxImportReader.toCsv(ByteArrayInputStream(minimalWorkbook()))
        val preview = StudentCsvImportValidator.preview(
            csv,
            listOf(SchoolClassEntity("class-s1", "school-1", "S1", "O_LEVEL")),
            listOf(SchoolStreamEntity("stream-s1-a", "school-1", "class-s1", "A")),
            emptySet()
        )
        assertTrue(preview.fileErrors.toString(), preview.fileErrors.isEmpty())
        assertTrue(preview.invalidRows.toString(), preview.canImport)
        assertEquals(1, preview.rows.size)
        assertEquals("LTC0001", preview.rows.single().studentNumber)
        assertEquals("John", preview.rows.single().firstName)
        assertEquals("class-s1", preview.rows.single().classId)
        assertEquals("stream-s1-a", preview.rows.single().streamId)
    }

    @Test
    fun rejectsNonZipInputAsInvalidWorkbook() {
        var rejected = false
        try {
            StudentXlsxImportReader.toCsv(ByteArrayInputStream("not an excel workbook".toByteArray()))
        } catch (_: Exception) {
            rejected = true
        }
        assertTrue("Invalid workbook input must be rejected", rejected)
    }

    @Test
    fun preservesSparseColumnsAndEscapesCommaInSharedString() {
        val csv = StudentXlsxImportReader.toCsv(ByteArrayInputStream(minimalWorkbook(firstName = "John, Jr")))
        assertTrue(csv.contains("\"John, Jr\""))
        assertFalse(csv.contains(",,Male"))
    }

    private fun minimalWorkbook(firstName: String = "John"): ByteArray {
        val values = listOf(
            "student_number", "first_name", "last_name", "gender", "class", "stream",
            "LTC0001", firstName, "Okello", "Male", "S1", "A"
        )
        val sharedStrings = values.joinToString("") { value ->
            "<si><t>\${xmlEscape(value)}</t></si>"
        }
        val headerCells = (0..5).joinToString("") { column ->
            "<c r=\"\${columnName(column)}1\" t=\"s\"><v>$column</v></c>"
        }
        val studentCells = (6..11).joinToString("") { index ->
            val column = index - 6
            "<c r=\"\${columnName(column)}2\" t=\"s\"><v>$index</v></c>"
        }
        val worksheet = """
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1">$headerCells</row>
                <row r="2">$studentCells</row>
              </sheetData>
            </worksheet>
        """.trimIndent()
        val entries = linkedMapOf(
            "xl/workbook.xml" to """<workbook xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Students" sheetId="1" r:id="rId1"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to """<Relationships><Relationship Id="rId1" Type="worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
            "xl/sharedStrings.xml" to """<sst count="\${values.size}" uniqueCount="\${values.size}">$sharedStrings</sst>""",
            "xl/worksheets/sheet1.xml" to worksheet
        )
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun columnName(index: Int): String = ('A' + index).toString()

    private fun xmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
