package com.example.data.importing

import com.example.data.local.SchoolClassEntity
import com.example.data.local.SchoolStreamEntity

data class StudentCsvPreviewRow(
    val lineNumber: Int,
    val studentNumber: String,
    val firstName: String,
    val lastName: String,
    val gender: String,
    val className: String,
    val streamName: String,
    val classId: String?,
    val streamId: String?,
    val errors: List<String>
) {
    val isValid: Boolean get() = errors.isEmpty() && classId != null && streamId != null
}

data class StudentCsvImportPreview(
    val rows: List<StudentCsvPreviewRow>,
    val fileErrors: List<String>
) {
    val validRows: List<StudentCsvPreviewRow> get() = rows.filter { it.isValid }
    val invalidRows: List<StudentCsvPreviewRow> get() = rows.filterNot { it.isValid }
    val canImport: Boolean get() = fileErrors.isEmpty() && rows.isNotEmpty() && invalidRows.isEmpty()
}

/** Parses and validates CSV imports without writing any student records. */
object StudentCsvImportValidator {
    private val requiredHeaders = setOf("student_number", "first_name", "last_name", "gender", "class", "stream")

    fun preview(
        csv: String,
        classes: List<SchoolClassEntity>,
        streams: List<SchoolStreamEntity>,
        existingAdmissionNumbers: Set<String>
    ): StudentCsvImportPreview {
        val records = try { parseCsv(csv) } catch (error: IllegalArgumentException) {
            return StudentCsvImportPreview(emptyList(), listOf(error.message ?: "The CSV file is malformed."))
        }
        if (records.isEmpty()) return StudentCsvImportPreview(emptyList(), listOf("The file is empty."))
        val headers = records.first().map { normalizeHeader(it) }
        val missing = requiredHeaders - headers.toSet()
        if (missing.isNotEmpty()) return StudentCsvImportPreview(emptyList(), listOf("Missing required columns: ${missing.sorted().joinToString(", ")}"))
        val headerIndex = headers.withIndex().associate { it.value to it.index }
        val classByName = classes.associateBy { it.name.trim().uppercase() }
        val numberCounts = records.drop(1).mapNotNull { record ->
            record.getOrNull(headerIndex["student_number"] ?: -1)?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
        }.groupingBy { it }.eachCount()
        val existing = existingAdmissionNumbers.map { it.trim().uppercase() }.toSet()
        val rows = records.drop(1).mapIndexed { index, record ->
            fun value(header: String): String = record.getOrNull(headerIndex[header] ?: -1)?.trim().orEmpty()
            val number = value("student_number").uppercase()
            val first = value("first_name")
            val last = value("last_name")
            val genderRaw = value("gender")
            val gender = when (genderRaw.lowercase()) {
                "male", "m" -> "Male"
                "female", "f" -> "Female"
                "other" -> "Other"
                else -> ""
            }
            val className = value("class").uppercase()
            val streamName = value("stream")
            val schoolClass = classByName[className]
            val schoolStream = streams.firstOrNull {
                schoolClass != null && it.classId == schoolClass.id && it.name.equals(streamName, ignoreCase = true)
            }
            val errors = buildList {
                if (number.isBlank()) add("Student number is required.")
                else if (number in existing) add("Student number already exists.")
                if (numberCounts[number] != null && numberCounts.getValue(number) > 1) add("Student number is duplicated in this file.")
                if (first.isBlank()) add("First name is required.")
                if (last.isBlank()) add("Last name is required.")
                if (gender.isBlank()) add("Gender must be Male, Female or Other.")
                if (schoolClass == null) add("Class '$className' does not exist in the school catalogue.")
                else if (schoolStream == null) add("Stream '$streamName' is not available in $className.")
            }
            StudentCsvPreviewRow(index + 2, number, first, last, gender, className, streamName, schoolClass?.id, schoolStream?.id, errors)
        }.filter { row ->
            row.studentNumber.isNotBlank() || row.firstName.isNotBlank() || row.lastName.isNotBlank() || row.className.isNotBlank() || row.streamName.isNotBlank()
        }
        return StudentCsvImportPreview(rows, emptyList())
    }

    private fun normalizeHeader(value: String): String = value.trim().removePrefix("\uFEFF").lowercase()
        .replace(' ', '_').replace('-', '_')

    /** RFC-4180-style quoted-field handling, including escaped double quotes and CRLF. */
    private fun parseCsv(input: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        val row = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var index = 0
        while (index < input.length) {
            val char = input[index]
            when {
                char == '"' && quoted && index + 1 < input.length && input[index + 1] == '"' -> { field.append('"'); index++ }
                char == '"' -> quoted = !quoted
                char == ',' && !quoted -> { row.add(field.toString()); field.setLength(0) }
                (char == '\n' || char == '\r') && !quoted -> {
                    row.add(field.toString()); field.setLength(0)
                    if (row.any { it.isNotBlank() }) rows.add(row.toList())
                    row.clear()
                    if (char == '\r' && index + 1 < input.length && input[index + 1] == '\n') index++
                }
                else -> field.append(char)
            }
            index++
        }
        if (quoted) throw IllegalArgumentException("The CSV contains an unclosed quoted field.")
        if (field.isNotEmpty() || row.isNotEmpty()) {
            row.add(field.toString())
            if (row.any { it.isNotBlank() }) rows.add(row.toList())
        }
        return rows
    }
}
