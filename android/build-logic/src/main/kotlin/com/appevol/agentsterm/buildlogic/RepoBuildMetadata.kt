package com.appevol.agentsterm.buildlogic

import java.io.File
import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.ProviderFactory

object RepoBuildMetadata {
    private val VERSION_LINE_REGEX = Regex("^\\s*version\\s*=(.*)$")
    private val MAJOR_MINOR_REGEX = Regex("^[0-9]+\\.[0-9]+$")
    private val PINNED_DAEMON_RELEASE_TAG_REGEX =
        Regex(".*/releases/download/(v[0-9]+\\.[0-9]+\\.[0-9]+-[0-9a-f]{7,40}(?:-preview)?)/?$")

    /** Reads the `version=<major>.<minor>` setting from the repo-root `VERSION` file. */
    fun readRepoMajorMinorVersion(providers: ProviderFactory, versionFile: RegularFile): String =
        providers
            .fileContents(versionFile)
            .asText
            .map { raw ->
                val values =
                    raw.lines().mapNotNull { line ->
                        VERSION_LINE_REGEX.matchEntire(line)?.groupValues?.get(1)?.trim()
                    }
                require(values.size == 1) {
                    "VERSION must set 'version=<major>.<minor>' exactly once"
                }
                require(MAJOR_MINOR_REGEX.matches(values[0])) {
                    "Invalid version '${values[0]}' in VERSION (expected <major>.<minor>)"
                }
                values[0]
            }
            .get()

    /** Computes the 40-char daemon build hash using [DaemonBuildHashValueSource]. */
    fun computeDaemonBuildHash(providers: ProviderFactory, daemonDir: Directory): String =
        providers
            .of(DaemonBuildHashValueSource::class.java) { spec ->
                spec.parameters.daemonDir.set(daemonDir)
            }
            .get()

    /** Extracts a pinned release tag from a GitHub Releases download base URL, if present. */
    fun extractPinnedDaemonReleaseTag(daemonReleaseBaseUrl: String): String? =
        PINNED_DAEMON_RELEASE_TAG_REGEX.matchEntire(daemonReleaseBaseUrl)?.groupValues?.get(1)

    /** Reads a PEM public key file and returns the stripped base64 SPKI payload. */
    fun readDaemonSigningPubkeySpkiB64(
        providers: ProviderFactory,
        pubkeyFile: RegularFile,
    ): String =
        providers
            .fileContents(pubkeyFile)
            .asText
            .get()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("-----") }
            .joinToString("")

    /**
     * Resolves the first non-blank value from a Gradle property, then an environment variable,
     * falling back to `null`.
     */
    fun Project.gradlePropOrEnv(propertyName: String, envName: String): String? =
        providers.gradleProperty(propertyName).orNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: providers.environmentVariable(envName).orNull?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * If [projectRoot] is a linked git worktree, resolves the main checkout directory from `.git`.
     */
    fun resolveMainWorktreeDir(projectRoot: File): File? {
        val dotGit = projectRoot.resolve(".git")
        if (!dotGit.isFile) return null
        val gitDirPath =
            dotGit
                .readLines()
                .firstOrNull { it.startsWith("gitdir:") }
                ?.removePrefix("gitdir:")
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
        val gitDir = projectRoot.resolve(gitDirPath).normalize()
        val commonDirFile = gitDir.resolve("commondir")
        val commonGitDir =
            if (commonDirFile.isFile) {
                val commonDirPath = commonDirFile.readText().trim()
                if (commonDirPath.isEmpty()) return null
                gitDir.resolve(commonDirPath).normalize()
            } else {
                gitDir
            }
        return commonGitDir.parentFile?.takeIf { it.isDirectory }
    }

    /**
     * Prefers `$rootDir/debug.keystore` (CI decodes DEBUG_KEYSTORE_BASE64 here), then the main
     * worktree's `debug.keystore` for linked git worktrees; returns `null` when neither exists.
     */
    fun resolveDebugKeystore(projectRoot: File): File? =
        listOfNotNull(
                projectRoot.resolve("debug.keystore"),
                resolveMainWorktreeDir(projectRoot)?.resolve("debug.keystore"),
            )
            .firstOrNull { it.isFile }
}
