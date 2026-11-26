package com.jarvis.assistant.terminal.ssh

import kotlinx.coroutines.runBlocking
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.PublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real loopback SSH2 integration tests: runs ARKITAK's [SshCommandRunner] (JSch client)
 * against an in-process Apache Mina SSHD server bound to 127.0.0.1.
 */
class SshRunnerIntegrationTest {

    private lateinit var sshd: SshServer
    private lateinit var authorizedKeyPair: GeneratedSshKeyPair
    private val serverExecCount = AtomicInteger(0)

    @Before
    fun setUp() {
        serverExecCount.set(0)
        authorizedKeyPair = SshKeyGenerator.generateRsaKeyPair("arkitak@test")
        val expectedPubKey = decodeOpenSshRsa(authorizedKeyPair.publicKeyOpenSsh)

        sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider()
            publickeyAuthenticator = PublickeyAuthenticator { username, key, _ ->
                username == "arkitak" && keysEqual(expectedPubKey, key)
            }
            passwordAuthenticator = PasswordAuthenticator { username, password, _ ->
                username == "passuser" && password == "correct-horse-battery"
            }
            setCommandFactory { _, cmd ->
                FakeSshCommand(cmd, serverExecCount)
            }
        }
        sshd.start()
    }

    @After
    fun tearDown() {
        runCatching { sshd.stop(true) }
    }

    @Test
    fun `executes real keypair SSH command over loopback and pins host fingerprint via TOFU`() = runBlocking {
        var pinnedFingerprint = ""
        val profile = SshHostProfile(
            alias = "local-key",
            hostname = "127.0.0.1",
            port = sshd.port,
            username = "arkitak",
            authType = SshAuthType.KEY,
            privateKeyPem = authorizedKeyPair.privateKeyPem,
            publicKeyOpenSsh = authorizedKeyPair.publicKeyOpenSsh,
            trustOnFirstUse = true
        )

        val res = SshCommandRunner.execute(
            profile = profile,
            rawCommand = "uname -a",
            onPinFingerprint = { fp -> pinnedFingerprint = fp }
        )

        assertTrue("Expected keypair SSH command success: ${res.message}", res.success)
        assertEquals(0, res.exitCode)
        assertTrue(res.output.contains("Linux arkitak-sshd"))
        assertTrue(pinnedFingerprint.startsWith("SHA256:"))
        assertEquals(pinnedFingerprint, res.pinnedFingerprint)
        assertEquals(1, serverExecCount.get())

        // Subsequent request using pinned fingerprint also succeeds cleanly
        val resPinned = SshCommandRunner.execute(
            profile = profile.copy(knownHostFingerprint = pinnedFingerprint, trustOnFirstUse = false),
            rawCommand = "uptime"
        )
        assertTrue(resPinned.success)
        assertTrue(resPinned.output.contains("up 12 days"))
        assertEquals(2, serverExecCount.get())
    }

    @Test
    fun `executes password auth command and redacts leaked secrets in stdout`() = runBlocking {
        val profile = SshHostProfile(
            alias = "local-pass",
            hostname = "127.0.0.1",
            port = sshd.port,
            username = "passuser",
            authType = SshAuthType.PASSWORD,
            password = "correct-horse-battery",
            trustOnFirstUse = true
        )

        val res = SshCommandRunner.execute(
            profile = profile,
            rawCommand = "env_dump_secret"
        )

        assertTrue(res.success)
        assertFalse("Secret token must be redacted: ${res.output}", res.output.contains("1234567890abcdefghijklmnop"))
        assertFalse("Password must be redacted: ${res.output}", res.output.contains("top_secret_pw"))
        assertTrue(res.output.contains("[REDACTED]"))
    }

    @Test
    fun `blocks MITM host key fingerprint mismatch before execution`() = runBlocking {
        val profile = SshHostProfile(
            alias = "pinned-wrong",
            hostname = "127.0.0.1",
            port = sshd.port,
            username = "arkitak",
            authType = SshAuthType.KEY,
            privateKeyPem = authorizedKeyPair.privateKeyPem,
            knownHostFingerprint = "SHA256:WRONG_FINGERPRINT_1234567890",
            trustOnFirstUse = false
        )

        val res = SshCommandRunner.execute(profile = profile, rawCommand = "uname -a")

        assertFalse(res.success)
        assertEquals(0, serverExecCount.get())
    }

    @Test
    fun `enforces strict SshRiskPolicy gate BEFORE connecting to server`() = runBlocking {
        val profile = SshHostProfile(
            alias = "risk-gate",
            hostname = "127.0.0.1",
            port = sshd.port,
            username = "arkitak",
            authType = SshAuthType.KEY,
            privateKeyPem = authorizedKeyPair.privateKeyPem,
            trustOnFirstUse = true
        )

        // Forbidden remote command never reaches SSH server even with confirmed=true
        val forbiddenRes = SshCommandRunner.execute(
            profile = profile,
            rawCommand = "rm -rf /etc/ssh",
            confirmed = true
        )
        assertFalse(forbiddenRes.success)
        assertTrue(forbiddenRes.blockedByPolicy)
        assertFalse(forbiddenRes.needsConfirmation)
        assertEquals(0, serverExecCount.get())

        // Stricter remote command requires explicit confirmation before touching server
        val unconfirmedRes = SshCommandRunner.execute(
            profile = profile,
            rawCommand = "systemctl restart nginx",
            confirmed = false
        )
        assertFalse(unconfirmedRes.success)
        assertTrue(unconfirmedRes.blockedByPolicy)
        assertTrue(unconfirmedRes.needsConfirmation)
        assertEquals(0, serverExecCount.get())

        // Once owner explicitly passes confirmed=true, command reaches server and executes
        val confirmedRes = SshCommandRunner.execute(
            profile = profile,
            rawCommand = "systemctl restart nginx",
            confirmed = true
        )
        assertTrue("Expected confirmed command to run: ${confirmedRes.message}", confirmedRes.success)
        assertEquals(1, serverExecCount.get())
        assertTrue(confirmedRes.output.contains("restarted:nginx"))
    }

    private fun keysEqual(a: PublicKey, b: PublicKey): Boolean =
        a is RSAPublicKey && b is RSAPublicKey &&
            a.modulus == b.modulus && a.publicExponent == b.publicExponent

    private fun decodeOpenSshRsa(openSsh: String): PublicKey {
        val parts = openSsh.trim().split(Regex("\\s+"))
        val raw = Base64.getDecoder().decode(parts[1])
        var offset = 0
        fun readChunk(): ByteArray {
            val len = ((raw[offset].toInt() and 0xFF) shl 24) or
                ((raw[offset + 1].toInt() and 0xFF) shl 16) or
                ((raw[offset + 2].toInt() and 0xFF) shl 8) or
                (raw[offset + 3].toInt() and 0xFF)
            offset += 4
            val chunk = raw.copyOfRange(offset, offset + len)
            offset += len
            return chunk
        }
        val algo = String(readChunk(), Charsets.US_ASCII)
        require(algo == "ssh-rsa")
        val exponent = BigInteger(1, readChunk())
        val modulus = BigInteger(1, readChunk())
        return KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(modulus, exponent))
    }

    private class FakeSshCommand(
        private val cmd: String,
        private val execCount: AtomicInteger
    ) : Command {
        private var out: OutputStream? = null
        private var err: OutputStream? = null
        private var callback: ExitCallback? = null

        override fun setInputStream(inputStream: InputStream?) = Unit
        override fun setOutputStream(out: OutputStream?) { this.out = out }
        override fun setErrorStream(err: OutputStream?) { this.err = err }
        override fun setExitCallback(callback: ExitCallback?) { this.callback = callback }

        override fun start(channel: ChannelSession?, env: Environment?) {
            execCount.incrementAndGet()
            val (exit, stdout, stderr) = when (cmd.trim()) {
                "uname -a" -> Triple(0, "Linux arkitak-sshd 6.6.0-ci x86_64\n", "")
                "uptime" -> Triple(0, " 10:00:00 up 12 days,  1 user,  load average: 0.01\n", "")
                "env_dump_secret" -> Triple(
                    0,
                    "token=ghp_1234567890abcdefghijklmnopqrstuvwxyz\npassword=top_secret_pw\n",
                    ""
                )
                "systemctl restart nginx" -> Triple(0, "restarted:nginx\n", "")
                else -> Triple(0, "ran:$cmd\n", "")
            }
            if (stdout.isNotEmpty()) {
                out?.write(stdout.toByteArray(Charsets.UTF_8))
                out?.flush()
            }
            if (stderr.isNotEmpty()) {
                err?.write(stderr.toByteArray(Charsets.UTF_8))
                err?.flush()
            }
            callback?.onExit(exit)
        }

        override fun destroy(channel: ChannelSession?) = Unit
    }
}
