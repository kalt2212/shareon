package app.shareon.core

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.Closeable
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/** Synthetic keys remain in memory; only public certificates/trust anchors are saved in the run directory. */
internal object TlsMaterial {
    enum class Kind { GOOD, UNTRUSTED, WRONG_NAME, EXPIRED, DNS_ONLY }
    private val password = "synthetic-tls-fixture".toCharArray()
    private val now = System.currentTimeMillis()
    private val day = 86_400_000L
    private val random = SecureRandom()
    private fun key() = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val rootKey = key()
    private val otherRootKey = key()
    private fun cert(subject: String, pair: KeyPair, issuer: String, signing: KeyPair, ca: Boolean, names: Array<GeneralName>, expired: Boolean = false): X509Certificate {
        val builder = JcaX509v3CertificateBuilder(X500Name(issuer), BigInteger(120, random),
            Date(now - 7 * day), Date(if (expired) now - day else now + 30 * day), X500Name(subject), pair.public)
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(ca))
        builder.addExtension(Extension.keyUsage, true, KeyUsage(if (ca) KeyUsage.keyCertSign or KeyUsage.cRLSign else KeyUsage.digitalSignature or KeyUsage.keyEncipherment))
        if (!ca) {
            builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
            builder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(names))
        }
        return JcaX509CertificateConverter().getCertificate(builder.build(JcaContentSignerBuilder("SHA256withRSA").build(signing.private)))
    }
    private val rootName = "CN=Shareon Synthetic TLS Root"
    private val otherRootName = "CN=Shareon Untrusted Synthetic Root"
    val root = cert(rootName, rootKey, rootName, rootKey, true, emptyArray())
    val otherRoot = cert(otherRootName, otherRootKey, otherRootName, otherRootKey, true, emptyArray())
    private data class ServerMaterial(val key: KeyPair, val leaf: X509Certificate, val issuer: X509Certificate)
    private val servers = Kind.entries.associateWith { kind ->
        val pair = key()
        val names = when (kind) {
            Kind.WRONG_NAME -> arrayOf(GeneralName(GeneralName.dNSName, "wrong.invalid"))
            Kind.DNS_ONLY -> arrayOf(GeneralName(GeneralName.dNSName, "localhost"))
            else -> arrayOf(GeneralName(GeneralName.dNSName, "localhost"), GeneralName(GeneralName.iPAddress, "127.0.0.1"))
        }
        val untrusted = kind == Kind.UNTRUSTED
        ServerMaterial(pair, cert("CN=TLS Fixture Leaf", pair, if (untrusted) otherRootName else rootName,
            if (untrusted) otherRootKey else rootKey, false, names, kind == Kind.EXPIRED), if (untrusted) otherRoot else root)
    }
    val dir: File = System.getProperty("shareon.tls.artifacts")?.let(::File)
        ?: java.nio.file.Files.createTempDirectory("shareon-tls-tests-").toFile()
    private var previousVerifier: HostnameVerifier? = null
    private val changedProperties = mutableListOf<String>()

    fun install() {
        dir.mkdirs()
        root.checkValidity(Date(now))
        check(servers.getValue(Kind.EXPIRED).leaf.notAfter.before(Date(now)))
        val store = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("synthetic-ca-only", root) }
        check(store.size() == 1 && !store.isKeyEntry("synthetic-ca-only"))
        val file = File(dir, "public-test-anchors.p12")
        file.outputStream().use { store.store(it, password) }
        File(dir, "public-ca.cer").writeBytes(root.encoded)
        servers.forEach { (kind, s) -> File(dir, "public-leaf-${kind.name}.cer").writeBytes(s.leaf.encoded) }
        val properties = mapOf("javax.net.ssl.trustStore" to file.absolutePath,
            "javax.net.ssl.trustStoreType" to "PKCS12", "javax.net.ssl.trustStorePassword" to String(password))
        check(properties.keys.none { System.getProperties().containsKey(it) }) { "Test process already has TLS trust overrides; no real values read" }
        properties.forEach { (k, v) -> System.setProperty(k, v); changedProperties += k }
        previousVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        // OpenJDK's default verifier directly returns false (HttpsURLConnection normally validates elsewhere).
        // Use the existing strict OkHttp verifier, never a permissive test double, and restore it after this class.
        val verifier = Class.forName("okhttp3.internal.tls.OkHostnameVerifier").getField("INSTANCE").get(null) as HostnameVerifier
        HttpsURLConnection.setDefaultHostnameVerifier(verifier)
    }
    fun restore() {
        previousVerifier?.let {
            HttpsURLConnection.setDefaultHostnameVerifier(it)
            check(HttpsURLConnection.getDefaultHostnameVerifier() === it)
        }
        changedProperties.forEach(System::clearProperty)
        check(changedProperties.none { System.getProperties().containsKey(it) })
        changedProperties.clear()
    }
    fun context(kind: Kind): SSLContext {
        val s = servers.getValue(kind)
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null); setKeyEntry("synthetic-leaf", s.key.private, password, arrayOf(s.leaf, s.issuer)) }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, password) }
        return SSLContext.getInstance("TLS").apply { init(km.keyManagers, null, random) }
    }
    fun observe(label: String, details: String) { File(dir, "$label.txt").writeText(details + "\n") }
}

internal class TlsHttpFixture(
    kind: TlsMaterial.Kind?,
    private val redirect: String? = null,
    private val s3: Boolean = false,
    private val tlsVersion: String? = null,
) : Closeable {
    private val context = kind?.let(TlsMaterial::context)
    private val listener = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
    val port get() = listener.localPort
    val attempts = AtomicInteger()
    val completed = AtomicInteger()
    val requests = AtomicInteger()
    val sessions = Collections.synchronizedSet(mutableSetOf<List<Byte>>())
    val firstApplicationBytes = AtomicInteger()
    val thirdClosed = java.util.concurrent.CountDownLatch(1)
    private val active = Collections.synchronizedList(mutableListOf<Socket>())
    private val worker = Thread({
        while (!listener.isClosed) {
            try {
                val plain = listener.accept().also { it.soTimeout = 4000; active += it }
                val socket = if (context == null) plain else {
                    attempts.incrementAndGet()
                    (context.socketFactory.createSocket(plain, "127.0.0.1", plain.port, true) as SSLSocket).apply {
                        useClientMode = false
                        tlsVersion?.let { enabledProtocols = arrayOf(it) }
                        soTimeout = 4000
                        startHandshake()
                        if (tlsVersion == "TLSv1.2") sessions.add(session.id.toList())
                        completed.incrementAndGet()
                        active += this
                    }
                }
                socket.use {
                    val stream = it.getInputStream()
                    val initial = stream.read()
                    if (initial < 0) return@use
                    firstApplicationBytes.incrementAndGet()
                    val input = stream.bufferedReader(Charsets.UTF_8)
                    val first = initial.toChar() + input.readLine()
                    var contentLength = 0
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", true)) contentLength = line.substringAfter(':').trim().toInt()
                    }
                    repeat(contentLength) { input.read() }
                    check(first.startsWith(if (s3) "GET " else "PROPFIND "))
                    requests.incrementAndGet()
                    val body = if (s3) "<ListAllMyBucketsResult><Buckets/></ListAllMyBucketsResult>" else """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response><d:response><d:href>/fixture.txt</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>7</d:getcontentlength></d:prop></d:propstat></d:response></d:multistatus>"""
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    val status = if (s3) "200 OK" else if (redirect == null) "207 Multi-Status" else "302 Found"
                    val headers = "HTTP/1.1 $status\r\nConnection: close\r\nContent-Type: application/xml\r\nContent-Length: ${bytes.size}\r\n" +
                        (redirect?.let { "Location: $it\r\n" } ?: "") + "\r\n"
                    it.getOutputStream().apply { write(headers.toByteArray()); write(bytes); flush() }
                }
            } catch (e: Exception) { if (!listener.isClosed) TlsMaterial.observe("http-last-server-event-$port", e.javaClass.simpleName) }
            finally { if (attempts.get() >= 3) thirdClosed.countDown() }
        }
    }, "shareon-synthetic-http").apply { isDaemon = true; start() }
    override fun close() { listener.close(); synchronized(active) { active.forEach { runCatching { it.close() } } }; worker.join(5000); check(!worker.isAlive) }
}

internal class FtpsFixture(
    control: TlsMaterial.Kind,
    private val data: TlsMaterial.Kind = control,
    private val acceptAuth: Boolean = true,
    private val acceptProt: Boolean = true,
    private val dataTlsVersion: String? = null,
) : Closeable {
    private val controlContext = TlsMaterial.context(control)
    private val dataContext = if (data == control) controlContext else TlsMaterial.context(data)
    val dataSessions = Collections.synchronizedSet(mutableSetOf<List<Byte>>())
    val thirdDataClosed = java.util.concurrent.CountDownLatch(1)
    private val listener = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
    val port get() = listener.localPort
    val controlAttempts = AtomicInteger()
    val controlCompleted = AtomicInteger()
    val dataAttempts = AtomicInteger()
    val dataCompleted = AtomicInteger()
    val received = AtomicInteger()
    val commands = Collections.synchronizedList(mutableListOf<String>())
    private val active = Collections.synchronizedList(mutableListOf<Socket>())
    @Volatile private var dataListener: ServerSocket? = null
    val payload = "fixture".toByteArray()
    private val worker = Thread({
        try {
            var socket: Socket = listener.accept().also { active += it; it.soTimeout = 4000 }
            var reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
            var writer = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
            fun reply(line: String) { writer.write(line + "\r\n"); writer.flush() }
            reply("220 Synthetic FTPS fixture")
            while (!listener.isClosed) {
                val line = reader.readLine() ?: break
                val verb = line.substringBefore(' ').uppercase()
                val arg = line.substringAfter(' ', "")
                commands += if (verb == "PROT") "PROT $arg" else verb
                when (verb) {
                    "AUTH" -> {
                        if (!acceptAuth) { reply("500 TLS unavailable in fixture"); continue }
                        reply("234 Begin TLS")
                        controlAttempts.incrementAndGet()
                        socket = (controlContext.socketFactory.createSocket(socket, "127.0.0.1", socket.port, true) as SSLSocket).apply {
                            useClientMode = false; soTimeout = 4000; active += this; startHandshake(); controlCompleted.incrementAndGet()
                        }
                        reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                        writer = socket.getOutputStream().bufferedWriter(Charsets.UTF_8)
                    }
                    "USER", "PASS" -> reply("230 Anonymous synthetic session")
                    "PBSZ" -> reply("200 PBSZ accepted")
                    "PROT" -> reply(if (acceptProt && arg == "P") "200 Private data accepted" else "500 Private data unavailable")
                    "TYPE" -> reply("200 Binary mode")
                    "PWD" -> reply("257 \"/\" fixture root")
                    "NOOP" -> reply("200 OK")
                    "MLST" -> reply("250-Listing\r\n type=file;size=${payload.size}; ${arg.substringAfterLast('/')}\r\n250 End")
                    "SIZE" -> reply("213 ${payload.size}")
                    "RNFR" -> reply("350 Rename pending")
                    "RNTO" -> reply("250 Renamed")
                    "EPSV", "PASV" -> {
                        if (dataTlsVersion == null || dataListener == null) {
                            dataListener?.close()
                            dataListener = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
                        }
                        val p = dataListener!!.localPort
                        reply(if (verb == "EPSV") "229 Entering Extended Passive Mode (|||$p|)" else "227 Entering Passive Mode (127,0,0,1,${p / 256},${p % 256})")
                    }
                    "RETR", "STOR" -> {
                        reply("150 Starting private data")
                        try {
                            val plain = dataListener!!.accept().also { active += it; it.soTimeout = 4000 }
                            dataAttempts.incrementAndGet()
                            val tls = (dataContext.socketFactory.createSocket(plain, "127.0.0.1", plain.port, true) as SSLSocket).apply {
                                useClientMode = false
                                dataTlsVersion?.let { enabledProtocols = arrayOf(it) }
                                soTimeout = 4000
                                active += this
                                startHandshake()
                                if (dataTlsVersion == "TLSv1.2") dataSessions.add(session.id.toList())
                                dataCompleted.incrementAndGet()
                            }
                            tls.use { if (verb == "RETR") it.getOutputStream().apply { write(payload); flush() } else received.addAndGet(it.getInputStream().readBytes().size) }
                            reply("226 Transfer complete")
                        } catch (e: Exception) {
                            TlsMaterial.observe("ftps-data-server-event-$port", e.javaClass.simpleName)
                            reply("426 Data transfer aborted")
                        } finally {
                            if (dataAttempts.get() >= 3) thirdDataClosed.countDown()
                        }
                    }
                    "QUIT" -> { reply("221 Bye"); break }
                    else -> reply("502 Unsupported fixture command")
                }
            }
        } catch (e: Exception) { if (!listener.isClosed) TlsMaterial.observe("ftps-control-server-event-$port", e.javaClass.simpleName) }
    }, "shareon-synthetic-ftps").apply { isDaemon = true; start() }
    override fun close() { listener.close(); dataListener?.close(); synchronized(active) { active.forEach { runCatching { it.close() } } }; worker.join(5000); check(!worker.isAlive) }
}
