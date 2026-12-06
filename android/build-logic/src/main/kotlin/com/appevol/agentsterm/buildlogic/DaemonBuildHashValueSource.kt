package com.appevol.agentsterm.buildlogic

import java.io.File
import java.security.MessageDigest
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters

/**
 * Computes the exact 40-char AGENTSTERM_BUILD_HASH produced by `daemon/build.rs` and
 * `scripts/daemon_build_hash.py` in a configuration-cache-safe ValueSource so Gradle tracks changes
 * to daemon sources without spawning external processes.
 */
abstract class DaemonBuildHashValueSource : ValueSource<String, DaemonBuildHashValueSource.Params> {
    interface Params : ValueSourceParameters {
        val daemonDir: DirectoryProperty
    }

    override fun obtain(): String {
        val manifestDir = parameters.daemonDir.get().asFile.canonicalFile
        if (!manifestDir.isDirectory) return ""

        val inputsFile = File(manifestDir, BUILD_HASH_INPUTS_FILE)
        require(inputsFile.isFile) { "Missing ${inputsFile.path}" }

        val entries = mutableListOf(BUILD_HASH_INPUTS_FILE to inputsFile)
        for (rawLine in inputsFile.readLines(Charsets.UTF_8)) {
            val rel = rawLine.trim()
            if (rel.isEmpty() || rel.startsWith("#")) continue
            val file = File(manifestDir, rel.replace('/', File.separatorChar))
            if (file.isFile) {
                entries += rel to file
            }
        }
        val srcDir = File(manifestDir, "src")
        if (srcDir.isDirectory) {
            collectFiles(srcDir, "src", entries)
        }
        entries.sortBy { it.first }

        val digest = MessageDigest.getInstance("SHA-256")
        for ((rel, file) in entries) {
            digest.update(rel.toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            digest.update(file.readBytes())
            digest.update(0.toByte())
        }
        return digest.digest().joinToString("") { "%02x".format(it) }.take(40)
    }

    companion object {
        private const val BUILD_HASH_INPUTS_FILE = "build-hash-inputs.txt"

        private fun collectFiles(
            dir: File,
            prefix: String,
            out: MutableList<Pair<String, File>>,
        ) {
            val children = dir.listFiles()?.sortedBy { it.name }.orEmpty()
            for (child in children) {
                val rel = "$prefix/${child.name}"
                if (child.isDirectory) {
                    collectFiles(child, rel, out)
                } else if (child.isFile) {
                    out += rel to child
                }
            }
        }
    }
}
