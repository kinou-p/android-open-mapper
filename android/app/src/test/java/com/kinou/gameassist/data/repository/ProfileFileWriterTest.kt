package com.kinou.gameassist.data.repository

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileFileWriterTest {

    @Test
    fun theFileIsNamedAfterTheProfile() {
        assertEquals("Grand theft auto 6.json", ProfileFileWriter.fileName("Grand theft auto 6"))
        assertEquals("משחק.json", ProfileFileWriter.fileName("משחק"))
    }

    @Test
    fun charactersAFileNameCannotHaveAreReplaced() {
        assertEquals("a_b_c_d.json", ProfileFileWriter.fileName("a/b:c\nd"))
        assertEquals("_etc.json", ProfileFileWriter.fileName("../etc"))
    }

    @Test
    fun anEmptyNameStillGivesAFileName() {
        assertEquals("profile.json", ProfileFileWriter.fileName("  "))
    }

    @Test
    fun aLongNameIsShortenedButNeverInTheMiddleOfAnEmoji() {
        assertEquals("a".repeat(80) + ".json", ProfileFileWriter.fileName("a".repeat(300)))
        assertEquals("a".repeat(79) + ".json", ProfileFileWriter.fileName("a".repeat(79) + "🎮"))
    }

    @Test
    fun theZipHasOneFilePerProfileEvenWhenNamesAreTheSame() {
        val bytes = ProfileFileWriter.zip(
            listOf("Game" to "one", "game" to "two", "Game (2)" to "three", "משחק" to "four", "a".repeat(79) + "🎮" to "five")
        )

        val files = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes().toString(Charsets.UTF_8) }
        }
        assertEquals(
            mapOf(
                "Game.json" to "one", "game (2).json" to "two", "Game (2) (2).json" to "three",
                "משחק.json" to "four", "a".repeat(79) + ".json" to "five"
            ),
            files
        )
    }

    @Test
    fun theReaderGetsBackEveryProfileOfTheZip() {
        val big = "{\"name\":\"משחק\",\"x\":\"" + "y".repeat(300_000) + "\"}"

        val read = ProfileFileReader.readProfiles(ByteArrayInputStream(ProfileFileWriter.zip(listOf("a" to big, "b" to "{}", "empty" to ""))))

        assertEquals("a file that cannot be read is counted, not dropped", listOf(big, "{}", null), read)
    }

    @Test
    fun aPlainJsonFileIsStillReadAsOneProfile() {
        assertEquals(listOf("{}"), ProfileFileReader.readProfiles(ByteArrayInputStream("{}".toByteArray())))
    }

    @Test
    fun aBackupOfManyProfilesIsReadWhole() {
        val zip = ProfileFileWriter.zip(List(500) { "p$it" to "{}" })

        assertEquals(List(500) { "{}" }, ProfileFileReader.readProfiles(ByteArrayInputStream(zip)))
    }

    @Test
    fun aZipThatUnpacksToFarTooMuchIsLeftAndReported() {
        val zip = ProfileFileWriter.zip(listOf("good" to "{}", "huge" to "x".repeat(30_000_000), "after" to "{}"))

        assertEquals(listOf("{}", null, null), ProfileFileReader.readProfiles(ByteArrayInputStream(zip)))
    }

    @Test
    fun aZipWithFarTooManyFilesIsLeftAndReported() {
        val zip = ProfileFileWriter.zip(List(2_001) { "p$it" to "{}" })

        assertEquals(List(2_000) { "{}" } + null, ProfileFileReader.readProfiles(ByteArrayInputStream(zip)))
    }
}
