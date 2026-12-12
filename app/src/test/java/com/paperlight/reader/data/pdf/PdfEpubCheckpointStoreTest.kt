package com.paperlight.reader.data.pdf

import java.io.File
import java.io.DataOutputStream
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PdfEpubCheckpointStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test
    fun committedPageAndImageSurviveStoreRecreation() {
        val directory = temporaryFolder.newFolder("checkpoints")
        val store = store(directory)
        val image = File(directory, "render.tmp").apply { writeText("page image bytes") }
        store.commitPage(
            PdfPageRecord(1, 612f, 792f, listOf(PdfTextLine("First page", 40f, 80f, 50f, 10f)), false, true),
            image,
        )

        val resumed = store(directory)
        val page = resumed.readPage(1)
        assertEquals("First page", page.lines.single().text)
        assertTrue(page.imageFallback)
        assertEquals("page image bytes", page.imageFile?.readText())
        assertFalse(resumed.hasPage(2))
    }

    @Test
    fun rejectsInputOrModeMismatchInsteadOfReusingOtherArtifacts() {
        val directory = temporaryFolder.newFolder("identity")
        store(directory).commitPage(PdfPageRecord(1, 612f, 792f, emptyList(), false, false))

        assertFails { store(directory, hash = "b".repeat(64)) }
        assertFails { PdfEpubCheckpointStore(directory, "a".repeat(64), "Images", 1) }
    }

    @Test
    fun positionedCheckpointsResumeAndStaySeparateFromOtherModes() {
        val directory = temporaryFolder.newFolder("positioned")
        val hash = "a".repeat(64)
        val store = PdfEpubCheckpointStore(directory, hash, "Positioned", 1)
        store.commitPage(PdfPageRecord(1, 612f, 792f, listOf(PdfTextLine("Positioned", 40f, 80f, 50f, 10f)), false, false))

        assertEquals("Positioned", PdfEpubCheckpointStore(directory, hash, "Positioned", 1).readPage(1).lines.single().text)
        assertFails { PdfEpubCheckpointStore(directory, hash, "Hybrid", 1) }
    }

    @Test
    fun positionedCheckpointBindsPageOverridesAndAcceptsLegacyDefaults() {
        val hash = "a".repeat(64)
        val legacy = temporaryFolder.newFolder("legacy-options")
        PdfEpubCheckpointStore(legacy, hash, "Positioned", 1)
        PdfEpubCheckpointStore(legacy, hash, "Positioned", 1, "")
        assertFails { PdfEpubCheckpointStore(legacy, hash, "Positioned", 1, "1,1,KeepImage") }

        val configured = temporaryFolder.newFolder("configured-options")
        PdfEpubCheckpointStore(configured, hash, "Positioned", 1, "1,1,KeepImage")
        PdfEpubCheckpointStore(configured, hash, "Positioned", 1, "1,1,KeepImage")
        assertFails { PdfEpubCheckpointStore(configured, hash, "Positioned", 1, "1,1,Rebuild") }
        assertFails { PdfEpubCheckpointStore(configured, hash, "Positioned", 1) }
    }

    @Test
    fun detectsDamagedRasterArtifactOnResume() {
        val directory = temporaryFolder.newFolder("damaged")
        val store = store(directory)
        val image = File(directory, "render.tmp").apply { writeText("original image") }
        store.commitPage(PdfPageRecord(1, 612f, 792f, emptyList(), false, true), image)
        store.imageFile(1).writeText("damaged image")

        assertFails { store(directory).readPage(1) }
    }

    @Test
    fun resumesLegacyManifestAndMixedPageVersions() {
        val directory = temporaryFolder.newFolder("legacy")
        DataOutputStream(FileOutputStream(File(directory, "manifest.bin"))).use {
            it.writeInt(0x50444643); it.writeInt(2); it.writeUTF("a".repeat(64)); it.writeUTF("Text"); it.writeInt(2)
        }
        DataOutputStream(FileOutputStream(File(directory, "page-000001.bin"))).use {
            it.writeInt(0x50444650); it.writeInt(2); it.writeInt(1)
            it.writeFloat(612f); it.writeFloat(792f); it.writeBoolean(false); it.writeBoolean(false); it.writeUTF("")
            it.writeInt(1); it.writeUTF("Old"); it.writeFloat(40f); it.writeFloat(80f)
            it.writeFloat(50f); it.writeFloat(10f); it.writeFloat(0f)
        }
        val store = store(directory)
        val line = PdfTextLine("New", 40f, 80f, 50f, 10f, styles = listOf(PdfTextStyleRange(0, 3, bold = true)), ocrBlock = 4)
        store.commitPage(PdfPageRecord(2, 612f, 792f, listOf(line), true, false))
        val resumed = store(directory)
        assertEquals(emptyList<PdfTextStyleRange>(), resumed.readPage(1).lines.single().styles)
        assertEquals(null, resumed.readPage(1).lines.single().ocrBlock)
        assertEquals(line, resumed.readPage(2).lines.single())
    }

    @Test
    fun rejectsOverlappingAndUnorderedStylesOnWriteAndRead() {
        val directory = temporaryFolder.newFolder("invalid-styles")
        val store = store(directory)
        val invalid = PdfTextLine("abcde", 40f, 80f, 50f, 10f,
            styles = listOf(PdfTextStyleRange(1, 4, bold = true), PdfTextStyleRange(3, 5, italic = true)))
        assertFails { store.commitPage(PdfPageRecord(1, 612f, 792f, listOf(invalid), false, false)) }
        val valid = invalid.copy(styles = listOf(PdfTextStyleRange(0, 1), PdfTextStyleRange(2, 4)))
        store.commitPage(PdfPageRecord(1, 612f, 792f, listOf(valid), false, false))
        val bytes = store.pageFile(1).readBytes()
        // The second style starts 10 bytes before the final null-block marker.
        val secondStart = bytes.size - 11
        bytes[secondStart] = 0; bytes[secondStart + 1] = 0; bytes[secondStart + 2] = 0; bytes[secondStart + 3] = 0
        store.pageFile(1).writeBytes(bytes)
        assertFails { store.readPage(1) }
    }

    @Test
    fun migrationOnlyInvalidatesLegacyRebuildImagesOnce() {
        val directory = temporaryFolder.newFolder("rebuild-migration")
        val identity = "1,2,Rebuild;3,3,KeepImage"
        fun open() = PdfEpubCheckpointStore(directory, "a".repeat(64), "Positioned", 3, identity) { number, version -> number <= 2 && version < 5 }
        val old = open()
        for (number in listOf(1, 3)) {
            val image = File(directory, "image-$number.tmp").apply { writeText("image $number") }
            old.commitPage(PdfPageRecord(number, 612f, 792f, emptyList(), false, true), image)
        }
        old.commitPage(PdfPageRecord(2, 612f, 792f, listOf(PdfTextLine("text", 1f, 1f, 1f, 1f)), false, false))
        val manifest = File(directory, "manifest.bin")
        val bytes = manifest.readBytes().apply { this[7] = 4 }
        manifest.writeBytes(bytes)
        old.imageFile(1).delete() // An incomplete obsolete image must not block migration.

        val migrated = open()
        assertFalse(migrated.hasPage(1))
        assertTrue(migrated.hasPage(2))
        assertTrue(migrated.hasPage(3))
        migrated.commitPage(PdfPageRecord(1, 612f, 792f, emptyList(), false, true), File(directory, "new.tmp").apply { writeText("new") })
        assertTrue(open().hasPage(1))
        assertEquals("image 3", open().readPage(3).imageFile?.readText())
    }

    @Test
    fun autoImageMigrationIsSelectiveAndRunsOnce() {
        val directory = temporaryFolder.newFolder("auto-migration")
        fun open() = PdfEpubCheckpointStore(directory, "a".repeat(64), "Positioned", 3) { number, _ -> number == 1 }
        val original = open()
        for (number in 1..3) {
            original.commitPage(PdfPageRecord(number, 612f, 792f, emptyList(), false, true),
                File(directory, "image-$number.tmp").apply { writeText("image $number") })
        }
        val manifest = File(directory, "manifest.bin")
        manifest.writeBytes(manifest.readBytes().apply { this[7] = 5 })
        val migrated = open()
        assertFalse(migrated.hasPage(1))
        assertTrue(migrated.hasPage(2))
        assertTrue(migrated.hasPage(3))
        migrated.commitPage(PdfPageRecord(1, 612f, 792f, emptyList(), false, true),
            File(directory, "fallback.tmp").apply { writeText("fallback") })
        assertTrue(open().hasPage(1))
    }

    @Test
    fun versionSixReevaluatesAutoTextPagesButKeepsForcedPages() {
        val directory = temporaryFolder.newFolder("mixed-auto-migration")
        fun open() = PdfEpubCheckpointStore(directory, "a".repeat(64), "Positioned", 3) { number, _ -> number == 1 }
        val original = open()
        for (number in 1..3) {
            original.commitPage(PdfPageRecord(number, 612f, 792f, listOf(PdfTextLine("text", 1f, 1f, 1f, 1f)), false, false))
        }
        val manifest = File(directory, "manifest.bin")
        manifest.writeBytes(manifest.readBytes().apply { this[7] = 6 })
        val migrated = open()
        assertFalse(migrated.hasPage(1))
        assertTrue(migrated.hasPage(2))
        assertTrue(migrated.hasPage(3))
        migrated.commitPage(PdfPageRecord(1, 612f, 792f, listOf(PdfTextLine("new", 1f, 1f, 1f, 1f)), false, false))
        assertEquals("new", open().readPage(1).lines.single().text)
    }

    private fun store(directory: File, hash: String = "a".repeat(64)) =
        PdfEpubCheckpointStore(directory, hash, "Text", 2)

    private fun assertFails(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected checkpoint validation to fail")
        } catch (_: IllegalArgumentException) {
            // Expected fail-closed identity and artifact validation.
        } catch (_: IllegalStateException) {
            // `error` is used for corrupt checkpoint data.
        }
    }
}
