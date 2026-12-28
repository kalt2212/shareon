package app.shareon

import app.shareon.core.L
import app.shareon.ui.decodePreviewText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-56: the text preview must show Windows-1252 accents, drop the UTF-8 BOM and never end a truncated preview in "�". */
class PreviewTextDecodingTest {
    private val savedEs = L.es

    @After fun restoreLanguage() { L.es = savedEs }

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test fun windows1252AccentsAreShown() { // CA1
        val win = bytes(0x41, 0xF1, 0x6F, 0x20, 0x63, 0x61, 0x66, 0xE9, 0x2C, 0x20, 0x73, 0x65, 0xF1, 0x61, 0x6C, 0x3A, 0x20, 0x32, 0x35, 0x20, 0x80)
        assertEquals("Año café, señal: 25 €", decodePreviewText(win, false))
    }

    @Test fun utf8TextIsUnchanged() { // CA2
        val s = "Año café 😀"
        assertEquals(s, decodePreviewText(s.toByteArray(Charsets.UTF_8), false))
    }

    @Test fun utf8BomIsDropped() { // CA3
        val out = decodePreviewText(bytes(0xEF, 0xBB, 0xBF) + "hola".toByteArray(), false)
        assertFalse(out.startsWith("﻿"))
        assertEquals("hola", out)
    }

    @Test fun truncatedPreviewDoesNotEndInReplacementChar() { // CA4, both UI languages
        val max = 512 * 1024
        val full = ByteArray(max - 1) { 'a'.code.toByte() } + "ñññññ".toByteArray(Charsets.UTF_8)
        val cut = full.copyOf(max)
        for (es in listOf(true, false)) {
            L.es = es
            val notice = L.t("\n\n… (vista previa limitada a 512 KB)", "\n\n… (preview limited to 512 KB)")
            val out = decodePreviewText(cut, true)
            assertFalse("es=$es", out.contains("�"))
            assertTrue("es=$es", out.endsWith(notice))
            assertTrue("es=$es", out.removeSuffix(notice).endsWith("a"))
        }
    }
}
