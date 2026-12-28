package app.shareon.core.cloud

import app.shareon.core.Protocol
import app.shareon.core.RemoteSession
import app.shareon.core.SmbConnection
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

object Cloud {
    /** Opens a session and checks the account with one cheap call (lists the root). */
    fun open(conn: SmbConnection, tokens: AccessTokens): RemoteSession {
        val s: RemoteSession = when (conn.protocol) {
            Protocol.DROPBOX -> DropboxSession(conn, tokens)
            Protocol.ONEDRIVE -> OneDriveSession(conn, tokens)
            Protocol.BOX -> BoxSession(conn, tokens)
            Protocol.GDRIVE -> GoogleDriveSession(conn, tokens)
            else -> error("not a cloud protocol: ${conn.protocol}")
        }
        try { s.stat("") } catch (e: Exception) { s.close(); throw e }
        return s
    }
}

/** The signed-in account (e-mail or login), shown next to the connection. Null when the provider does not say. */
object CloudAccount {
    fun name(protocol: Protocol, tokens: AccessTokens): String? = runCatching {
        val http = CloudHttp(tokens, { code, _ -> CloudHttp.defaultKind(code) })
        try {
            fun get(url: String) = http.json(Request.Builder().url(url).get().build(), "account")
            fun JsonObject?.s(k: String) = (this?.get(k) as? JsonPrimitive)?.content
            when (protocol) {
                Protocol.DROPBOX -> http.json(Request.Builder().url("https://api.dropboxapi.com/2/users/get_current_account")
                    .post("null".toRequestBody("application/json".toMediaType())).build(), "account").s("email")
                Protocol.ONEDRIVE -> get("https://graph.microsoft.com/v1.0/me").let { it.s("mail") ?: it.s("userPrincipalName") }
                Protocol.BOX -> get("https://api.box.com/2.0/users/me").s("login")
                Protocol.GDRIVE -> (get("https://www.googleapis.com/drive/v3/about?fields=user")["user"] as? JsonObject).s("emailAddress")
                else -> null
            }
        } finally { http.close() }
    }.getOrNull()
}
