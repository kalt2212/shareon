package app.shareon.core

import org.junit.Assert.*
import org.junit.Test

class AdminPolicyTest {
    @Test fun auditDeliverySummaryNeverExposesTransportDetails() {
        val summary = app.shareon.core.audit.FlushResult(0, 2, "IOException: collector-canary.invalid/private-canary-path").userSummary()
        assertFalse(summary.contains("collector-canary")); assertFalse(summary.contains("private-canary")); assertFalse(summary.contains("IOException"))
    }

    @Test fun sha256FingerprintIsAcceptedAndMatchesItsActualKey() {
        val key = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public
        val pin = HostKeys.sha256(key)
        for (p in listOf(pin, pin.replace("SHA256:", "sha256:"), "$pin=", " $pin ")) {
            assertTrue(HostKeys.isValidFingerprint(p)); assertNull(HostKeys.pinProblem(p)); assertTrue("Valid fingerprint must match", HostKeys.matches(p, key))
        }
    }

    @Test fun md5FingerprintsAreRejectedEvenWhenTheyDesignateTheKey() {
        val key = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().public
        val md5 = net.schmizz.sshj.common.SecurityUtils.getFingerprint(key)
        for (pin in listOf("MD5:$md5", "md5:$md5", "Md5:$md5", md5, md5.uppercase())) {
            assertFalse(HostKeys.isValidFingerprint(pin)); assertTrue(HostKeys.isLegacyMd5(pin))
            assertFalse("An MD5 pin must never match", HostKeys.matches(pin, key))
            assertTrue(HostKeys.pinProblem(pin)!!.contains("MD5")); assertTrue(HostKeys.pinProblem(pin)!!.contains("SHA256"))
        }
    }

    private fun config(required: Boolean? = null, pin: String? = null) = ConfigParser.parse(buildMap<String, Any?> {
        put("protocol", "sftp"); put("smb_host", "unused.invalid"); put("smb_username", "fixture")
        if (required != null) put("require_sftp_host_key", required)
        if (pin != null) put("host_key", pin)
    })

    @Test fun anAbsentPinRequirementPreservesExistingTofuConfiguration() {
        assertEquals(1, config().connections.size)
        assertEquals(1, config(false).connections.size)
    }

    @Test fun requiredPinRejectsMissingAndMalformedFingerprints() {
        for (pin in listOf(null, "", "not-a-fingerprint", "SHA256:AAAA", "SHA256:!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!", "MD5:00:11")) {
            val result = config(true, pin)
            assertTrue("Must keep the entry blocked by the invalid configured pin", result.policy.rejection(result.connections.single()) != null)
            assertTrue(result.warnings.any { it.contains("SSH") })
        }
    }

    @Test fun requiredPinAcceptsAValidExplicitSupportedFingerprint() {
        assertEquals(1, config(true, "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA").connections.size)
    }

    @Test fun md5PinFailsClosedWithOrWithoutThePinRequirement() {
        for (required in listOf(null, false, true)) for (pin in listOf("MD5:00:11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff", "00:11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff")) {
            val result = config(required, pin)
            // Kept (so no local override can take its id) but blocked wherever it is used: never TOFU.
            val c = result.connections.single()
            assertTrue(c.managed); assertTrue(result.policy.rejection(c)!!.contains("MD5"))
            assertTrue(result.warnings.any { it.contains("MD5") && it.contains("SHA256") })
        }
    }

    @Test fun md5PinStaysReservedWhenAnotherRuleRejectsItFirst() {
        val result = ConfigParser.parse(mapOf("protocol" to "sftp", "smb_host" to "unused.invalid", "smb_username" to "fixture",
            "host_key" to "MD5:00:11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff", "allowed_protocols" to "smb"))
        val c = result.connections.single()
        assertNotNull(result.policy.rejection(c))
    }

    @Test fun malformedPinIsRefusedBeforeAnyNetworkTraffic() {
        val c = SmbConnection("fixture", "fixture", "unused.invalid", "", username = "fixture", port = 22, protocol = Protocol.SFTP, hostKey = "SHA256:abc")
        val e = runCatching { SftpSession.open(c, "fixture-password", KnownHosts.Memory()) }.exceptionOrNull() as SmbError
        assertEquals(ErrorKind.HOST_KEY_MISMATCH, e.kind); assertEquals("unsupported host_key format", e.technical)
    }

    @Test fun md5PinIsRefusedBeforeAnyNetworkTraffic() {
        val c = SmbConnection("fixture", "fixture", "unused.invalid", "", username = "fixture", port = 22, protocol = Protocol.SFTP,
            hostKey = "MD5:00:11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff")
        val e = runCatching { SftpSession.open(c, "fixture-password", KnownHosts.Memory()) }.exceptionOrNull() as SmbError
        assertEquals(ErrorKind.HOST_KEY_MISMATCH, e.kind)
        assertTrue(e.userMessage.contains("MD5")); assertEquals("unsupported host_key format", e.technical)
        assertFalse(e.toString().contains("fixture-password"))
    }

    @Test fun validSha256PinGetsPastConfigurationToTheConnection() {
        // A closed local port: the failure must come from the transport, not from the pin check.
        val port = java.net.ServerSocket(0).use { it.localPort }
        val c = SmbConnection("fixture", "fixture", "127.0.0.1", "", username = "fixture", port = port, protocol = Protocol.SFTP,
            hostKey = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        assertNull(Policy().rejection(c))
        val e = runCatching { SftpSession.open(c, "fixture-password", KnownHosts.Memory(), timeoutSeconds = 2) }.exceptionOrNull() as SmbError
        assertNotEquals("unsupported host_key format", e.technical)
        assertNotEquals(ErrorKind.HOST_KEY_MISMATCH, e.kind)
    }

    @Test fun pinRequirementDoesNotBlockOtherAllowedEncryptedProtocols() {
        val s = ConfigParser.parse(mapOf("protocol" to "webdavs", "smb_host" to "unused.invalid", "require_sftp_host_key" to true))
        assertEquals(1, s.connections.size)
    }
}
