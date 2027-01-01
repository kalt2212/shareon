package app.shareon.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConfigParserTest {

    /** Assertions compare against the Spanish texts: pin the UI language. */
    @Before fun spanish() { L.es = true }

    @Test fun emptyConfigGivesDefaults() {
        val s = ConfigParser.parse(emptyMap())
        assertTrue(s.connections.isEmpty())
        assertFalse(s.isManaged)
        assertEquals(Policy(), s.policy)
        assertTrue(s.policy.lockConnections)
        assertTrue(s.policy.allowExport)
        assertFalse(s.policy.requireAppLock)
    }

    @Test fun flatKeys() {
        val s = ConfigParser.parse(mapOf(
            "smb_display_name" to "Azure Files", "smb_host" to "cuenta.file.core.windows.net",
            "smb_share" to "share1", "smb_path" to "/docs/Informes/", "smb_domain" to "AZURE",
            "smb_username" to "cuenta", "smb_password" to "k3y", "smb_port" to 445,
            "smb_encrypt" to true, "smb_read_only" to true,
            "allow_delete" to false, "allow_export" to "false", "require_app_lock" to "true",
            "lock_connections" to false, "config_version" to "v2", "support_message" to "IT ext. 123",
        ))
        val c = s.connections.single()
        assertEquals("managed-1", c.id)
        assertEquals("Azure Files", c.name)
        assertEquals("cuenta.file.core.windows.net", c.host)
        assertEquals("share1", c.share)
        assertEquals("docs/Informes", c.path)
        assertEquals("AZURE", c.domain)
        assertEquals("cuenta", c.username)
        assertEquals("k3y", c.password)
        assertTrue(c.encrypt); assertTrue(c.readOnly); assertTrue(c.managed)
        assertFalse(s.policy.allowDelete)
        assertFalse(s.policy.allowExport)   // string "false" from an MDM property editor
        assertTrue(s.policy.requireAppLock)
        assertFalse(s.policy.lockConnections)
        assertEquals("v2", s.policy.configVersion)
        assertEquals("IT ext. 123", s.policy.supportMessage)
        assertEquals("••••••", s.rawMasked["smb_password"])
    }

    @Test fun smbUrlInHost() {
        val c = ConfigParser.parse(mapOf("smb_host" to "smb://nas.local:1445/datos/a/b")).connections.single()
        assertEquals("nas.local", c.host); assertEquals(1445, c.port)
        assertEquals("datos", c.share); assertEquals("a/b", c.path)
        assertEquals("nas.local", c.name)
        assertNull(c.password)
    }

    @Test fun uncPathInHostAndExplicitShareWins() {
        val c = ConfigParser.parse(mapOf("smb_host" to "\\\\srv\\pub\\x", "smb_share" to "otra")).connections.single()
        assertEquals("srv", c.host); assertEquals("otra", c.share); assertEquals("x", c.path)
    }

    @Test fun hostWithoutShareIsWarning() {
        val s = ConfigParser.parse(mapOf("smb_host" to "srv"))
        assertTrue(s.connections.isEmpty())
        assertTrue(s.warnings.any { "smb_share" in it })
    }

    @Test fun connectionsJsonArrayAndStatusDelete() {
        val json = """[
          {"id":"a","name":"Ventas","host":"srv1","share":"ventas","username":"u","password":"p","read_only":true},
          {"id":"b","host":"smb://srv2/rrhh/nominas","encrypt":false,"port":"4450"},
          {"id":"managed-1","status":"delete"},
          {"name":"sin host"}
        ]"""
        val s = ConfigParser.parse(mapOf(
            "smb_host" to "flat", "smb_share" to "s",
            "connections_json" to json,
        ))
        assertEquals(listOf("a", "b"), s.connections.map { it.id })   // managed-1 removed by status delete
        assertTrue("managed-1" in s.removedIds)
        val b = s.connections[1]
        assertEquals("rrhh", b.share); assertEquals("nominas", b.path); assertFalse(b.encrypt); assertEquals(4450, b.port)
        assertTrue(s.connections[0].readOnly)
        assertTrue(s.warnings.any { "falta host" in it })
        assertTrue(s.rawMasked["connections_json"]!!.contains("\"password\":\"••••••\""))
    }

    @Test fun badJsonIsWarningNotCrash() {
        val s = ConfigParser.parse(mapOf("connections_json" to "{not json"))
        assertTrue(s.connections.isEmpty())
        assertTrue(s.warnings.single().startsWith("connections_json"))
    }

    @Test fun feFileExplorerJson() {
        val fe = """{"FESettings":true,"VersionUUID":"7DE24701","MDM_Lock_Connection_Setting":false,
          "MDM_Disable_New_SMB_Connection":true,
          "Connection1":{"ConnectionID":"9961","DisplayName":"Azure - %USER_NAME%","HostName":"cuenta.file.core.windows.net",
             "OS":"Windows","ProtocolType":3,"AdditionalPath":"share1/docs","DomainName":"AZURE","UserName":"cuenta"},
          "Connection2":{"ConnectionID":"ftp","HostName":"ftp.x","ProtocolType":1,"AdditionalPath":"a"},
          "Connection3":{"ConnectionID":"old","Status":"Delete"}}"""
        val s = ConfigParser.parse(mapOf("connections_json" to fe, "user_name" to "adri"))
        val c = s.connections.single()
        assertEquals("9961", c.id); assertEquals("Azure - adri", c.name)
        assertEquals("share1", c.share); assertEquals("docs", c.path); assertEquals("AZURE", c.domain)
        assertFalse(s.policy.lockConnections)
        assertFalse(s.policy.allowUserConnections)
        assertEquals("7DE24701", s.policy.configVersion)
        assertTrue("old" in s.removedIds)
        assertTrue(s.warnings.any { "no es SMB" in it })
    }

    @Test fun explicitKeysOverrideFeCompat() {
        val fe = """{"FESettings":true,"MDM_Lock_Connection_Setting":false,"VersionUUID":"x"}"""
        val s = ConfigParser.parse(mapOf("connections_json" to fe, "lock_connections" to true, "config_version" to "y"))
        assertTrue(s.policy.lockConnections); assertEquals("y", s.policy.configVersion)
    }

    @Test fun placeholders() {
        val s = ConfigParser.parse(mapOf(
            "smb_host" to "srv", "smb_share" to "home", "smb_path" to "%USER_NAME%",
            "smb_username" to "%EMAIL%", "smb_display_name" to "%DEVICE_NAME% (%SERIAL%) %UNKNOWN%",
            "user_name" to "adri", "user_email" to "adri@x.es", "device_serial" to "F17X",
        ), fallbackDeviceName = "Pixel 8")
        val c = s.connections.single()
        assertEquals("adri", c.path)
        assertEquals("adri@x.es", c.username)
        assertEquals("Pixel 8 (F17X) %UNKNOWN%", c.name)   // unknown placeholder stays visible
    }

    @Test fun unresolvedPlaceholderStaysVisible() {
        val c = ConfigParser.parse(mapOf("smb_host" to "srv", "smb_share" to "s", "smb_username" to "%USER_NAME%")).connections.single()
        assertEquals("%USER_NAME%", c.username)
    }

    @Test fun nativeListAndFileBrowserKeys() {
        val s = ConfigParser.parse(mapOf(
            "connections" to listOf(mapOf("id" to "n1", "host" to "h", "share" to "s", "encrypt" to false)),
            "Nmachinename" to "smb://fb.local", "Nmachine1sharename" to "pub", "Nusername" to "u", "Npassword" to "p",
            "lockdown" to true, "lock_connections" to null,
        ))
        assertEquals(listOf("n1", "filebrowser-1"), s.connections.map { it.id })
        assertEquals("pub", s.connections[1].share)
        assertTrue(s.policy.lockConnections)
        assertEquals("••••••", s.rawMasked["Npassword"])
    }

    @Test fun duplicateIdsKeepFirst() {
        val s = ConfigParser.parse(mapOf("connections_json" to """[{"id":"x","host":"a","share":"s"},{"id":"x","host":"b","share":"s"}]"""))
        assertEquals("a", s.connections.single().host)
        assertTrue(s.warnings.any { "repetido" in it })
    }

    @Test fun sorting() {
        val e = listOf(
            RemoteEntry("b.txt", "b.txt", false, 10, 3), RemoteEntry("A", "A", true, 0, 1),
            RemoteEntry("a.txt", "a.txt", false, 30, 2),
        )
        assertEquals(listOf("A", "a.txt", "b.txt"), e.sorted(SortOrder.NAME).map { it.name })
        assertEquals(listOf("A", "a.txt", "b.txt"), e.sorted(SortOrder.SIZE, descending = true).map { it.name })
        assertEquals(listOf("A", "b.txt", "a.txt"), e.sorted(SortOrder.DATE, descending = true).map { it.name })
        assertEquals("a/b", Paths.normalize("\\a//b/"))
        assertEquals("a", Paths.parent("a/b"))
    }

    // ---- hardening (ECC review) ------------------------------------------------------------------

    @Test fun pathsNeverClimbAboveTheRoot() {
        assertEquals("docs/docs/x", Paths.normalize("docs/../../docs/x"))
        assertEquals("..", Paths.rawName("docs/.."))
        assertEquals("x.txt", Paths.rawName("a\\b/x.txt/"))
        assertEquals("x", Paths.normalize("..\\..\\x"))
        assertEquals("docs/x", Paths.join("docs", "../x"))
        assertEquals("", Paths.normalize(".."))
    }

    @Test fun validNamesRejectSeparatorsAndTraversal() {
        assertTrue(Paths.isValidName("informe Q3 (final).pdf"))
        assertTrue(Paths.isValidName("ñandú €.txt"))
        for (bad in listOf("", ".", "..", "a/b", "a\\b", "a:b", "con?", "x|y", "tab\tname", " leading", "trailing "))
            assertFalse(bad, Paths.isValidName(bad))
        val e = runCatching { Paths.requireValidName("../x") }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException && e.message!!.startsWith("Nombre no válido"))
    }

    @Test fun displayNamesFromOtherAppsAreMadeSafe() {
        assertEquals("foto.jpg", Paths.safeFileName("foto.jpg"))
        assertEquals("_.._x.txt", Paths.safeFileName("/../x.txt"))
        assertEquals("a_b_c", Paths.safeFileName("a/b\\c"))
        assertEquals("archivo", Paths.safeFileName(".."))
        assertEquals("archivo", Paths.safeFileName(null))
        assertEquals("archivo", Paths.safeFileName("   "))
        assertEquals(255, Paths.safeFileName("x".repeat(300)).length)
    }

    @Test fun maskHandlesEscapedQuotesAndAnyCase() {
        val v = """[{"host":"h","share":"s","PASSWORD":"se\"cret\\x"}]"""
        val m = ConfigParser.mask("connections_json", v)
        assertFalse(m, m.contains("cret"))
        assertTrue(m, m.contains("\"PASSWORD\":\"••••••\""))
        assertEquals("••••••", ConfigParser.mask("Npassword", "abc"))
        assertEquals("(vacío)", ConfigParser.mask("smb_password", ""))
    }

    @Test fun badJsonWarningNeverEchoesTheInput() {
        val s = ConfigParser.parse(mapOf("connections_json" to """[{"host":"h","password":"S3cretO"} oops"""))
        assertTrue(s.warnings.single().startsWith("connections_json no es un JSON válido"))
        assertFalse(s.warnings.single(), s.warnings.single().contains("S3cretO"))
    }

    @Test fun portOutOfRangeFallsBackTo445WithWarning() {
        val s = ConfigParser.parse(mapOf("smb_host" to "h", "smb_share" to "s", "smb_port" to 70000))
        assertEquals(445, s.connections.single().port)
        assertTrue(s.warnings.any { "puerto 70000" in it })
        val j = ConfigParser.parse(mapOf("connections_json" to """[{"id":"a","host":"h","share":"s","port":0}]"""))
        assertEquals(445, j.connections.single().port)
    }

    @Test fun scrubMasksCredentialsInFreeText() {
        assertEquals("user=adri password=••••••", SmbErrors.scrub("user=adri password=Clave_Azure_123"))
        assertEquals("Password: ••••••", SmbErrors.scrub("Password: abc"))
        assertEquals("sin secretos", SmbErrors.scrub("sin secretos"))
    }

    @Test fun protocolsFromKeysAndUrls() {
        val s = ConfigParser.parse(mapOf(
            "protocol" to "sftp", "smb_host" to "files.example.com", "smb_path" to "/data/%USER_NAME%",
            "smb_username" to "%USER_NAME%", "host_key" to "SHA256:abc", "user_name" to "ana",
            "connections_json" to """[
                {"id":"nc","host":"https://cloud.example.com/remote.php/dav/files/ana","username":"ana"},
                {"id":"ftp","protocol":"ftps","host":"ftp.example.com","share":"pub"},
                {"id":"old","host":"smb://nas/fotos/2024"},
                {"id":"bad","protocol":"gopher","host":"x"}
            ]""",
        ))
        val byId = s.connections.associateBy { it.id }
        val sftp = byId.getValue("managed-1")
        assertEquals(Protocol.SFTP, sftp.protocol); assertEquals(22, sftp.port); assertEquals("", sftp.share)
        assertEquals("data/ana", sftp.path); assertEquals("ana", sftp.username); assertEquals("SHA256:abc", sftp.hostKey)
        val nc = byId.getValue("nc")
        assertEquals(Protocol.WEBDAVS, nc.protocol); assertEquals(443, nc.port)
        assertEquals("remote.php/dav/files/ana", nc.share); assertEquals("", nc.path)
        assertEquals("https://cloud.example.com/remote.php/dav/files/ana".replace("https", "davs"), nc.url)
        val ftp = byId.getValue("ftp")
        assertEquals(Protocol.FTPS, ftp.protocol); assertEquals(21, ftp.port); assertEquals("pub", ftp.share)
        val smb = byId.getValue("old")
        assertEquals(Protocol.SMB, smb.protocol); assertEquals("fotos", smb.share); assertEquals("2024", smb.path)
        assertFalse("bad" in byId)
        assertTrue(s.warnings.any { "gopher" in it })
    }

    @Test fun protocolPolicyKeepsForbiddenConnectionsBlocked() {
        val s = ConfigParser.parse(mapOf(
            "allowed_protocols" to listOf("smb", "sftp", "webdavs"), "allow_insecure_connections" to "false",
            "connections_json" to """[
                {"id":"a","protocol":"sftp","host":"h"},
                {"id":"b","protocol":"ftp","host":"h"},
                {"id":"c","host":"h","share":"s","encrypt":false},
                {"id":"d","protocol":"webdav","host":"h"}
            ]""",
        ))
        assertEquals(listOf("a", "b", "c", "d"), s.connections.map { it.id })
        assertEquals(listOf("b", "c", "d"), s.connections.filter { s.policy.rejection(it) != null }.map { it.id })
        assertEquals(setOf(Protocol.SMB, Protocol.SFTP, Protocol.WEBDAVS), s.policy.allowedProtocols)
        assertFalse(s.policy.allowInsecure)
        assertEquals(3, s.warnings.size)
        assertTrue(s.policy.rejection(SmbConnection("u", "u", "h", "", protocol = Protocol.FTPS)) != null)
    }

    @Test fun textProtocolListAndUnknownNames() {
        val s = ConfigParser.parse(mapOf("allowed_protocols" to "SMB; nextcloud, ssh, zmodem"))
        assertEquals(setOf(Protocol.SMB, Protocol.WEBDAVS, Protocol.SFTP), s.policy.allowedProtocols)
        assertTrue(s.warnings.single().contains("zmodem"))
        assertEquals(Protocol.entries.toSet(), ConfigParser.parse(mapOf("allowed_protocols" to "")).policy.allowedProtocols)
    }

    @Test fun cloudAccountsNeedNoHostAndCompanyOAuthApps() {
        val s = ConfigParser.parse(mapOf(
            "protocol" to "dropbox", "smb_display_name" to "Dropbox empresa",
            "oauth_box_client_id" to "boxid", "oauth_box_client_secret" to "boxsecret", "oauth_onedrive_client_id" to "msid",
            "connections_json" to """[{"id":"gd","protocol":"gdrive","name":"Drive","share":"Equipo"},{"id":"box","protocol":"box"}]""",
        ))
        val byId = s.connections.associateBy { it.id }
        assertEquals(Protocol.DROPBOX, byId.getValue("managed-1").protocol)
        assertEquals("Dropbox empresa", byId.getValue("managed-1").name)
        assertEquals("Equipo", byId.getValue("gd").share)
        assertEquals(Protocol.BOX, byId.getValue("box").protocol)
        assertEquals(app.shareon.core.cloud.OAuthApp("boxid", "boxsecret"), s.policy.oauthApps[Protocol.BOX])
        assertEquals("msid", s.policy.oauthApps[Protocol.ONEDRIVE]?.clientId)
        assertTrue(s.warnings.isEmpty())
        assertEquals("••••••", s.rawMasked["oauth_box_client_secret"])
        assertEquals("Google Drive · /Equipo", byId.getValue("gd").url)
    }

    // ---- ADR-40: yes/no values that ShareOn does not recognise warn IT ------------------------

    private val smb1 = mapOf("smb_host" to "srv", "smb_share" to "s")

    /** key → (extra keys it needs to be used, value applied when unrecognised, read the applied value). */
    private val topLevelFlags: List<Triple<String, Pair<Map<String, Any?>, Boolean>, (ManagedState) -> Boolean>> = listOf(
        Triple("lock_connections", emptyMap<String, Any?>() to true, { s: ManagedState -> s.policy.lockConnections }),
        Triple("allow_user_connections", emptyMap<String, Any?>() to true, { s: ManagedState -> s.policy.allowUserConnections }),
        Triple("allow_upload", emptyMap<String, Any?>() to true, { s: ManagedState -> s.policy.allowUpload }),
        Triple("allow_create_folder", emptyMap<String, Any?>() to true, { s: ManagedState -> s.policy.allowCreateFolder }),
        Triple("allow_rename", emptyMap<String, Any?>() to true, { s: ManagedState -> s.policy.allowRename }),
        Triple("allow_delete", emptyMap<String, Any?>() to true, { s: ManagedState -> s.policy.allowDelete }),
        Triple("allow_export", emptyMap<String, Any?>() to true, { s: ManagedState -> s.policy.allowExport }),
        Triple("require_app_lock", emptyMap<String, Any?>() to false, { s: ManagedState -> s.policy.requireAppLock }),
        Triple("allow_insecure_connections", emptyMap<String, Any?>() to true, { s: ManagedState -> s.policy.allowInsecure }),
        Triple("require_sftp_host_key", emptyMap<String, Any?>() to false, { s: ManagedState -> s.policy.requireSftpHostKey }),
        Triple("smb_encrypt", smb1 to true, { s: ManagedState -> s.connections.single().encrypt }),
        Triple("smb_read_only", smb1 to false, { s: ManagedState -> s.connections.single().readOnly }),
    )

    @Test fun unrecognizedTopLevelFlagWarnsOnceWithKeyAndAppliedValue() {
        for ((key, setup, applied) in topLevelFlags) {
            val (extra, default) = setup
            val s = ConfigParser.parse(extra + (key to "ture"))
            assertEquals(key, listOf("$key: valor no reconocido, se usa $default"), s.warnings)
            assertEquals(key, default, applied(s))
        }
    }

    @Test fun lockFallsBackToCompatValueAndSaysSo() {
        val s = ConfigParser.parse(mapOf(
            "lock_connections" to "ture",
            "connections_json" to """{"FESettings":{},"MDM_Lock_Connection_Setting":false}""",
        ))
        assertFalse(s.policy.lockConnections)
        assertEquals(listOf("lock_connections: valor no reconocido, se usa false"), s.warnings)
    }

    @Test fun connectionsJsonFlagsWarnWithConnectionId() {
        val s = ConfigParser.parse(mapOf("connections_json" to """[
            {"id":"c1","host":"srv","share":"s","read_only":"ture","encrypt":"nope"},
            {"id":"c2","host":"srv","share":"s","readOnly":"sip"}
        ]"""))
        assertEquals(listOf(
            "Conexión c1: encrypt con valor no reconocido, se usa true",
            "Conexión c1: read_only con valor no reconocido, se usa false",
            "Conexión c2: readOnly con valor no reconocido, se usa false",
        ), s.warnings)
        val byId = s.connections.associateBy { it.id }
        assertTrue(byId.getValue("c1").encrypt)
        assertFalse(byId.getValue("c1").readOnly)
        assertFalse(byId.getValue("c2").readOnly)

        // read_only unrecognised falls back to readOnly, and the warning says what was really applied.
        val fb = ConfigParser.parse(mapOf("connections_json" to """[{"id":"c3","host":"srv","share":"s","read_only":"ture","readOnly":true}]"""))
        assertTrue(fb.connections.single().readOnly)
        assertEquals(listOf("Conexión c3: read_only con valor no reconocido, se usa true"), fb.warnings)

        // readOnly is not used when read_only is valid: no warning about it.
        val unused = ConfigParser.parse(mapOf("connections_json" to """[{"id":"c4","host":"srv","share":"s","read_only":false,"readOnly":"x"}]"""))
        assertFalse(unused.connections.single().readOnly)
        assertTrue(unused.warnings.isEmpty())
    }

    private val auditOn = mapOf("audit_endpoint" to "https://siem.invalid/in")
    private val allFlagKeys = topLevelFlags.map { it.first } + "audit_include_paths"
    private fun flagInput(key: String, v: Any?): Map<String, Any?> =
        (topLevelFlags.firstOrNull { it.first == key }?.second?.first ?: auditOn) + (key to v)

    @Test fun noWarningContainsTheReceivedText() {
        val sentinel = "zz-centinela-42"
        val s = ConfigParser.parse(smb1 + auditOn + allFlagKeys.associateWith { sentinel } + mapOf(
            "connections_json" to """[{"id":"c1","host":"srv","share":"s","encrypt":"$sentinel","read_only":"$sentinel","readOnly":"$sentinel"}]""",
        ))
        assertEquals(s.warnings.joinToString("\n"), 16, s.warnings.size)   // not vacuous: every flag warned
        assertTrue(s.warnings.none { sentinel in it })
    }

    @Test fun validAbsentOrBlankFlagsAddNoWarnings() {
        val accepted = listOf<Any?>(true, false, "true", "false", "1", "0", "yes", "no", "si", "sí", "on", "off", " TRUE ", 1, 0, null, "", "   ")
        for (key in allFlagKeys) for (v in accepted) {
            val s = ConfigParser.parse(flagInput(key, v))
            assertTrue("$key=$v → ${s.warnings}", s.warnings.isEmpty())
        }
        val jsonAccepted = listOf("true", "false", "\"true\"", "\"0\"", "1", "0", "null", "\"\"")
        for (key in listOf("encrypt", "read_only", "readOnly")) for (v in jsonAccepted) {
            val s = ConfigParser.parse(mapOf("connections_json" to """[{"id":"c1","host":"srv","share":"s","$key":$v}]"""))
            assertTrue("$key=$v → ${s.warnings}", s.warnings.isEmpty())
        }
    }
}
