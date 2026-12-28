package app.shareon.core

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
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Runs the same file operations against local SFTP (2222), FTP (2121), FTPS (2990, self-signed) and WebDAV
 * (8088) servers, user ana / s3creto, each with docs/leeme.txt. Skipped when the bench is not running.
 * SFTP_TEST_FP (optional) = the server key fingerprint printed by ssh-keygen -l.
 */
class MultiProtocolIntegrationTest {

    /** Assertions compare against the Spanish texts: pin the UI language. */
    @Before fun spanish() { L.es = true }

    private fun up(port: Int) = runCatching { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) } }.isSuccess

    private fun conn(p: Protocol, port: Int, password: String = "s3creto") =
        SmbConnection("t-${p.key}", p.label, "127.0.0.1", "", username = "ana", port = port, protocol = p) to password

    private fun exercise(s: RemoteSession, marker: String) {
        val root = s.list("").map { it.name }
        assertTrue("$marker root: $root", "docs" in root)
        val docs = s.list("docs")
        assertTrue(docs.any { it.name == "leeme.txt" && !it.isDirectory && it.size > 0 })
        val out = ByteArrayOutputStream()
        s.download("docs/leeme.txt", out)
        assertEquals("hola desde $marker", out.toString(Charsets.UTF_8))

        val dir = "prueba-${System.nanoTime()}"
        s.mkdir(dir)
        try { s.mkdir(dir); fail("mkdir twice") } catch (e: SmbError) { assertEquals(ErrorKind.ALREADY_EXISTS, e.kind) }
        val data = ByteArray(700_000) { (it % 251).toByte() }
        var last = 0L
        assertEquals(data.size.toLong(), s.upload("$dir/a b ñ.bin", ByteArrayInputStream(data), data.size.toLong(), progress = { d, _ -> last = d; true }))
        assertEquals(data.size.toLong(), last)
        try { s.upload("$dir/a b ñ.bin", ByteArrayInputStream(data)); fail("no overwrite") } catch (e: SmbError) { assertEquals(ErrorKind.ALREADY_EXISTS, e.kind) }
        assertEquals(data.size.toLong(), s.stat("$dir/a b ñ.bin").size)
        val renamed = s.rename("$dir/a b ñ.bin", "renombrado.bin")
        assertFalse(s.exists("$dir/a b ñ.bin")); assertTrue(s.exists(renamed))
        val back = ByteArrayOutputStream(); s.download(renamed, back)
        assertTrue(data.contentEquals(back.toByteArray()))
        s.mkdir("$dir/sub")
        s.upload("$dir/sub/x.txt", ByteArrayInputStream("x".toByteArray()))
        s.delete(s.stat(dir).copy(isDirectory = true))   // recursive
        assertFalse(s.exists(dir))
        try { s.list("no-existe") ; fail("list missing") } catch (e: SmbError) { assertEquals(ErrorKind.NOT_FOUND, e.kind) }
    }

    @Test fun sftp() {
        assumeTrue("SFTP bench not running", up(2222))
        val known = KnownHosts.Memory()
        val (c, pw) = conn(Protocol.SFTP, 2222)
        Remote.open(c, pw, known).use { s -> assertTrue(s.isEncrypted); exercise(s, "sftp") }
        val seen = known.get("127.0.0.1:2222")!!
        System.getenv("SFTP_TEST_FP")?.let { assertEquals(it, seen) }   // same format as ssh-keygen -l

        // Pinned right key works; pinned wrong key and changed key are refused before the password is sent.
        Remote.open(c.copy(hostKey = seen), pw, KnownHosts.Memory()).close()
        try { Remote.open(c.copy(hostKey = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"), pw, KnownHosts.Memory()); fail("pin") }
        catch (e: SmbError) { assertEquals(ErrorKind.HOST_KEY_MISMATCH, e.kind) }
        val changed = KnownHosts.Memory().apply { put("127.0.0.1:2222", "SHA256:otraclave") }
        try { Remote.open(c, pw, changed); fail("tofu") } catch (e: SmbError) { assertEquals(ErrorKind.HOST_KEY_MISMATCH, e.kind) }
        try { Remote.open(c, "mala", known); fail("auth") } catch (e: SmbError) { assertEquals(ErrorKind.AUTH_FAILED, e.kind) }
        assertTrue(Diagnostics.run(c, pw, knownHosts = known).ok)
    }

    /** SFTP_TEST_KEYS = folder with id_ed25519 (no passphrase) and id_rsa_enc (passphrase "frase secreta"). */
    @Test fun sftpWithKeys() {
        assumeTrue("SFTP bench not running", up(2222))
        val dir = System.getenv("SFTP_TEST_KEYS"); assumeTrue("SFTP_TEST_KEYS not set", dir != null)
        val ed = java.io.File(dir, "id_ed25519").readText()
        val rsa = java.io.File(dir, "id_rsa_enc").readText()
        val c = conn(Protocol.SFTP, 2222).first
        val known = KnownHosts.Memory()
        Remote.open(c, Credentials(privateKey = ed), known).use { assertTrue(it.list("").any { e -> e.name == "docs" }) }
        Remote.open(c, Credentials(password = "frase secreta", privateKey = rsa), known).close()
        // Managed key delivered in the connection itself.
        Remote.open(c.copy(privateKey = ed), Credentials(), known).close()
        try { Remote.open(c, Credentials(privateKey = rsa), known); fail("needs passphrase") }
        catch (e: SmbError) { assertEquals(ErrorKind.NO_PASSWORD, e.kind) }
        try { Remote.open(c, Credentials(password = "otra", privateKey = rsa), known); fail("bad passphrase") }
        catch (e: SmbError) { assertEquals(ErrorKind.BAD_KEY, e.kind) }
        try { Remote.open(c, Credentials(privateKey = "-----BEGIN NADA-----\nxx\n-----END NADA-----"), known); fail("garbage") }
        catch (e: SmbError) { assertTrue(e.kind == ErrorKind.NO_PASSWORD || e.kind == ErrorKind.BAD_KEY) }
        assertTrue(Diagnostics.run(c, null, knownHosts = known, creds = Credentials(privateKey = ed)).ok)
    }

    @Test fun ftp() {
        assumeTrue("FTP bench not running", up(2121))
        val (c, pw) = conn(Protocol.FTP, 2121)
        Remote.open(c, pw, KnownHosts.Memory()).use { s -> assertFalse(s.isEncrypted); exercise(s, "ftp") }
        try { Remote.open(c, "mala", KnownHosts.Memory()); fail("auth") } catch (e: SmbError) { assertEquals(ErrorKind.AUTH_FAILED, e.kind) }
        assertTrue(Diagnostics.run(c, pw).ok)
    }

    @Test fun ftpsRejectsUntrustedCertificate() {
        assumeTrue("FTPS bench not running", up(2990))
        val (c, pw) = conn(Protocol.FTPS, 2990)
        try { Remote.open(c, pw, KnownHosts.Memory()).close(); fail("self-signed certificate accepted") }
        catch (e: SmbError) { assertEquals(e.technical, ErrorKind.CERTIFICATE, e.kind) }
    }

    /** S3 bench: moto_server on :9000 (any keys are accepted, bucket "datos" is created here). */
    @Test fun s3() {
        assumeTrue("S3 bench not running", up(9000))
        val base = SmbConnection("s3", "S3", "127.0.0.1", "", username = "AKIDEXAMPLE", port = 9000,
            protocol = Protocol.S3, encrypt = false, domain = "eu-west-1")
        val pw = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"
        // Create the bucket and the fixture with the same signer the app uses.
        okhttp3.OkHttpClient().newCall(okhttp3.Request.Builder().url("http://127.0.0.1:9000/datos").put(ByteArray(0).toRequestBody()).build()).execute().close()
        Remote.open(base, pw, KnownHosts.Memory()).use { root ->
            assertTrue(root.list("").any { it.name == "datos" && it.isDirectory })
        }
        val c = base.copy(share = "datos")
        Remote.open(c, pw, KnownHosts.Memory()).use { s ->
            if (!s.exists("docs/leeme.txt")) { s.mkdir("docs"); s.upload("docs/leeme.txt", ByteArrayInputStream("hola desde s3".toByteArray())) }
            exercise(s, "s3")
            // Multipart path: unknown size.
            val big = ByteArray(20 * 1024 * 1024 + 123) { (it % 7).toByte() }
            assertEquals(big.size.toLong(), s.upload("grande.bin", ByteArrayInputStream(big), -1))
            val back = ByteArrayOutputStream(); s.download("grande.bin", back)
            assertTrue(big.contentEquals(back.toByteArray()))
            s.delete(s.stat("grande.bin"))
            // Folder rename moves every key under the prefix.
            s.mkdir("a"); s.upload("a/x.txt", ByteArrayInputStream("x".toByteArray()))
            s.rename("a", "b")
            assertTrue(s.exists("b/x.txt")); assertFalse(s.exists("a/x.txt"))
            s.delete(s.stat("b"))
        }
        try { Remote.open(c.copy(share = "no-existe"), pw, KnownHosts.Memory()); fail("bucket") }
        catch (e: SmbError) { assertEquals(ErrorKind.SHARE_NOT_FOUND, e.kind) }
        assertTrue(Diagnostics.run(c, pw).ok)
    }

    @Test fun webdavDigest() {
        assumeTrue("WebDAV digest bench not running", up(8089))
        val (c, pw) = conn(Protocol.WEBDAV, 8089)
        Remote.open(c, pw, KnownHosts.Memory()).use { s -> exercise(s, "dav") }
        try { Remote.open(c, "mala", KnownHosts.Memory()); fail("auth") } catch (e: SmbError) { assertEquals(ErrorKind.AUTH_FAILED, e.kind) }
    }

    @Test fun webdav() {
        assumeTrue("WebDAV bench not running", up(8088))
        val (c, pw) = conn(Protocol.WEBDAV, 8088)
        Remote.open(c, pw, KnownHosts.Memory()).use { s -> exercise(s, "dav") }
        try { Remote.open(c, "mala", KnownHosts.Memory()); fail("auth") } catch (e: SmbError) { assertEquals(ErrorKind.AUTH_FAILED, e.kind) }
        try { Remote.open(c.copy(share = "no/existe"), pw, KnownHosts.Memory()); fail("base") } catch (e: SmbError) { assertEquals(ErrorKind.NOT_FOUND, e.kind) }
        assertTrue(Diagnostics.run(c, pw).ok)
    }
}
