package com.jarvis.assistant.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VoskModelManagerTest {

    private val required = arrayOf("am/final.mdl", "graph/Gr.fst", "conf/mfcc.conf")

    @Test
    fun hasAllReturnsTrueWhenAllFilesExistAndNonEmpty() {
        val root = Files.createTempDirectory("vosk-test").toFile()
        try {
            required.forEach { rel ->
                val f = File(root, rel)
                f.parentFile?.mkdirs()
                f.writeBytes(byteArrayOf(1, 2, 3))
            }
            assertTrue(VoskModelManager.hasAll(root, required))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun hasAllReturnsFalseWhenFileIsMissing() {
        val root = Files.createTempDirectory("vosk-missing").toFile()
        try {
            File(root, "am").mkdirs()
            File(root, "am/final.mdl").writeBytes(byteArrayOf(1))
            File(root, "conf").mkdirs()
            File(root, "conf/mfcc.conf").writeBytes(byteArrayOf(1))
            assertFalse(VoskModelManager.hasAll(root, required))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun hasAllReturnsFalseWhenFileIsEmptyOrDirectory() {
        val root = Files.createTempDirectory("vosk-empty").toFile()
        try {
            required.forEach { rel ->
                val f = File(root, rel)
                f.parentFile?.mkdirs()
                f.writeBytes(byteArrayOf(1))
            }
            File(root, "graph/Gr.fst").writeBytes(byteArrayOf())
            assertFalse(VoskModelManager.hasAll(root, required))

            File(root, "graph/Gr.fst").delete()
            File(root, "graph/Gr.fst").mkdirs()
            assertFalse(VoskModelManager.hasAll(root, required))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun hasExpectedSizesRejectsTruncatedGrFstAndAcceptsExactSizes() {
        val root = Files.createTempDirectory("vosk-sizes").toFile()
        try {
            val expected = mapOf("graph/Gr.fst" to 100L, "conf/model.conf" to 10L)
            File(root, "graph").mkdirs()
            File(root, "conf").mkdirs()
            File(root, "graph/Gr.fst").writeBytes(ByteArray(80)) // truncated
            File(root, "conf/model.conf").writeBytes(ByteArray(10))

            assertFalse(VoskModelManager.hasExpectedSizes(root, expected))

            File(root, "graph/Gr.fst").writeBytes(ByteArray(100))
            assertTrue(VoskModelManager.hasExpectedSizes(root, expected))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun bundledVoskAssetsMatchExpectedSizesAndContainSymbolTableInGrFst() {
        val enDir = listOf(
            File("src/main/assets/model-en-us"),
            File("app/src/main/assets/model-en-us")
        ).firstOrNull { it.isDirectory }
        val spkDir = listOf(
            File("src/main/assets/model-spk"),
            File("app/src/main/assets/model-spk")
        ).firstOrNull { it.isDirectory }

        assertTrue("model-en-us assets directory must exist", enDir != null)
        assertTrue("model-spk assets directory must exist", spkDir != null)

        assertTrue(VoskModelManager.hasAll(enDir!!, VoskModelManager.MODEL_FILES))
        assertTrue(
            "Bundled model-en-us files must match exact expected sizes (untruncated)",
            VoskModelManager.hasExpectedSizes(enDir, VoskModelManager.MODEL_EXPECTED_SIZES)
        )
        assertTrue(VoskModelManager.hasAll(spkDir!!, VoskModelManager.SPK_FILES))
        assertTrue(
            "Bundled model-spk files must match exact expected sizes",
            VoskModelManager.hasExpectedSizes(spkDir, VoskModelManager.SPK_EXPECTED_SIZES)
        )

        val grFstHeader = File(enDir, "graph/Gr.fst").inputStream().use { ins ->
            val buf = ByteArray(256)
            val n = ins.read(buf)
            String(buf, 0, n.coerceAtLeast(0), Charsets.ISO_8859_1)
        }
        assertTrue(
            "Gr.fst must contain OpenFST header and embedded word symbol table",
            grFstHeader.contains("ngram") && grFstHeader.contains("words.txt")
        )
    }
}
