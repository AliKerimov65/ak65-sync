package com.cryptobot.app

import com.cryptobot.app.updates.UpdateChecker
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateSecurityTest {
    private val validSha = "a".repeat(64)

    private fun manifest(
        url: String = "https://vomirek.com/cryptobot/test.apk",
        sha: String? = validSha,
        mirrors: JSONArray? = null,
    ): String = JSONObject()
        .put("versionCode", 353)
        .put("versionName", "7.13.13")
        .put("apkUrl", url)
        .apply { if (sha != null) put("sha256", sha) }
        .apply { if (mirrors != null) put("apkMirrors", mirrors) }
        .toString()

    @Test
    fun `valid manifest is accepted`() {
        val mirrors = JSONArray().put("https://cdn.example.com/app.apk")
        val parsed = UpdateChecker.parse(manifest(sha = validSha.uppercase(), mirrors = mirrors))

        assertNotNull(parsed)
        assertEquals(353, parsed!!.versionCode)
        assertEquals(validSha, parsed.sha256)
        assertEquals(listOf("https://cdn.example.com/app.apk"), parsed.apkMirrors)
    }

    @Test
    fun `missing blank and malformed sha are rejected`() {
        assertNull(UpdateChecker.parse(manifest(sha = null)))
        assertNull(UpdateChecker.parse(manifest(sha = "")))
        assertNull(UpdateChecker.parse(manifest(sha = "   ")))
        assertNull(UpdateChecker.parse(manifest(sha = "a".repeat(63))))
        assertNull(UpdateChecker.parse(manifest(sha = "a".repeat(65))))
        assertNull(UpdateChecker.parse(manifest(sha = "z".repeat(64))))
    }

    @Test
    fun `http apk and mirror urls are rejected`() {
        assertNull(UpdateChecker.parse(manifest(url = "http://vomirek.com/cryptobot/test.apk")))
        assertNull(UpdateChecker.parse(manifest(
            mirrors = JSONArray().put("http://cdn.example.com/app.apk"),
        )))
    }

    private fun parsedManifest(versionCode: Int) = UpdateChecker.parse(
        manifest().replace("\"versionCode\":353", "\"versionCode\":$versionCode")
    )!!

    @Test
    fun `R356 selectNewest берёт максимальный versionCode а не первый ответивший`() {
        val stalePrimary = parsedManifest(352)      // vomirek ещё старый
        val freshFallback = parsedManifest(356)     // GitHub уже новый
        val olderMirror = parsedManifest(353)
        assertEquals(356, UpdateChecker.selectNewest(
            listOf(stalePrimary, freshFallback, olderMirror))!!.versionCode)
    }

    @Test
    fun `R356 selectNewest при равенстве версий сохраняет приоритет первого источника`() {
        val primary = parsedManifest(356)
        val fallbackCopy = parsedManifest(356)
        val chosen = UpdateChecker.selectNewest(listOf(primary, fallbackCopy))!!
        assertEquals(356, chosen.versionCode)
        assertEquals(primary.apkUrl, chosen.apkUrl)
    }

    @Test
    fun `R356 selectNewest пустой список даёт null`() {
        assertNull(UpdateChecker.selectNewest(emptyList()))
    }

    @Test
    fun `R356 selectNewest единственный источник проходит как есть`() {
        assertEquals(353, UpdateChecker.selectNewest(listOf(parsedManifest(353)))!!.versionCode)
    }

    @Test
    fun `sha format validation is strict`() {        assertTrue(UpdateChecker.isValidSha256(validSha))
        assertTrue(UpdateChecker.isValidSha256("ABCDEF0123456789".repeat(4)))
        assertFalse(UpdateChecker.isValidSha256(""))
        assertFalse(UpdateChecker.isValidSha256(" ${validSha}"))
        assertFalse(UpdateChecker.isValidSha256("g".repeat(64)))
    }

    @Test
    fun `https validation covers url shape`() {
        assertTrue(UpdateChecker.isHttpsUrl("https://vomirek.com/cryptobot/version.json"))
        assertTrue(UpdateChecker.isHttpsUrl("HTTPS://cdn.example.com/app.apk"))
        assertFalse(UpdateChecker.isHttpsUrl("http://vomirek.com/cryptobot/version.json"))
        assertFalse(UpdateChecker.isHttpsUrl("file:///tmp/app.apk"))
        assertFalse(UpdateChecker.isHttpsUrl("https://"))
        assertFalse(UpdateChecker.isHttpsUrl("not a url"))
    }
}
