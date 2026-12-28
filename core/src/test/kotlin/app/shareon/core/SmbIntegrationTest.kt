package app.shareon.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Runs against the local Samba test bench (architecture.md): SMB3 only, encryption REQUIRED,
 * NTLMv2 only — the same requirements Azure Files has from outside Azure.
 */
class SmbIntegrationTest {

    private fun env(name: String, default: String) = System.getenv("SMB_TEST_$name")?.takeIf { it.isNotEmpty() } ?: default
    private val host = env("HOST", "127.0.0.1")
    private val port = env("PORT", "445").toInt()
    private val conn = SmbConnection(
        id = "t", name = "bench", host = host, share = env("SHARE", "share1"), path = "docs",
        domain = env("DOMAIN", "AZURE"), username = env("USER", "cuentaazure"), port = port, encrypt = true, managed = true,
    )
    private val pw = env("PASSWORD", "Clave_Azure_123")
    private var session: SmbSession? = null

    @Before fun setUp() {
        L.es = true   // assertions use the Spanish texts
        val up = runCatching { Socket().use { it.connect(InetSocketAddress(host, port), 1000) } }.isSuccess
        assumeTrue("Samba test bench not running", up && System.getProperty("smb.test.enabled", "true") == "true")
    }

    @After fun tearDown() { session?.close() }

    private fun open() = SmbSession.open(conn, pw).also { session = it }

    @Test fun connectsWithSmb3Encryption() {
        val s = open()
        assertTrue("session must be encrypted", s.isEncrypted)
        assertTrue(s.dialect, s.dialect.startsWith("SMB_3"))
        println("dialect=${s.dialect} encrypted=${s.isEncrypted}")
    }

    @Test fun listsStartFolder() {
        val items = open().list("docs")
        val names = items.map { it.name }.toSet()
        assertTrue(names.containsAll(setOf("leeme.txt", "Informes")))
        assertTrue(items.first { it.name == "Informes" }.isDirectory)
        assertEquals(20, items.first { it.name == "leeme.txt" }.size)
    }

    @Test fun readsFile() {
        val out = ByteArrayOutputStream()
        open().download("docs/leeme.txt", out)
        assertEquals("hola desde el share\n", out.toString(Charsets.UTF_8))
        val pdf = ByteArrayOutputStream(); session!!.download("docs/Informes/q3.pdf", pdf)
        assertTrue(pdf.toString(Charsets.UTF_8).startsWith("%PDF"))
    }

    @Test fun uploadMkdirRenameDelete() {
        val s = open()
        val dir = "docs/test-android-${System.nanoTime()}"
        s.mkdir(dir)
        assertTrue(s.stat(dir).isDirectory)
        val data = "contenido subido ñ€".toByteArray()
        var lastProgress = 0L
        s.upload("$dir/subido.txt", ByteArrayInputStream(data), data.size.toLong()) { done, _ -> lastProgress = done; true }
        assertEquals(data.size.toLong(), lastProgress)
        try { s.upload("$dir/subido.txt", ByteArrayInputStream(data)); fail("must not overwrite") }
        catch (e: SmbError) { assertEquals(ErrorKind.ALREADY_EXISTS, e.kind) }
        val renamed = s.rename("$dir/subido.txt", "renombrado.txt")
        assertEquals("$dir/renombrado.txt", renamed)
        assertEquals(listOf("renombrado.txt"), s.list(dir).map { it.name })
        val back = ByteArrayOutputStream(); s.download(renamed, back)
        assertEquals("contenido subido ñ€", back.toString(Charsets.UTF_8))
        s.delete(s.stat(renamed))
        assertTrue(s.list(dir).isEmpty())
        s.mkdir("$dir/sub"); s.upload("$dir/sub/x.txt", ByteArrayInputStream(data))
        s.delete(s.stat(dir))   // recursive
        assertFalse(s.exists(dir))
    }

    @Test fun wrongPasswordIsMapped() {
        try { SmbSession.open(conn, "mala"); fail() } catch (e: SmbError) {
            assertEquals(ErrorKind.AUTH_FAILED, e.kind)
            assertEquals("Usuario o contraseña incorrectos.", e.userMessage)
        }
    }

    @Test fun badShareIsMapped() {
        try { SmbSession.open(conn.copy(share = "noexiste"), pw); fail() } catch (e: SmbError) {
            assertEquals(ErrorKind.SHARE_NOT_FOUND, e.kind)
        }
    }

    @Test fun closedPortIsMappedAsBlocked() {
        try { SmbSession.open(conn.copy(port = 4455), pw); fail() } catch (e: SmbError) {
            assertEquals(ErrorKind.PORT_BLOCKED, e.kind)
            assertTrue(e.userMessage.contains("445"))
        }
    }

    @Test fun unknownHostIsMapped() {
        try { SmbSession.open(conn.copy(host = "no-existe.invalid"), pw); fail() } catch (e: SmbError) {
            assertEquals(ErrorKind.HOST_NOT_FOUND, e.kind)
        }
    }

    @Test fun missingPasswordIsMapped() {
        try { SmbSession.open(conn, null); fail() } catch (e: SmbError) { assertEquals(ErrorKind.NO_PASSWORD, e.kind) }
    }

    @Test fun diagnosticsAllGreen() {
        val r = Diagnostics.run(conn, pw)
        r.steps.forEach { println("${if (it.ok) "OK " else "KO "} ${it.name}: ${it.detail} (${it.millis} ms)") }
        assertTrue(r.ok)
        assertEquals(6, r.steps.size)
        assertTrue(r.steps.first { it.name == "Carpeta compartida" }.detail.contains("cifrado SMB3: sí"))
    }

    @Test fun diagnosticsStopsAtBlockedPort() {
        val r = Diagnostics.run(conn.copy(port = 4455), pw, tcpTimeoutMs = 1000)
        assertFalse(r.ok)
        assertEquals(ErrorKind.PORT_BLOCKED, r.error!!.kind)
        assertEquals(2, r.steps.size)
    }

    @Test fun diagnosticsStopsAtAuth() {
        val r = Diagnostics.run(conn, "mala")
        assertEquals(ErrorKind.AUTH_FAILED, r.error!!.kind)
        assertEquals("Autenticación", r.steps.last().name)
    }

    // ---- hardening (ECC review) ------------------------------------------------------------------

    /** Second bench: same share on 127.0.0.1:4456 with `server smb encrypt = off`. */
    private val plainConn = conn.copy(id = "plain", port = 4456)
    private fun plainBenchUp() = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", 4456), 1000) } }.isSuccess

    @Test fun encryptionRequiredIsEnforcedNotJustOffered() {
        assumeTrue("plain Samba bench (4456) not running", plainBenchUp())
        try { SmbSession.open(plainConn, pw); fail("must refuse a clear-text session when smb_encrypt=true") }
        catch (e: SmbError) {
            assertEquals(ErrorKind.ENCRYPTION_UNSUPPORTED, e.kind)
            assertEquals(SmbErrors.message(ErrorKind.ENCRYPTION_UNSUPPORTED), e.userMessage)
        }
    }

    @Test fun clearTextIsAllowedOnlyWhenPolicySaysSo() {
        assumeTrue("plain Samba bench (4456) not running", plainBenchUp())
        SmbSession.open(plainConn.copy(encrypt = false), pw).use { s ->
            assertFalse(s.isEncrypted)
            assertTrue(s.list("docs").any { it.name == "leeme.txt" })
        }
    }

    @Test fun diagnosticsFailOnUnencryptedServerWhenEncryptionRequired() {
        assumeTrue("plain Samba bench (4456) not running", plainBenchUp())
        val r = Diagnostics.run(plainConn, pw)
        assertFalse(r.ok)
        assertEquals(ErrorKind.ENCRYPTION_UNSUPPORTED, r.error!!.kind)
        assertEquals("Carpeta compartida", r.steps.last().name)
        val ok = Diagnostics.run(plainConn.copy(encrypt = false), pw)
        assertTrue(ok.ok)
        assertTrue(ok.steps.first { it.name == "Carpeta compartida" }.detail.contains("cifrado SMB3: no"))
    }

    @Test fun traversalAndBadNamesAreRejectedBeforeTouchingTheServer() {
        val s = open()
        val e1 = runCatching { s.rename("docs/leeme.txt", "../fuera.txt") }.exceptionOrNull()
        assertTrue("$e1", e1 is IllegalArgumentException)
        val e2 = runCatching { s.mkdir("docs/..") }.exceptionOrNull()
        assertTrue("$e2", e2 is IllegalArgumentException)
        val e3 = runCatching { s.upload("docs/..", ByteArrayInputStream("x".toByteArray())) }.exceptionOrNull()
        assertTrue("$e3", e3 is IllegalArgumentException)
        // ".." segments in the middle are dropped, so an upload can never land above the share root.
        val dir = "docs/trav-${System.nanoTime()}"
        s.mkdir(dir)
        s.upload("../../$dir/ok.txt", ByteArrayInputStream("x".toByteArray()))
        assertEquals(listOf("ok.txt"), s.list(dir).map { it.name })
        s.delete(s.stat(dir))
    }

    @Test fun technicalDetailsNeverContainThePassword() {
        val r = Diagnostics.run(conn, "mala")
        r.steps.forEach { assertFalse(it.detail, it.detail.contains("mala")) }
        val e = runCatching { SmbSession.open(conn, "mala") }.exceptionOrNull() as SmbError
        assertFalse(e.technical.contains("mala"))
    }
}
