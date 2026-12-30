package com.kinou.gameassist.data.repository

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Writes a profile as a .json file, which [ProfileFileReader] reads back. */
object ProfileFileWriter {

    const val MIME_TYPE = "application/json"
    const val ZIP_MIME_TYPE = "application/zip"
    private const val MAX_NAME_LENGTH = 80
    private const val KEPT_MS = 24 * 60 * 60 * 1000L
    private val NOT_IN_FILE_NAME = Regex("[\\\\/:*?\"<>|\\p{Cc}]")

    /** File name for a profile: its name without the characters file systems refuse. */
    fun fileName(profileName: String): String {
        var name = profileName.replace(NOT_IN_FILE_NAME, "_").trim(' ', '.').take(MAX_NAME_LENGTH).trim()
        // The cut can fall in the middle of an emoji, and half an emoji cannot be written in a file name
        if (name.lastOrNull()?.isHighSurrogate() == true) name = name.dropLast(1)
        return "${name.ifEmpty { "profile" }}.json"
    }

    /** One .json file per profile ([profiles]: name to json); profiles with the same name get a number. */
    fun zip(profiles: List<Pair<String, String>>): ByteArray {
        val used = HashSet<String>()
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for ((name, json) in profiles) {
                val base = fileName(name).removeSuffix(".json")
                // Lower case: Windows and most phone storage see "A.json" and "a.json" as the same file
                val unique = generateSequence(1) { it + 1 }
                    .map { if (it == 1) base else "$base ($it)" }
                    .first { used.add(it.lowercase()) }
                zip.putNextEntry(ZipEntry("$unique.json"))
                zip.write(json.toByteArray())
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    /** The file to share, in the app cache. Kept for a day: a mail app may read it only when it sends the mail. */
    fun writeToCache(context: Context, profileName: String, json: String): File {
        val shares = File(context.cacheDir, "exports")
        val now = System.currentTimeMillis()
        shares.listFiles()?.filter { now - it.lastModified() > KEPT_MS }?.forEach { it.deleteRecursively() }
        val dir = File(shares, now.toString()).apply { mkdirs() }
        return File(dir, fileName(profileName)).apply { writeText(json) }
    }
}
