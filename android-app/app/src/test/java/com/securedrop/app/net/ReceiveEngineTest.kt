package com.securedrop.app.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ReceiveEngineTest {

    @Test
    fun findExistingInDir_matchesUniqueFileAndMediaStoreSuffixedDuplicates() {
        val tmpDir = Files.createTempDirectory("sd_rx_test").toFile()
        try {
            // Older build with the original filename and different size
            File(tmpDir, "SecureDrop-v2.4.0.apk").writeBytes(ByteArray(100))
            // Current build previously saved by uniqueFile() as (1)
            val uniqueDup = File(tmpDir, "SecureDrop-v2.4.0(1).apk").apply { writeBytes(ByteArray(250)) }
            // MediaStore-style spaced suffix duplicate
            val mediaDup = File(tmpDir, "SecureDrop-v2.4.0 (2).apk").apply { writeBytes(ByteArray(300)) }
            // Unrelated file with similar prefix must NOT match
            File(tmpDir, "SecureDrop-v2.4.0-other.apk").writeBytes(ByteArray(400))

            assertEquals(uniqueDup.absolutePath, ReceiveEngine.findExistingInDir(tmpDir, "SecureDrop-v2.4.0.apk", 250L)?.absolutePath)
            assertEquals(mediaDup.absolutePath, ReceiveEngine.findExistingInDir(tmpDir, "SecureDrop-v2.4.0.apk", 300L)?.absolutePath)
            assertNull(ReceiveEngine.findExistingInDir(tmpDir, "SecureDrop-v2.4.0.apk", 400L))
            assertNotNull(ReceiveEngine.findExistingInDir(tmpDir, "SecureDrop-v2.4.0.apk", 100L))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun findExistingInDir_worksInSubfoldersAndFilesWithoutExtension() {
        val tmpDir = Files.createTempDirectory("sd_rx_sub").toFile()
        try {
            val sub = File(tmpDir, "docs").apply { mkdirs() }
            File(sub, "README").writeBytes(ByteArray(12))
            val dup = File(sub, "README(1)").apply { writeBytes(ByteArray(42)) }

            assertEquals(dup.absolutePath, ReceiveEngine.findExistingInDir(tmpDir, "docs/README", 42L)?.absolutePath)
            assertNull(ReceiveEngine.findExistingInDir(tmpDir, "docs/README", 99L))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
