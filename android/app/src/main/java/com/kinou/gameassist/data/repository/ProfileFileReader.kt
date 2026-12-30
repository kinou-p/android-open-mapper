package com.kinou.gameassist.data.repository

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

/** Reads exported profiles (a .json, or the .zip with all of them) picked with the system file picker. */
object ProfileFileReader {

    /** A profile is a few KB; this only protects against picking a huge file by mistake. */
    const val MAX_BYTES = 1_000_000

    private const val MAX_ZIP_ENTRIES = 2_000
    private const val MAX_ZIP_BYTES = 20_000_000

    /**
     * The text of each profile in [input], null for one that cannot be read (see [readText]).
     * A zip that is damaged or far too big is read up to there, with one null for the rest.
     */
    fun readProfiles(input: InputStream): List<String?> {
        val buffered = BufferedInputStream(input)
        buffered.mark(2)
        val isZip = buffered.read() == 'P'.code && buffered.read() == 'K'.code
        buffered.reset()
        if (!isZip) return listOf(readText(buffered))
        val zip = LimitedZip(buffered)
        val profiles = mutableListOf<String?>()
        try {
            var entries = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entries > MAX_ZIP_ENTRIES) throw IOException("too many files in the zip")
                // A Mac adds its own hidden files to a zip made again by hand
                if (entry.name.endsWith(".json", ignoreCase = true) && !entry.name.startsWith("__MACOSX/")) profiles += readText(zip)
            }
        } catch (_: IOException) {
            profiles += null
        }
        return profiles
    }

    /** Going to the next entry unpacks the rest of the current one, so every unpacked byte counts here. */
    private class LimitedZip(input: InputStream) : ZipInputStream(input) {
        private var unpacked = 0L

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
            if (it > 0) unpacked += it
            if (unpacked > MAX_ZIP_BYTES) throw IOException("the zip is too big")
        }
    }

    /**
     * UTF-8 text of [input], trimmed and without a byte order mark, or null when the file is blank
     * or larger than [maxBytes], or not valid UTF-8. Reads at most [maxBytes] + 1 bytes.
     */
    fun readText(input: InputStream, maxBytes: Int = MAX_BYTES): String? {
        // Not readNBytes: it needs API 33 and the app supports API 26+
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() <= maxBytes) {
            val read = input.read(buffer, 0, minOf(buffer.size, maxBytes + 1 - out.size()))
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        if (out.size() > maxBytes) return null
        // Strict decoding: a malformed byte must reject the file, not become a silent U+FFFD
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(out.toByteArray()))
                .toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        return text.removePrefix("\uFEFF").trim().ifEmpty { null }
    }
}
