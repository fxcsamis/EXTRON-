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
}
