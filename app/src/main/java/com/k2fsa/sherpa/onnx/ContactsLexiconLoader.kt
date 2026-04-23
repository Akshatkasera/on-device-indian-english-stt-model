package com.k2fsa.sherpa.onnx

import android.content.ContentResolver
import android.provider.ContactsContract

object ContactsLexiconLoader {
    fun loadDisplayNames(contentResolver: ContentResolver): List<String> {
        val names = linkedSetOf<String>()
        val projection = arrayOf(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
        val selection = buildString {
            append("${ContactsContract.Contacts.HAS_PHONE_NUMBER} > 0")
            append(" AND ")
            append("${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} IS NOT NULL")
        }
        val sortOrder = "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC"

        contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            projection,
            selection,
            null,
            sortOrder,
        )?.use { cursor ->
            val nameIndex =
                cursor.getColumnIndexOrThrow(ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
            while (cursor.moveToNext()) {
                val displayName = cursor.getString(nameIndex) ?: continue
                sanitizeContactName(displayName)?.let { names += it }
            }
        }

        return names.toList()
    }

    private fun sanitizeContactName(displayName: String): String? {
        val cleaned = displayName
            .replace(Regex("\\([^)]*\\)"), " ")
            .replace(Regex("[^A-Za-z\\s'.-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (cleaned.isBlank()) {
            return null
        }

        val tokens = cleaned.split(" ")
        if (tokens.size > 4) {
            return null
        }

        if (tokens.none { token -> token.any(Char::isLetter) }) {
            return null
        }

        return cleaned
    }
}
