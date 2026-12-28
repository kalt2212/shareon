package app.shareon.core.smoke

import app.shareon.core.ConfigParser
import app.shareon.core.Diagnostics
import app.shareon.core.SmbSession
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Release smoke test: run on the JVM after R8 shrinking with the app's proguard rules, to prove the
 * keep rules do not break smbj / BouncyCastle. Not referenced by the app, so R8 drops it from the APK.
 * args: host port domain user password share
 */
object SmokeMain {
    @JvmStatic fun main(args: Array<String>) {
        val (host, port, domain, user, pw, share) = args.toList().let { listOf(it[0], it[1], it[2], it[3], it[4], it[5]) }.let { Six(it) }
        val state = ConfigParser.parse(mapOf(
            "smb_host" to "smb://$host:$port/$share/docs", "smb_domain" to domain, "smb_username" to user, "smb_password" to pw,
        ))
        val conn = state.connections.single()
        if (args.getOrNull(6) == "expect-refuse") {
            // Server without encryption + smb_encrypt=true (default): the session must be refused after R8 too.
            val err = runCatching { SmbSession.open(conn, conn.password).close() }.exceptionOrNull()
            check(err is app.shareon.core.SmbError && err.kind == app.shareon.core.ErrorKind.ENCRYPTION_UNSUPPORTED) { "clear-text session was NOT refused: $err" }
            println("REFUSED OK: ${err.userMessage}")
            return
        }
        val r = Diagnostics.run(conn, conn.password)
        r.steps.forEach { println("${if (it.ok) "OK" else "KO"} ${it.name}: ${it.detail.substringBefore('\n')}") }
        check(r.ok) { "diagnostics failed" }
        SmbSession.open(conn, conn.password).use { s ->
            check(s.isEncrypted) { "not encrypted" }
            println("dialect=${s.dialect} encrypted=${s.isEncrypted}")
            val dir = "docs/r8-smoke-${System.nanoTime()}"
            s.mkdir(dir)
            s.upload("$dir/a.txt", ByteArrayInputStream("r8 ok".toByteArray()))
            val renamed = s.rename("$dir/a.txt", "b.txt")
            val out = ByteArrayOutputStream(); s.download(renamed, out)
            check(out.toString(Charsets.UTF_8) == "r8 ok")
            println("list=" + s.list("docs").map { it.name }.sorted())
            s.delete(s.stat(dir))
            check(!s.exists(dir))
        }
        println("SMOKE OK")
    }

    private class Six(l: List<String>) {
        val a = l[0]; val b = l[1]; val c = l[2]; val d = l[3]; val e = l[4]; val f = l[5]
        operator fun component1() = a; operator fun component2() = b.toInt(); operator fun component3() = c
        operator fun component4() = d; operator fun component5() = e; operator fun component6() = f
    }
}
