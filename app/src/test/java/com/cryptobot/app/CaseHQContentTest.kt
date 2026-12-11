package com.cryptobot.app

import com.cryptobot.app.casehq.CaseHQUpdater
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R354: парсер casehq.json и логика сравнения версий контента. */
class CaseHQContentTest {
    private val validSha = "b".repeat(64)

    private fun manifest(
        version: Int = 233,
        url: String = "https://vomirek.com/cryptobot/casehq.html",
        sha: String? = validSha,
    ): String = JSONObject()
        .put("contentVersion", version)
        .put("htmlUrl", url)
        .apply { if (sha != null) put("htmlSha256", sha) }
        .put("notes", "тест")
        .put("publishedAt", "2026-12-03T00:00:00Z")
        .toString()

    @Test
    fun `valid manifest is accepted`() {
        val parsed = CaseHQUpdater.parse(manifest(sha = validSha.uppercase()))
        assertNotNull(parsed)
        assertEquals(233, parsed!!.contentVersion)
        assertEquals(validSha, parsed.htmlSha256)   // к нижнему регистру
        assertEquals("тест", parsed.notes)
    }

    @Test
    fun `missing blank and malformed sha are rejected`() {
        assertNull(CaseHQUpdater.parse(manifest(sha = null)))
        assertNull(CaseHQUpdater.parse(manifest(sha = "")))
        assertNull(CaseHQUpdater.parse(manifest(sha = "  ")))
        assertNull(CaseHQUpdater.parse(manifest(sha = "b".repeat(63))))
        assertNull(CaseHQUpdater.parse(manifest(sha = "b".repeat(65))))
        assertNull(CaseHQUpdater.parse(manifest(sha = "z".repeat(64))))
    }

    @Test
    fun `http url and non-positive version are rejected`() {
        assertNull(CaseHQUpdater.parse(manifest(url = "http://vomirek.com/cryptobot/casehq.html")))
        assertNull(CaseHQUpdater.parse(manifest(url = "file:///data/casehq.html")))
        assertNull(CaseHQUpdater.parse(manifest(version = 0)))
        assertNull(CaseHQUpdater.parse(manifest(version = -5)))
    }

    @Test
    fun `garbage body is rejected`() {
        assertNull(CaseHQUpdater.parse("not json"))
        assertNull(CaseHQUpdater.parse("{}"))
        assertNull(CaseHQUpdater.parse(""))
    }

    @Test
    fun `isNewer compares against current version`() {
        val m = CaseHQUpdater.parse(manifest(version = 300))!!
        assertTrue(CaseHQUpdater.isNewer(m, 232))
        assertFalse(CaseHQUpdater.isNewer(m, 300))   // равная — не новее
        assertFalse(CaseHQUpdater.isNewer(m, 301))   // downgrade запрещён
        assertTrue(CaseHQUpdater.isNewer(m, 0))      // свежий контент против asset
    }
}
