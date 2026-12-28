package app.shareon

import app.shareon.core.*
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

internal fun File.digest(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { java.security.DigestInputStream(it, digest).copyTo(java.io.OutputStream.nullOutputStream()) }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Loopback only. Deliberately acknowledges short files with 226. */
internal class FtpStorageServer(
    val version: String? = "TLSv1.3",
    val limits: List<Int> = emptyList(),
    val missingSize: Boolean = false,
    val slow: Boolean = false,
    val holdOpen: Boolean = false,
    val denyRename: Boolean = false,
    val malformedSize: Boolean = false,
    val strictDelay: Long? = null,
    val delayedReply: String? = null,
    val rejectFirstStore: Boolean = false,
    val rejectOverwrite: Boolean = false,
    val listing: String? = null,
    val unixList: Boolean = false,
    val unreadableDirectory: String? = null,
    val interruptedList: Boolean = false,
    val finalNegative: Int? = null,
    val directoryListing: ((String) -> String?)? = null,
    @Volatile var extraRows: String? = null,
    val hierarchy: Boolean = false,
    val base: String = "",
    val mlst: ((String) -> String?)? = null,
    val onSize: ((String) -> Unit)? = null,
    val beforeListing: ((String) -> Unit)? = null,
    val hideDot: Boolean = false,
    val rejectDelete: Boolean = false,
    val resetUpload: Boolean = false,
    val changedStage: Boolean = false,
) : AutoCloseable {
    private companion object { val tls by lazy { ProfileDavFixture() } }
    val root = Files.createTempDirectory("ftp-test").toFile()
    private fun listen() = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 15000 }
    private val listener = listen()
    private val passive = listen()
    val conn = SmbConnection("fixture", "fixture", "127.0.0.1", base, port = listener.localPort,
        protocol = if (version == null) Protocol.FTP else Protocol.FTPS, managed = true)
    private val previous = HttpsURLConnection.getDefaultHostnameVerifier()
    private val sockets = CopyOnWriteArrayList<Socket>()
    val transfers = CopyOnWriteArrayList<Long>()
    val lateReply = java.util.concurrent.CountDownLatch(1)
    val requests = CopyOnWriteArrayList<String>()
    val commands = CopyOnWriteArrayList<String>()
    @Volatile private var failure: Throwable? = null

    fun open(): FtpSession {
        // OpenJDK's default verifier rejects direct calls. Use OkHttp's strict verifier as in TlsFixtures.
        HttpsURLConnection.setDefaultHostnameVerifier(okhttp3.OkHttpClient().hostnameVerifier)
        val state = ManagedState(listOf(conn), Policy(), emptySet(), emptyList(), true, emptyMap())
        return FtpSession.open(conn, null, if (holdOpen || delayedReply != null) 1 else 10,
            if (version == null) null else tls.trust(state, conn))
    }

    private fun secure(socket: Socket): Socket {
        if (version == null) return socket
        return (tls.server.socketFactory.createSocket(socket, conn.host, socket.port, true) as SSLSocket).apply {
            useClientMode = false
            enabledProtocols = arrayOf(version)
            startHandshake()
            check(session.protocol == version)
        }
    }

    private val worker = thread(isDaemon = true, name = "ftp-storage") {
        try {
            var socket = listener.accept().also { sockets += it; it.soTimeout = 15000 }
            var reader = socket.getInputStream().bufferedReader()
            fun reply(s: String) = socket.getOutputStream().apply { write((s + "\r\n").toByteArray()); flush() }
            var source: File? = null
            var refused = false
            fun respond(phase: String, line: String) {
                if (delayedReply == phase) {
                    Thread.sleep(1400)
                    try { reply(line) } finally { lateReply.countDown() }
                } else reply(line)
            }
            reply("220 ready")
            while (!listener.isClosed) {
                val line = reader.readLine() ?: break
                val verb = line.substringBefore(' ')
                val arg = line.substringAfter(' ', "").removePrefix("-a ")
                val file = if (hierarchy) {
                    File(root, arg.trimStart('/')).also { check(it.toPath().normalize().startsWith(root.toPath())) }
                } else File(root, line.substringAfterLast('/').substringAfter(' '))
                commands += verb
                requests += line
                when (verb) {
                    "AUTH" -> {
                        reply("234 TLS")
                        socket = secure(socket)
                        reader = socket.getInputStream().bufferedReader()
                    }
                    "USER" -> reply("230 login")
                    "PBSZ", "PROT", "TYPE", "NOOP" -> reply("200 OK")
                    "PWD" -> reply("257 \"/\"")
                    "MLST" -> {
                        val row = if (arg == "/PATH_MARK") "type=dir; /PATH_MARK" else mlst?.invoke(arg)
                        if (row == null) reply("502 unsupported") else reply("250-Listing\r\n $row\r\n250 End")
                    }
                    "SIZE" -> when {
                        missingSize || !file.isFile -> reply("550 REPLY_MARK")
                        malformedSize -> reply("213 -1 REPLY_MARK")
                        else -> {
                            onSize?.invoke(file.name)
                            respond("SIZE", "213 ${file.length()}")
                        }
                    }
                    "PASV" -> reply("227 Passive (127,0,0,1,${passive.localPort / 256},${passive.localPort % 256})")
                    "SYST" -> reply("215 UNIX Type: L8")
                    "MLSD", "LIST", "RETR", "STOR" -> {
                        if (verb == "MLSD" && unixList || verb == "STOR" && rejectFirstStore && !refused) {
                            passive.accept().close()
                            if (verb == "STOR") refused = true
                            reply(if (verb == "STOR") "550 permission denied REPLY_MARK" else "502 use LIST")
                            continue
                        }
                        val unreadable = (verb == "LIST" || verb == "MLSD") && arg == unreadableDirectory
                        val rows = if (unreadable) "" else if (verb == "LIST" && directoryListing != null) {
                            directoryListing.invoke(line.substringAfter(' ').removePrefix("-a "))
                        } else listing
                        if (verb == "LIST" && directoryListing != null && rows == null) {
                            passive.accept().close()
                            reply("550 unavailable")
                            continue
                        }
                        reply("150 data")
                        val plain = passive.accept().also { sockets += it; it.soTimeout = 10000 }
                        if (verb == "STOR" && strictDelay != null) {
                            receiveStrictUpload(tls.server, checkNotNull(version), plain, file, strictDelay)
                            transfers += file.length()
                            reply("226 REPLY_MARK")
                            continue
                        }
                        val data = secure(plain)
                        if (verb == "MLSD" || verb == "LIST") {
                            data.use {
                                beforeListing?.invoke(arg)
                                if (rows != null) {
                                    if (rows.isNotEmpty()) it.getOutputStream().write((rows + "\r\n").toByteArray())
                                    return@use
                                }
                                if (extraRows != null) it.getOutputStream().write((extraRows + "\r\n").toByteArray())
                                val parent = if (hierarchy) file else root
                                val entries = parent.listFiles()!!.sortedBy { it.name }
                                for (f in entries) {
                                    if (hideDot && !line.startsWith("LIST -a ") && f.name.startsWith(".")) continue
                                    if (unixList) {
                                        val bits = if (f.isDirectory) "drwxr-xr-x" else "-rw-r--r--"
                                        it.getOutputStream().write("$bits 1 user group ${f.length()} Dec 14 17:00 ${f.name}\r\n".toByteArray())
                                        continue
                                    }
                                    val type = when {
                                        changedStage && f.name.removePrefix(".").startsWith("shareon-ftp-") -> "unknown"
                                        f.isDirectory -> "dir"
                                        else -> "file"
                                    }
                                    it.getOutputStream().write("type=$type;size=${f.length()};modify=20261214170000; ${f.name}\r\n".toByteArray())
                                }
                            }
                        } else {
                            val limit = if (limits.isEmpty()) Int.MAX_VALUE else limits[transfers.size % limits.size]
                            val upload = verb == "STOR"
                            val input = if (upload) data.getInputStream() else file.inputStream()
                            val out = if (upload) file.outputStream() else data.getOutputStream()
                            val buffer = ByteArray(65536)
                            var saved = 0L
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                val count = minOf(n.toLong(), limit - saved).toInt()
                                out.write(buffer, 0, count)
                                saved += count
                                if (slow) Thread.sleep(1)
                            }
                            if (upload) out.close() else input.close()
                            transfers += saved
                            if (resetUpload && upload) {
                                plain.setSoLinger(true, 0)
                                plain.close()
                            } else if (!holdOpen) data.close()
                            if (finalNegative != null && transfers.size == 1) {
                                reply("$finalNegative REPLY_MARK")
                                continue
                            }
                            println("$version $verb 226 bytes=$saved sha256=${file.digest()} slow=$slow")
                        }
                        if (verb == "LIST" && interruptedList) {
                            reply("426 interrupted\r\n226 abort complete")
                            continue
                        }
                        if (unreadable) {
                            reply("226 Transfer done (but failed to open directory)")
                            continue
                        }
                        respond(if (verb == "STOR" || verb == "RETR") "226" else verb, "226 REPLY_MARK")
                    }
                    "RMD" -> reply(if (file.isDirectory && file.delete()) "250 removed" else "550 failed")
                    "DELE" -> reply(if (!rejectDelete && file.delete()) "250 removed" else "550 absent")
                    "RNFR" -> { source = file; respond("RNFR", "350 ready") }
                    "RNTO" -> respond("RNTO", if (!denyRename && !(rejectOverwrite && file.exists()) && source!!.renameTo(file)) "250 moved" else "550 failed")
                    "QUIT" -> { reply("221 bye"); socket.close(); break }
                    else -> reply("502 unsupported")
                }
            }
        } catch (e: Exception) { if (!listener.isClosed && !holdOpen && delayedReply == null) failure = e }
    }

    override fun close() {
        HttpsURLConnection.setDefaultHostnameVerifier(previous)
        listener.close()
        passive.close()
        sockets.forEach { it.close() }
        worker.join(3000)
        check(!worker.isAlive)
        root.deleteRecursively()
        failure?.let { throw it }
    }
}
