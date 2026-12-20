package com.appevol.agentsterm.testing

import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Audited repository paths that JVM unit tests are permitted to read or execute.
 *
 * Every entry here is cross-checked by `scripts/check_unit_test_io.py` against the Gradle `Test`
 * task `inputs` declarations so cached `testDebugUnitTest` runs always invalidate when these files
 * change.
 */
enum class RepoTestInput(val repoRelativePath: String) {
    CONTRACTS_WIRE_V1("contracts/wire-v1"),
    TLA_SPECS("specs/tla"),
    TLA_RUNNER_SCRIPT("scripts/run-tla-checks.sh"),
    DAEMON_BUILD_HASH_SCRIPT("scripts/daemon_build_hash.py"),
    APP_SNAPSHOTS("android/app/src/test/snapshots"),
    UI_MARKDOWN_SNAPSHOTS("android/ui/markdown/src/test/snapshots"),
}

data class ToolResult(val exitCode: Int, val output: String, val timedOut: Boolean = false)

/**
 * Isolated temporary directory sandbox for JVM unit tests.
 *
 * All path lookups reject absolute paths, `..` traversal, and symlinks whose canonical target
 * escapes [root].
 */
class TestSandbox private constructor(val root: File) : AutoCloseable {
    fun file(relativePath: String): File = resolveContained(root, relativePath)

    fun dir(relativePath: String): File = resolveContained(root, relativePath).apply { mkdirs() }

    fun createTempFile(prefix: String, suffix: String): File {
        val created = File.createTempFile(prefix, suffix, root)
        ensureContained(root, created)
        return created
    }

    fun runTool(
        tool: String,
        vararg args: String,
        cwd: File = root,
        env: Map<String, String> = emptyMap(),
        removeEnvPrefixes: Collection<String> = emptyList(),
        timeoutSeconds: Long = 60,
    ): ToolResult {
        require(tool.isNotBlank() && !tool.contains('/') && !tool.contains('\\')) {
            "Tool name must be a bare executable name, got '$tool'"
        }
        val canonicalCwd = cwd.canonicalFile
        ensureContained(root, canonicalCwd)
        val cmd = listOf(tool) + args
        val pb = ProcessBuilder(cmd).directory(canonicalCwd).redirectErrorStream(true)
        pb.environment().apply {
            if (removeEnvPrefixes.isNotEmpty()) {
                keys
                    .filter { key -> removeEnvPrefixes.any { key.startsWith(it) } }
                    .forEach(::remove)
            }
            putAll(env)
        }
        val proc = pb.start()
        val out = StringBuilder()
        val reader = Thread {
            proc.inputStream.bufferedReader().forEachLine { out.appendLine(it) }
        }
            .apply { start() }
        val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            reader.join(5_000)
            return ToolResult(exitCode = -1, output = out.toString(), timedOut = true)
        }
        reader.join(5_000)
        return ToolResult(exitCode = proc.exitValue(), output = out.toString())
    }

    override fun close() {
        root.deleteRecursively()
    }

    companion object {
        fun create(prefix: String): TestSandbox {
            val dir = Files.createTempDirectory(prefix).toFile().canonicalFile
            return TestSandbox(dir)
        }
    }
}

/**
 * Shared entrypoint for all JVM unit test filesystem and subprocess access.
 *
 * `scripts/check_unit_test_io.py` enforces that `android/**/src/test/**/*.kt` files do not use raw
 * `File(...)`, `java.nio.file.*`, file streams, `ProcessBuilder`, `Runtime.getRuntime()`,
 * `user.dir`, or `java.io.tmpdir` outside `:core-testing/src/main`.
 */
object TestIo {
    private val safeSpecNameRegex = Regex("^[A-Za-z0-9_]+$")
    private val safeToolNameRegex = Regex("^[A-Za-z0-9._-]+$")
    private val repoRoot: File by lazy { locateRepoRoot() }

    /** Canonical `java.io.tmpdir` root used to bound Robolectric/JUnit temp paths. */
    private fun tempRoot(): File =
        File(System.getProperty("java.io.tmpdir") ?: error("java.io.tmpdir is not set"))
            .canonicalFile

    /**
     * Resolves an allowlisted repository path, rejecting any relative path that escapes the
     * allowlisted entry via absolute paths, `..`, or symlinks.
     */
    fun repoFile(input: RepoTestInput, relativePath: String = ""): File {
        val base = File(repoRoot, input.repoRelativePath).canonicalFile
        ensureContained(repoRoot, base)
        return if (relativePath.isEmpty()) base else resolveContained(base, relativePath)
    }

    /**
     * Returns all existing `<module>/src/main/java/com/appevol/agentsterm` directories under
     * `android/` (bounded to the repo's 1- and 2-level module layout, skipping `build`/`.gradle`).
     *
     * Cross-checked by `scripts/check_unit_test_io.py` against `themeEncapsulationSourceDirs` on
     * `:app`'s `Test` tasks in `build.gradle.kts`.
     */
    fun themeEncapsulationMainSourceRoots(): List<File> {
        val androidDir = File(repoRoot, "android").canonicalFile
        val roots =
            androidDir
                .walkTopDown()
                .onEnter { dir -> dir.name != "build" && dir.name != ".gradle" }
                .maxDepth(10)
                .filter {
                    it.isDirectory &&
                        it.invariantSeparatorsPath.endsWith("src/main/java/com/appevol/agentsterm")
                }
                .map { it.canonicalFile }
                .onEach { ensureContained(androidDir, it) }
                .sortedBy { it.invariantSeparatorsPath }
                .toList()
        check(roots.isNotEmpty()) {
            "No main source roots found under ${androidDir.absolutePath}"
        }
        return roots
    }

    /**
     * Resolves a child path inside a temporary directory (such as Robolectric `context.filesDir`,
     * `context.cacheDir`, or JUnit `TemporaryFolder.root`). Rejects bases outside `java.io.tmpdir`
     * and child paths that escape [baseDir].
     */
    fun childWithin(baseDir: File, relativePath: String): File {
        val canonicalBase = baseDir.canonicalFile
        ensureContained(tempRoot(), canonicalBase)
        return resolveContained(canonicalBase, relativePath)
    }

    /** Resolves a single plain filename directly inside `java.io.tmpdir`. */
    fun tempFile(fileName: String): File {
        requirePlainFileName(fileName)
        return resolveContained(tempRoot(), fileName)
    }

    /** Creates a temporary file inside `java.io.tmpdir`. */
    fun newTempFile(prefix: String, suffix: String): File {
        val root = tempRoot()
        val created = File.createTempFile(prefix, suffix, root)
        ensureContained(root, created)
        return created
    }

    /**
     * Optional manual debug PNG dump gated on an environment variable. Only writes a plain filename
     * inside a directory rooted under `java.io.tmpdir`.
     */
    fun writeOptionalDumpPng(envVar: String, fileName: String, write: (OutputStream) -> Unit) {
        val dirRaw = System.getenv(envVar)?.takeIf { it.isNotBlank() } ?: return
        requirePlainFileName(fileName)
        val dir = File(dirRaw).canonicalFile
        ensureContained(tempRoot(), dir)
        dir.mkdirs()
        FileOutputStream(resolveContained(dir, fileName)).use(write)
    }

    fun hasTool(name: String): Boolean {
        if (!safeToolNameRegex.matches(name)) return false
        val code = runCatching {
            ProcessBuilder("sh", "-c", "command -v -- \"\$1\"", "_", name).start().waitFor()
        }
            .getOrDefault(-1)
        return code == 0
    }

    fun runRepoScript(
        input: RepoTestInput,
        vararg args: String,
        timeoutSeconds: Long = 120,
    ): ToolResult {
        val script = repoFile(input)
        check(script.isFile) { "Missing allowlisted script at ${script.absolutePath}" }
        val command =
            when (input) {
                RepoTestInput.DAEMON_BUILD_HASH_SCRIPT -> listOf("python3", script.path) + args
                RepoTestInput.TLA_RUNNER_SCRIPT -> listOf(script.path) + args
                else -> error("$input is not an executable script allowlist entry")
            }
        return runProcess(command, repoRoot, timeoutSeconds)
    }

    fun runTlc(
        tlaJarPath: String,
        specName: String,
        workDir: File,
        metaDir: File,
        timeoutSeconds: Long = 60,
    ): ToolResult {
        require(safeSpecNameRegex.matches(specName)) { "Invalid TLA spec name '$specName'" }
        val jarFile = File(tlaJarPath).canonicalFile
        require(jarFile.isFile && jarFile.name.endsWith(".jar")) {
            "Invalid TLA jar path '$tlaJarPath'"
        }
        val tmp = tempRoot()
        val canonicalWork = workDir.canonicalFile
        val canonicalMeta = metaDir.canonicalFile
        ensureContained(tmp, canonicalWork)
        ensureContained(tmp, canonicalMeta)
        val specDir = repoFile(RepoTestInput.TLA_SPECS)
        val cfgFile = repoFile(RepoTestInput.TLA_SPECS, "$specName.cfg")
        val tlaFile = repoFile(RepoTestInput.TLA_SPECS, "$specName.tla")
        val command =
            listOf(
                "java",
                "-XX:+UseParallelGC",
                "-DTLA-Library=${canonicalWork.path}:${specDir.path}",
                "-cp",
                jarFile.path,
                "tlc2.TLC",
                "-workers",
                "1",
                "-cleanup",
                "-metadir",
                canonicalMeta.path,
                "-config",
                cfgFile.path,
                tlaFile.path,
            )
        return runProcess(command, repoRoot, timeoutSeconds)
    }

    private fun runProcess(command: List<String>, cwd: File, timeoutSeconds: Long): ToolResult {
        val proc = ProcessBuilder(command).directory(cwd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread {
            proc.inputStream.bufferedReader().forEachLine { out.appendLine(it) }
        }
            .apply { start() }
        val finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            reader.join(5_000)
            return ToolResult(exitCode = -1, output = out.toString(), timedOut = true)
        }
        reader.join(5_000)
        return ToolResult(exitCode = proc.exitValue(), output = out.toString())
    }

    private fun locateRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate repository root containing settings.gradle.kts")
    }
}

private fun requirePlainFileName(name: String) {
    val hasSeparator = name.contains('/') || name.contains('\\')
    val isRelativeRef = name == "." || name == ".."
    if (name.isBlank() || isRelativeRef || hasSeparator) {
        throw SecurityException("Expected a plain file name without path separators, got '$name'")
    }
}

private fun resolveContained(baseDir: File, relativePath: String): File {
    if (relativePath.isBlank()) {
        throw SecurityException("Relative path must not be blank")
    }
    if (File(relativePath).isAbsolute) {
        throw SecurityException("Absolute paths are not allowed: '$relativePath'")
    }
    val canonicalBase = baseDir.canonicalFile
    val candidate = File(canonicalBase, relativePath).canonicalFile
    ensureContained(canonicalBase, candidate)
    return candidate
}

private fun ensureContained(baseDir: File, target: File) {
    val canonicalBase = baseDir.canonicalFile
    val canonicalTarget = target.canonicalFile
    if (
        canonicalTarget.path != canonicalBase.path &&
            !canonicalTarget.path.startsWith(canonicalBase.path + File.separator)
    ) {
        throw SecurityException(
            "Path '${canonicalTarget.path}' escapes allowed root '${canonicalBase.path}'",
        )
    }
}
