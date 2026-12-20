package com.appevol.agentsterm.testing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TestIoTest {
    @Test
    fun sandboxContainsFilesAndRejectsTraversalOrAbsolutePaths() {
        TestSandbox.create("test-io-sandbox-").use { sandbox ->
            val nested = sandbox.file("sub/data.txt")
            nested.parentFile?.mkdirs()
            nested.writeText("ok")
            assertEquals("ok", sandbox.file("sub/data.txt").readText())

            assertThrowsSecurity { sandbox.file("../escape.txt") }
            assertThrowsSecurity { sandbox.file("sub/../../escape.txt") }
            assertThrowsSecurity { sandbox.file("/etc/passwd") }
            assertThrowsSecurity { sandbox.dir("../escape-dir") }
        }
    }

    @Test
    fun sandboxRejectsSymlinkEscapingRoot() {
        TestSandbox.create("test-io-symlink-").use { sandbox ->
            val outside = TestIo.newTempFile("test-io-outside-", ".txt")
            try {
                outside.writeText("secret")
                val link = sandbox.file("escape-link")
                val res = sandbox.runTool("ln", "-s", outside.absolutePath, link.absolutePath)
                if (res.exitCode == 0) {
                    assertThrowsSecurity { sandbox.file("escape-link") }
                }
            } finally {
                outside.delete()
            }
        }
    }

    @Test
    fun childWithinRejectsExternalBaseAndTraversal() {
        TestSandbox.create("test-io-child-").use { sandbox ->
            val child = TestIo.childWithin(sandbox.root, "cache/item.bin")
            assertTrue(child.path.startsWith(sandbox.root.canonicalPath))
            assertThrowsSecurity { TestIo.childWithin(sandbox.root, "../outside") }
            assertThrowsSecurity { TestIo.childWithin(sandbox.root, "/etc/hosts") }
        }
        val repoContracts = TestIo.repoFile(RepoTestInput.CONTRACTS_WIRE_V1)
        assertThrowsSecurity { TestIo.childWithin(repoContracts, "client_requests.json") }
    }

    @Test
    fun tempFileRejectsPathSeparatorsAndTraversal() {
        val f = TestIo.tempFile("agents-term-unit-check.zip")
        assertEquals("agents-term-unit-check.zip", f.name)
        assertThrowsSecurity { TestIo.tempFile("../escape.zip") }
        assertThrowsSecurity { TestIo.tempFile("sub/file.zip") }
        assertThrowsSecurity { TestIo.tempFile("/tmp/file.zip") }
    }

    @Test
    fun repoFileResolvesAllowlistedInputsAndRejectsEscape() {
        val contracts = TestIo.repoFile(RepoTestInput.CONTRACTS_WIRE_V1)
        assertTrue(contracts.isDirectory)
        assertTrue(
            TestIo.repoFile(RepoTestInput.CONTRACTS_WIRE_V1, "client_requests.json").isFile,
        )
        assertThrowsSecurity { TestIo.repoFile(RepoTestInput.CONTRACTS_WIRE_V1, "../README.md") }
        assertThrowsSecurity { TestIo.repoFile(RepoTestInput.CONTRACTS_WIRE_V1, "/etc/passwd") }
    }

    @Test
    fun themeEncapsulationRootsDiscoverRepoModules() {
        val roots = TestIo.themeEncapsulationMainSourceRoots()
        assertTrue(roots.isNotEmpty())
        assertTrue(
            roots.any {
                it.invariantSeparatorsPath.endsWith(
                    "android/app/src/main/java/com/appevol/agentsterm",
                )
            },
        )
        assertTrue(
            roots.any {
                it.invariantSeparatorsPath.endsWith(
                    "android/release-e2e/src/main/java/com/appevol/agentsterm",
                )
            },
        )
    }

    @Test
    fun hasToolRejectsShellMetacharacters() {
        assertFalse(TestIo.hasTool("sh; echo pwned"))
        assertFalse(TestIo.hasTool("../sh"))
    }

    @Test
    fun sandboxClosesAndDeletesDirectory() {
        val root =
            TestSandbox.create("test-io-close-").use { sandbox ->
                sandbox.file("a.txt").writeText("bye")
                assertTrue(sandbox.root.isDirectory)
                sandbox.root
            }
        assertFalse(root.exists())
    }

    private fun assertThrowsSecurity(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue("Expected SecurityException", threw)
    }
}
