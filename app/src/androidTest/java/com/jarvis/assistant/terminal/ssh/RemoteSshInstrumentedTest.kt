package com.jarvis.assistant.terminal.ssh

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jarvis.assistant.automation.tools.ArkitakToolCatalog
import com.jarvis.assistant.background.JarvisConversationService
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class RemoteSshInstrumentedTest {

    private lateinit var context: Context
    private val testAlias = "ci_emulator_host"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SshHostStore.getInstance(context).deleteHost(testAlias)
    }

    @After
    fun tearDown() {
        SshHostStore.getInstance(context).deleteHost(testAlias)
    }

    @Test
    fun encryptedHostStorePersistsAndStrictRiskGateBlocksBeforeSshConnect() = runBlocking {
        val decl = ArkitakToolCatalog.allDeclarations().firstOrNull {
            it.optString("name") == "run_remote_command"
        }
        assertNotNull(decl)
        assertTrue("run_remote_command" in JarvisConversationService.STRICT_OWNER_TOOLS)

        val kp = SshKeyGenerator.generateRsaKeyPair("arkitak@emulator")
        val socketAccepted = AtomicInteger(0)
        val dummySocket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val listenerThread = Thread {
            while (!dummySocket.isClosed) {
                try {
                    val client = dummySocket.accept()
                    socketAccepted.incrementAndGet()
                    client.close()
                } catch (_: Exception) {
                    break
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val store = SshHostStore.getInstance(context)
            assertTrue("Expected EncryptedSharedPreferences ready on real Android", store.isEncryptionReady)

            val saveRes = store.saveHost(
                SshHostProfile(
                    alias = testAlias,
                    hostname = "127.0.0.1",
                    port = dummySocket.localPort,
                    username = "arkitak",
                    authType = SshAuthType.KEY,
                    privateKeyPem = kp.privateKeyPem,
                    publicKeyOpenSsh = kp.publicKeyOpenSsh
                )
            )
            assertTrue(saveRes is SshCommandSanitizer.ValidationResult.Ok)

            // Read back through a fresh store instance backed by Android Keystore EncryptedSharedPreferences
            val reloaded = SshHostStore.createFreshForTest(context).getHost(testAlias)
            assertNotNull(reloaded)
            assertEquals("127.0.0.1", reloaded!!.hostname)
            assertEquals(kp.privateKeyPem, reloaded.privateKeyPem)
            assertFalse(reloaded.toSafeSummaryJson().toString().contains("BEGIN PRIVATE KEY"))

            // 1. Forbidden remote command is blocked BEFORE opening socket
            val forbidden = SshCommandRunner.runOnStoredHost(
                context = context,
                hostAlias = testAlias,
                command = "rm -rf /etc/ssh",
                confirmed = true
            )
            assertFalse(forbidden.success)
            assertTrue(forbidden.blockedByPolicy)
            assertFalse(forbidden.needsConfirmation)
            assertEquals(0, socketAccepted.get())

            // 2. Stricter remote confirmation rule blocks before opening socket
            val needsConfirm = SshCommandRunner.runOnStoredHost(
                context = context,
                hostAlias = testAlias,
                command = "systemctl restart nginx",
                confirmed = false
            )
            assertFalse(needsConfirm.success)
            assertTrue(needsConfirm.blockedByPolicy)
            assertTrue(needsConfirm.needsConfirmation)
            assertEquals(0, socketAccepted.get())
        } finally {
            runCatching { dummySocket.close() }
            runCatching { listenerThread.join(500L) }
        }
    }
}
