package app.shareon

import androidx.enterprise.feedback.KeyedAppState
import androidx.test.core.app.ApplicationProvider
import app.shareon.core.ConfigParser
import app.shareon.core.L
import app.shareon.data.Auditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ADR-40: an unrecognised yes/no puts config_warnings in error for IT; fixing it brings it back to info. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = ShareonApp::class)
class ConfigWarningsSeverityTest {

    @Before fun spanish() { L.es = true }

    private val app: ShareonApp get() = ApplicationProvider.getApplicationContext()
    private val idle = Auditor.Status(0, 0, 0, null, 0)

    private fun warningsState(raw: Map<String, Any?>): KeyedAppState =
        app.auditor.mdmStates(ConfigParser.parse(raw), idle).single { it.key == "config_warnings" }

    @Test fun unrecognizedFlagIsAnErrorAndCorrectingItIsInfo() {
        val bad = warningsState(mapOf("smb_host" to "srv", "smb_share" to "s", "allow_upload" to "ture"))
        assertEquals(KeyedAppState.SEVERITY_ERROR, bad.severity)
        assertTrue(bad.message!!, "allow_upload" in bad.message!!)
        assertFalse(bad.message!!, "ture" in bad.message!!)
        assertEquals("1", bad.data)

        val fixed = warningsState(mapOf("smb_host" to "srv", "smb_share" to "s", "allow_upload" to false))
        assertEquals(KeyedAppState.SEVERITY_INFO, fixed.severity)
        assertEquals("Sin avisos", fixed.message)
        assertEquals("0", fixed.data)
    }
}
