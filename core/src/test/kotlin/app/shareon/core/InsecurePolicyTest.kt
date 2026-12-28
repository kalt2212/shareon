package app.shareon.core

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class InsecurePolicyTest {
    @Test fun explicitCleartextChoicesRequirePolicyPermission() {
        val deny = ConfigParser.parse(mapOf("allow_insecure_connections" to "false")).policy
        val allow = ConfigParser.parse(mapOf("allow_insecure_connections" to "true")).policy
        for (protocol in listOf(Protocol.FTP, Protocol.WEBDAV, Protocol.S3, Protocol.SMB)) {
            val conn = SmbConnection("fixture", "fixture", "nas.invalid", "", protocol = protocol, encrypt = false)
            assertNotNull(protocol.name, deny.rejection(conn))
            assertNull(protocol.name, allow.rejection(conn))
        }
    }
}
