package com.appevol.agentsterm

import com.appevol.agentsterm.data.buildDaemonBootstrapCommand
import com.appevol.agentsterm.data.extractPairingUriFromOutput
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Runs the exact remote command the app sends over SSH ([buildDaemonBootstrapCommand]) against a
 * sandbox "VM" (temp HOME + local HTTP release server) to verify binary download, Ed25519 signature
 * verification, SHA-256 verification, pre-execution expected build hash check, idempotent
 * skip-download, atomic upgrade, and failure propagation.
 */
class BootstrapScriptE2ETest {
    private lateinit var tmp: File
    private lateinit var home: File
    private lateinit var releaseDir: File
    private lateinit var server: HttpServer
    private lateinit var assetName: String
    private lateinit var signingPrivKey: File
    private var signingPubkeySpkiB64 = ""
    private var port = 0
    private var releaseBaseUrl = ""
    private val binaryDownloads = AtomicInteger(0)

    private data class Run(val exit: Int, val output: String)

    private fun exec(
        dir: File,
        env: Map<String, String>,
        vararg cmd: String,
        timeoutSec: Long = 60,
    ): Run {
        val pb = ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true)
        pb.environment().apply {
            keys.filter { it.startsWith("AGENTSTERM_") }.forEach { remove(it) }
            putAll(env)
        }
        val proc = pb.start()
        val out = StringBuilder()
        val reader = Thread {
            proc.inputStream.bufferedReader().forEachLine { out.appendLine(it) }
        }
            .apply { start() }
        check(proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
            "timed out: ${cmd.joinToString(" ")}\n$out"
        }
        reader.join(5_000)
        return Run(proc.exitValue(), out.toString())
    }

    private fun hasTool(name: String): Boolean {
        val code = runCatching { ProcessBuilder("sh", "-c", "command -v $name").start().waitFor() }
        return code.getOrDefault(-1) == 0
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun signChecksumFile(shaFile: File, sigFile: File) {
        val payload = File(tmp, "sign-payload.bin")
        val sigBin = File(tmp, "sign-out.bin")
        payload.writeBytes(
            "agentsterm-release-sha256-v1\n".toByteArray(Charsets.UTF_8) + shaFile.readBytes(),
        )
        val res =
            exec(
                tmp,
                emptyMap(),
                "openssl",
                "pkeyutl",
                "-sign",
                "-inkey",
                signingPrivKey.path,
                "-rawin",
                "-in",
                payload.path,
                "-out",
                sigBin.path,
            )
        check(res.exit == 0) { "openssl sign failed: ${res.output}" }
        sigFile.writeText(Base64.getEncoder().encodeToString(sigBin.readBytes()) + "\n")
    }

    private fun publishBinary(
        versionLabel: String,
        exitCode: Int = 0,
        badChecksum: Boolean = false,
        badSignature: Boolean = false,
        omitSignature: Boolean = false,
        buildHash: String = "a".repeat(40),
        sentinelPath: String? = null,
    ) {
        val sentinelLine = if (sentinelPath != null) "touch \"$sentinelPath\"" else ""
        val script =
            """
            #!/usr/bin/env sh
            # AGENTSTERM_BUILD_HASH_V1:$buildHash:END
            $sentinelLine
            echo ">>> Fake daemon $versionLabel install args: $*"
            if [ "$exitCode" -ne 0 ]; then
              echo "ERROR: daemon failed health check" >&2
              exit $exitCode
            fi
            echo "agentsterm://connect?host=127.0.0.1&port=$port&token=tok_$versionLabel"
            exit 0
        """
                .trimIndent() + "\n"
        val bytes = script.toByteArray(Charsets.UTF_8)
        File(releaseDir, assetName).writeBytes(bytes)
        val sum = if (badChecksum) "0".repeat(64) else sha256Hex(bytes)
        val shaFile = File(releaseDir, "$assetName.sha256")
        val sigFile = File(releaseDir, "$assetName.sha256.sig")
        shaFile.writeText("$sum  $assetName\n")
        when {
            omitSignature -> sigFile.delete()
            badSignature ->
                sigFile.writeText(Base64.getEncoder().encodeToString(ByteArray(64)) + "\n")
            else -> signChecksumFile(shaFile, sigFile)
        }
    }

    @Before
    fun setUp() {
        assumeTrue(
            "Linux required",
            System.getProperty("os.name").orEmpty().contains("Linux", ignoreCase = true),
        )
        assumeTrue("needs sh and curl/wget", hasTool("sh") && (hasTool("curl") || hasTool("wget")))
        assumeTrue("needs sha256sum or shasum", hasTool("sha256sum") || hasTool("shasum"))
        assumeTrue("needs openssl", hasTool("openssl"))

        val archOut = exec(File("."), emptyMap(), "uname", "-m").output.trim()
        val arch =
            when (archOut) {
                "x86_64",
                "amd64" -> "x86_64"

                "aarch64",
                "arm64" -> "aarch64"

                else -> {
                    assumeTrue("Unsupported arch $archOut", false)
                    return
                }
            }
        assetName = "agentsterm-daemon-linux-$arch"

        tmp = kotlin.io.path.createTempDirectory("agentsterm-bootstrap-").toFile()
        home = File(tmp, "home").apply { mkdirs() }

        signingPrivKey = File(tmp, "test-signing.pem")
        val genRes =
            exec(
                tmp,
                emptyMap(),
                "openssl",
                "genpkey",
                "-algorithm",
                "ED25519",
                "-out",
                signingPrivKey.path,
            )
        check(genRes.exit == 0) { "openssl genpkey failed: ${genRes.output}" }
        val pubRes = exec(tmp, emptyMap(), "openssl", "pkey", "-in", signingPrivKey.path, "-pubout")
        check(pubRes.exit == 0) { "openssl pkey -pubout failed: ${pubRes.output}" }
        signingPubkeySpkiB64 =
            pubRes.output
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("-----") }
                .joinToString("")

        // Seed standard Ubuntu/Debian ~/.profile (which references unset $BASH_VERSION under dash)
        // plus a missing sourced file (like a stale `. "$HOME/.cargo/env"`), verifying POSIX
        // `command .` before `set -eu` never aborts bootstrap with exit 2.
        File(home, ".profile")
            .writeText(
                """
                if [ -n "${'$'}BASH_VERSION" ]; then
                    if [ -f "${'$'}HOME/.bashrc" ]; then
                        . "${'$'}HOME/.bashrc"
                    fi
                fi
                . "${'$'}HOME/.nonexistent-env"
                """
                    .trimIndent() + "\n",
            )
        releaseDir = File(tmp, "release").apply { mkdirs() }
        port = ServerSocket(0).use { it.localPort }

        server =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { ex ->
                    val name = ex.requestURI.path.trimStart('/')
                    val file = File(releaseDir, name)
                    if (!file.isFile) {
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                        return@createContext
                    }
                    if (name == assetName) {
                        binaryDownloads.incrementAndGet()
                    }
                    val bytes = file.readBytes()
                    ex.sendResponseHeaders(200, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                start()
            }
        releaseBaseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) server.stop(0)
        if (::tmp.isInitialized) tmp.deleteRecursively()
    }

    private fun bootstrap(
        expectedBuildHash: String = "",
        extraEnv: Map<String, String> = emptyMap(),
        allowInsecureHttpForTests: Boolean = true,
        baseUrl: String = releaseBaseUrl,
    ): Run {
        val cmd =
            buildDaemonBootstrapCommand(
                daemonPort = port,
                releaseBaseUrl = baseUrl,
                expectedBuildHash = expectedBuildHash,
                signingPublicKeySpkiB64 = signingPubkeySpkiB64,
                allowInsecureHttpForTests = allowInsecureHttpForTests,
            )
        val env = buildMap {
            put("HOME", home.path)
            put("PATH", "/usr/local/bin:/usr/bin:/bin")
            putAll(extraEnv)
        }
        return exec(home, env, "sh", "-c", cmd)
    }

    @Test
    fun downloadsVerifiesSkipsWhenCurrentAndUpgradesOnNewRelease() {
        val v1Hash = "1".repeat(40)
        val v2Hash = "2".repeat(40)
        publishBinary("v1", buildHash = v1Hash)
        val first = bootstrap(expectedBuildHash = v1Hash)
        assertEquals("first bootstrap failed:\n${first.output}", 0, first.exit)
        assertEquals(1, binaryDownloads.get())
        assertEquals("tok_v1", extractPairingUriFromOutput(first.output)?.second?.token)

        // Second run with same SHA-256 and matching expected hash skips downloading the binary.
        val second = bootstrap(expectedBuildHash = v1Hash)
        assertEquals("second bootstrap failed:\n${second.output}", 0, second.exit)
        assertEquals("should skip binary download when SHA-256 matches", 1, binaryDownloads.get())
        assertTrue(second.output.contains("already matches release SHA-256"))

        // Publishing v2 triggers a fresh download and atomic replacement.
        publishBinary("v2", buildHash = v2Hash)
        val third = bootstrap(expectedBuildHash = v2Hash)
        assertEquals("upgrade bootstrap failed:\n${third.output}", 0, third.exit)
        assertEquals(2, binaryDownloads.get())
        assertEquals("tok_v2", extractPairingUriFromOutput(third.output)?.second?.token)
    }

    @Test
    fun rejectsChecksumSignatureAndExpectedHashMismatchWithoutExecuting() {
        val goodHash = "a".repeat(40)
        val wrongHash = "b".repeat(40)
        publishBinary("good", buildHash = goodHash)
        assertEquals(0, bootstrap(expectedBuildHash = goodHash).exit)
        val installedBefore = File(home, ".agents-term/bin/agentsterm-daemon").readText()

        // 1. Checksum mismatch rejected without overwriting.
        publishBinary("corrupt", badChecksum = true, buildHash = goodHash)
        val mismatch = bootstrap(expectedBuildHash = goodHash)
        assertNotEquals("checksum mismatch must fail", 0, mismatch.exit)
        assertTrue(mismatch.output.contains("SHA-256 mismatch"))
        assertEquals(installedBefore, File(home, ".agents-term/bin/agentsterm-daemon").readText())

        // 2. Forged and missing Ed25519 signatures rejected without overwriting.
        publishBinary("forged", badSignature = true, buildHash = goodHash)
        val forged = bootstrap(expectedBuildHash = goodHash)
        assertEquals("forged signature must fail with exit 3", 3, forged.exit)
        assertTrue(forged.output.contains("Ed25519 signature verification failed"))
        assertEquals(installedBefore, File(home, ".agents-term/bin/agentsterm-daemon").readText())

        publishBinary("unsigned", omitSignature = true, buildHash = goodHash)
        val unsigned = bootstrap(expectedBuildHash = goodHash)
        assertEquals("missing signature must fail with exit 3", 3, unsigned.exit)
        assertEquals(installedBefore, File(home, ".agents-term/bin/agentsterm-daemon").readText())

        // 3. Signed binary with wrong embedded build hash rejected BEFORE execution!
        val sentinel = File(tmp, "pwned")
        publishBinary("wronghash", buildHash = wrongHash, sentinelPath = sentinel.path)
        val wrongHashRun = bootstrap(expectedBuildHash = goodHash)
        assertEquals("expected build hash mismatch must fail with exit 3", 3, wrongHashRun.exit)
        assertTrue(wrongHashRun.output.contains("build hash marker did not match"))
        assertFalse(
            "downloaded binary must NEVER be executed on build hash mismatch",
            sentinel.exists(),
        )
        assertEquals(installedBefore, File(home, ".agents-term/bin/agentsterm-daemon").readText())

        // 4. Runtime HTTP override rejected when allowInsecureHttpForTests = false and env flag
        // unset.
        val insecureRuntime =
            bootstrap(
                baseUrl = "https://example.invalid/releases",
                allowInsecureHttpForTests = false,
                extraEnv = mapOf("AGENTSTERM_RELEASE_BASE_URL" to releaseBaseUrl),
            )
        assertEquals("plain HTTP override without opt-in must fail", 3, insecureRuntime.exit)
        assertTrue(insecureRuntime.output.contains("HTTPS is required"))

        // 5. Unhealthy daemon exit code still propagates when verification passes.
        publishBinary("unhealthy", exitCode = 4, buildHash = goodHash)
        val unhealthy = bootstrap(expectedBuildHash = goodHash)
        assertEquals(4, unhealthy.exit)
        assertNotNull(unhealthy.output)
    }
}
