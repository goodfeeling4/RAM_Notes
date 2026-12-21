package com.ramnotes.ram_notes.data

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.TreeMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Materializes linked task/subtask Markdown documents as real `.md` files under
 * `<filesDir>/md_notes/<ownerId>/<fileName>` and provides filename sanitization helpers.
 */
object MarkdownFileStore {
    private const val MD_DIR = "md_notes"
    private val lastSyncedHashByRoot = ConcurrentHashMap<String, Long>()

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

    fun sanitizeOwnerId(ownerId: String): String {
        val cleaned = ownerId.map { ch ->
            if ((ch.isLetterOrDigit() && ch.code < 128) || ch == '-' || ch == '_') ch else '_'
        }.joinToString("").trim('.')
        return cleaned.ifEmpty { "invalid_owner" }
    }

    fun mdNotesRoot(filesDir: File): File = File(filesDir, MD_DIR)

    fun docDiskFile(filesDir: File, ownerId: String, fileName: String, fallbackTitle: String): File {
        val safeOwner = sanitizeOwnerId(ownerId)
        val resolvedName = sanitizeFileName(fileName, fallbackTitle)
        return File(File(mdNotesRoot(filesDir), safeOwner), resolvedName)
    }

    private fun fnv1aStep(hash: Long, s: String): Long {
        var h = hash
        for (b in s.toByteArray(StandardCharsets.UTF_8)) {
            h = h xor (b.toLong() and 0xffL)
            h *= 1099511628211L
        }
        return (h xor 0xffL) * 1099511628211L
    }

    fun syncToDisk(filesDir: File, state: HotState) {
        val root = mdNotesRoot(filesDir)
        val activeOwners = TreeMap<String, Pair<String, String>>()
        for (bucket in state.buckets) {
            for (task in bucket.tasks) {
                if (task.hasMarkdown) {
                    activeOwners[sanitizeOwnerId(task.id)] = sanitizeFileName(task.mdFileName, task.title) to task.mdContent
                }
                for (sub in task.subtasks) {
                    if (sub.hasMarkdown) {
                        activeOwners[sanitizeOwnerId(sub.id)] = sanitizeFileName(sub.mdFileName, sub.title) to sub.mdContent
                    }
                }
            }
        }

        var fp = -3750763034362895579L
        for ((owner, pair) in activeOwners) {
            fp = fnv1aStep(fp, owner)
            fp = fnv1aStep(fp, pair.first)
            fp = fnv1aStep(fp, pair.second)
        }
        val rootKey = root.absolutePath
        if ((root.exists() || activeOwners.isEmpty()) && lastSyncedHashByRoot[rootKey] == fp) {
            return
        }

        if (!root.exists()) root.mkdirs()
        val rootCanon = runCatching { root.canonicalPath }.getOrNull() ?: root.absolutePath

        root.listFiles()?.forEach { child ->
            if (child.isDirectory && !activeOwners.containsKey(child.name)) {
                child.deleteRecursively()
            }
        }

        for ((safeOwner, pair) in activeOwners) {
            val (fileName, content) = pair
            val dir = File(root, safeOwner)
            val target = File(dir, fileName)
            if (!dir.exists()) dir.mkdirs()
            val targetCanon = runCatching { target.canonicalPath }.getOrNull() ?: continue
            if (!targetCanon.startsWith("$rootCanon${File.separator}")) {
                continue
            }
            dir.listFiles()?.forEach { existing ->
                val lower = existing.name.lowercase()
                val isMdFile = existing.isFile && (lower.endsWith(".md") || lower.endsWith(".markdown"))
                if (isMdFile && existing.absolutePath != target.absolutePath) {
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
        lastSyncedHashByRoot[rootKey] = fp
    }
}
