package com.securedrop.app.explorer

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileExplorerOpsTest {

    @Test
    fun copyCutRenameDeleteAndCreateFolder_workCleanly() = runBlocking {
        val root = Files.createTempDirectory("sd_ops_test").toFile()
        try {
            // Create folder
            val (folderA, errA) = FileExplorerRepo.createFolder(root.absolutePath, "FolderA")
            assertNull(errA)
            assertNotNull(folderA)
            assertTrue(folderA!!.isDirectory)

            val srcFile = File(folderA, "hello.txt").apply { writeText("secure drop") }

            // Copy into same folder -> auto-suffixes "hello (1).txt"
            val copySame = FileExplorerRepo.copyOrMoveEntries(null, listOf(srcFile.absolutePath), folderA.absolutePath, cut = false)
            assertEquals(1, copySame.okCount)
            val dupFile = File(folderA, "hello (1).txt")
            assertTrue(dupFile.isFile)
            assertEquals("secure drop", dupFile.readText())

            // Create FolderB and cut/move dupFile into FolderB
            val (folderB, _) = FileExplorerRepo.createFolder(root.absolutePath, "FolderB")
            val moveRes = FileExplorerRepo.copyOrMoveEntries(null, listOf(dupFile.absolutePath), folderB!!.absolutePath, cut = true)
            assertEquals(1, moveRes.okCount)
            assertFalse(dupFile.exists())
            val movedFile = File(folderB, "hello (1).txt")
            assertTrue(movedFile.isFile)

            // Guard against copying folder into itself
            val selfGuard = FileExplorerRepo.copyOrMoveEntries(null, listOf(folderA.absolutePath), folderA.absolutePath, cut = false)
            assertEquals(0, selfGuard.okCount)
            assertEquals(1, selfGuard.failedNames.size)

            // Rename movedFile
            val (renamed, renErr) = FileExplorerRepo.renameEntry(null, movedFile.absolutePath, "renamed.txt")
            assertNull(renErr)
            assertTrue(renamed!!.isFile)
            assertFalse(movedFile.exists())

            // Delete FolderA recursively
            val delRes = FileExplorerRepo.deleteEntries(null, listOf(folderA.absolutePath))
            assertEquals(1, delRes.okCount)
            assertFalse(folderA.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun linuxBreadcrumbs_keepDimmedForwardTrailWhenSteppingUp_andResetOnSiblingBranch() {
        val root = "/storage/emulated/0"
        val deep = "$root/Download/ProjectFiles/Docs"
        val parent = "$root/Download"
        val sibling = "$root/Download/SecureDrop"

        // Stepping up from deep -> parent keeps deep as dimmed forward trail
        val trailAfterUp = com.securedrop.app.ui.screens.nextBreadcrumbTrail(deep, parent)
        assertEquals(deep, trailAfterUp)

        val crumbs = com.securedrop.app.ui.screens.buildLinuxBreadcrumbs(root, parent, trailAfterUp)
        assertEquals(listOf("Память", "Download", "ProjectFiles", "Docs"), crumbs.map { it.label })
        assertEquals(listOf(false, true, false, false), crumbs.map { it.isCurrent })
        assertEquals(listOf(false, false, true, true), crumbs.map { it.isForwardDimmed })

        // Entering a sibling folder replaces the old dimmed trail
        val trailAfterSibling = com.securedrop.app.ui.screens.nextBreadcrumbTrail(trailAfterUp, sibling)
        assertEquals(sibling, trailAfterSibling)
        val siblingCrumbs = com.securedrop.app.ui.screens.buildLinuxBreadcrumbs(root, sibling, trailAfterSibling)
        assertEquals(listOf("Память", "Download", "SecureDrop"), siblingCrumbs.map { it.label })
        assertEquals(listOf(false, false, false), siblingCrumbs.map { it.isForwardDimmed })
    }

    @Test
    fun batchRename_templateReplaceOverlappingAndExternalCollision_areSafe() = runBlocking {
        val dir = Files.createTempDirectory("sd_batch_ren").toFile()
        try {
            // External unrelated file that must NOT be overwritten
            val extKeep = File(dir, "trip_01.jpg").apply { writeText("keep-me") }
            val f1 = File(dir, "IMG_100.jpg").apply { writeText("one") }
            val f2 = File(dir, "IMG_101.png").apply { writeText("two") }

            // Mode 1: Template + numbering (preserves extensions, avoids overwriting external trip_01.jpg)
            val plan = FileExplorerRepo.planBatchRename(
                paths = listOf(f1.absolutePath, f2.absolutePath),
                mode = BatchRenameMode.TEMPLATE,
                template = "trip"
            )
            assertEquals(listOf("trip_01.jpg", "trip_02.png"), plan.map { it.newName })
            val res = FileExplorerRepo.batchRenameEntries(null, plan)
            assertEquals(2, res.okCount)
            assertEquals("keep-me", extKeep.readText())
            assertEquals("one", File(dir, "trip_01 (1).jpg").readText())
            assertEquals("two", File(dir, "trip_02.png").readText())

            // Mode 2: Overlapping / cyclic swap (a.txt <-> b.txt)
            val fa = File(dir, "a.txt").apply { writeText("content-A") }
            val fb = File(dir, "b.txt").apply { writeText("content-B") }
            val swapPlan = listOf(
                BatchRenamePreviewItem(fa.absolutePath, "a.txt", "b.txt"),
                BatchRenamePreviewItem(fb.absolutePath, "b.txt", "a.txt")
            )
            val swapRes = FileExplorerRepo.batchRenameEntries(null, swapPlan)
            assertEquals(2, swapRes.okCount)
            assertEquals("content-B", File(dir, "a.txt").readText())
            assertEquals("content-A", File(dir, "b.txt").readText())

            // Mode 3: Find & Replace substring
            val r1 = File(dir, "OLD_report.pdf").apply { writeText("r1") }
            val r2 = File(dir, "OLD_notes.txt").apply { writeText("r2") }
            val repPlan = FileExplorerRepo.planBatchRename(
                paths = listOf(r1.absolutePath, r2.absolutePath),
                mode = BatchRenameMode.REPLACE,
                template = "",
                findText = "OLD_",
                replaceText = "NEW_"
            )
            val repRes = FileExplorerRepo.batchRenameEntries(null, repPlan)
            assertEquals(2, repRes.okCount)
            assertTrue(File(dir, "NEW_report.pdf").isFile)
            assertTrue(File(dir, "NEW_notes.txt").isFile)
        } finally {
            dir.deleteRecursively()
        }
    }
}
