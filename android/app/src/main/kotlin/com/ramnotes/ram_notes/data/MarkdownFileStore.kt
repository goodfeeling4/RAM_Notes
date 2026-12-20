package com.ramnotes.ram_notes.data

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Materializes linked task/subtask Markdown documents as real `.md` files under
 * `<filesDir>/md_notes/<ownerId>/<fileName>` and provides filename sanitization helpers.
 */
object MarkdownFileStore {
    private const val MD_DIR = "md_notes"

    fun defaultFileName(title: String): String {
        val raw = title.trim().map { ch ->
            when {
                ch.isLetterOrDigit() && ch.code < 128 -> ch
                ch == '-' || ch == '_' -> ch
                ch.isWhitespace() -> '-'
                else -> '_'
            }
        }.joinToString("")
            .replace(Regex("-{2,}"), "-")
            .trim('-', '_')
        return when {
            raw.isEmpty() -> "note.md"
            raw.lowercase().endsWith(".md") -> raw
            else -> "$raw.md"
        }
    }

    fun sanitizeFileName(raw: String, fallbackTitle: String): String {
        val cleaned = raw.trim()
            .replace('/', '_')
            .replace('\\', '_')
            .replace('\u0000', '_')
            .trimStart('.')
        if (cleaned.isEmpty()) return defaultFileName(fallbackTitle)
        val lower = cleaned.lowercase()
        return if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
            cleaned
        } else {
            "$cleaned.md"
        }
    }

    fun mdNotesRoot(filesDir: File): File = File(filesDir, MD_DIR)

    fun docDiskFile(filesDir: File, ownerId: String, fileName: String, fallbackTitle: String): File {
        val safeOwner = ownerId.map { ch ->
            if ((ch.isLetterOrDigit() && ch.code < 128) || ch == '-' || ch == '_') ch else '_'
        }.joinToString("")
        val resolvedName = sanitizeFileName(fileName, fallbackTitle)
        return File(File(mdNotesRoot(filesDir), safeOwner), resolvedName)
    }

    fun syncToDisk(filesDir: File, state: HotState) {
        val root = mdNotesRoot(filesDir)
        val activeOwners = mutableMapOf<String, Pair<String, String>>()
        for (bucket in state.buckets) {
            for (task in bucket.tasks) {
                if (task.hasMarkdown) {
                    activeOwners[task.id] = sanitizeFileName(task.mdFileName, task.title) to task.mdContent
                }
                for (sub in task.subtasks) {
                    if (sub.hasMarkdown) {
                        activeOwners[sub.id] = sanitizeFileName(sub.mdFileName, sub.title) to sub.mdContent
                    }
                }
            }
        }

        root.listFiles()?.forEach { child ->
            if (child.isDirectory && !activeOwners.containsKey(child.name)) {
                child.deleteRecursively()
            }
        }

        for ((ownerId, pair) in activeOwners) {
            val (fileName, content) = pair
            val dir = File(root, ownerId)
            val target = File(dir, fileName)
            if (!dir.exists()) dir.mkdirs()
            dir.listFiles()?.forEach { existing ->
                if (existing.absolutePath != target.absolutePath) {
                    existing.delete()
                }
            }
            val needsWrite = !target.exists() || runCatching {
                target.readText(StandardCharsets.UTF_8) != content
            }.getOrDefault(true)
            if (needsWrite) {
                runCatching { target.writeText(content, StandardCharsets.UTF_8) }
            }
        }
    }
}
