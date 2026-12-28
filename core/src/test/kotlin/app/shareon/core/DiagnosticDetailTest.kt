package app.shareon.core

import java.io.IOException
import java.security.cert.CertificateExpiredException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import org.junit.Assert.*
import org.junit.Test

class DiagnosticDetailTest {
    // Fail inside the first account step, before Remote.open can touch the network.
    private fun report(failure: Exception): DiagReport {
        val conn = SmbConnection("fixture", "Drive", "", "", protocol = Protocol.GDRIVE)
        var initial = true
        return Diagnostics.run(conn, null) {
            if (initial) { initial = false; null } else throw failure
        }
    }

    @Test fun failedStepKeepsCategoryAndMessageWithoutCopyingTechnicalText() {
        val cause = IOException("qa-redirect.invalid/qa-folder")
        val error = SmbErrors.of(ErrorKind.NOT_FOUND, "qa-subject.invalid/qa-file", cause)
        val result = report(error)
        val step = result.steps.single()
        val published = checkNotNull(result.error)
        assertFalse(step.ok)
        assertEquals(ErrorKind.NOT_FOUND, published.kind)
        assertEquals(error.userMessage, published.userMessage)
        assertEquals(error.userMessage + "\nNOT_FOUND", step.detail)
        assertEquals("NOT_FOUND", published.technical)
        assertFalse(result.toString().contains("qa-"))
        assertSame(cause, error.cause)
        assertTrue(error.technical.contains("qa-file"))
    }

    @Test fun certificateFailuresPublishOnlyTheCategoryAlongsideTheUserMessage() {
        val failures = listOf(
            SSLHandshakeException("CN=qa-subject.invalid"),
            CertificateExpiredException("qa-expired.invalid"),
            SSLPeerUnverifiedException("qa-host.invalid SAN=qa-alt.invalid"),
        )
        for (failure in failures) {
            val wrapped = IOException("qa-redirect.invalid/qa-path", failure)
            val result = report(wrapped)
            val error = checkNotNull(result.error)
            assertEquals(ErrorKind.CERTIFICATE, error.kind)
            assertEquals(SmbErrors.message(ErrorKind.CERTIFICATE), error.userMessage)
            assertEquals(error.userMessage + "\nCERTIFICATE", result.steps.single().detail)
            assertEquals("CERTIFICATE", error.technical)
            assertSame(wrapped, SmbErrors.map(wrapped).cause)
            assertSame(failure, wrapped.cause)
        }
    }
}
