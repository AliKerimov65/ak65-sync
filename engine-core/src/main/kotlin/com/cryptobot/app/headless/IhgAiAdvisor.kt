package com.cryptobot.app.headless

import com.cryptobot.app.engine.Ihg3Advice
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI

/** Необязательный OpenAI-compatible аналитик. Вызывается только по кнопке, вне execution path. */
object IhgAiAdvisor {
    private data class Settings(val url: String, val key: String, val model: String)

    val configured: Boolean get() = settings() != null

    private fun settings(): Settings? {
        val base = System.getenv("IHG_AI_BASE_URL")?.trim().orEmpty()
        val key = System.getenv("IHG_AI_API_KEY")?.trim().orEmpty()
        val model = System.getenv("IHG_AI_MODEL")?.trim().orEmpty()
        if (base.isEmpty() || key.isEmpty() || model.isEmpty()) return null
        val endpoint = if (base.endsWith("/chat/completions")) base else base.trimEnd('/') + "/chat/completions"
        return Settings(endpoint, key, model)
    }

    /** Возвращает локальный результат всегда; внешний текст — только как необязательное второе мнение. */
    fun enrich(local: Ihg3Advice): JSONObject {
        val result = local.toJson()
        val settings = settings()
        if (settings == null) {
            result.put("external", JSONObject().put("used", false).put("status", "NOT_CONFIGURED"))
            return result
        }
        return try {
            val payload = JSONObject().apply {
                put("model", settings.model)
                put("temperature", 0.1)
                put("max_tokens", 900)
                put("messages", JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content",
                        "Ты read-only риск-аналитик криптовалютной SIM-сетки. Не обещай прибыль, не давай команд исполнения, " +
                        "не запрашивай секреты. Не изменяй proposedConfig и не создавай торговых команд: объясни локальный расчёт, " +
                        "разбери только предоставленные числа и укажи неопределённость для следующей flat-сессии."))
                    put(JSONObject().put("role", "user").put("content", local.toJson().toString()))
                })
            }
            val connection = URI.create(settings.url).toURL().openConnection() as HttpURLConnection
            connection.connectTimeout = 5_000
            connection.readTimeout = 15_000
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer ${settings.key}")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                connection.disconnect()
                result.put("external", JSONObject().put("used", false).put("status", "HTTP_$code"))
                return result
            }
            val raw = connection.inputStream.bufferedReader().use { it.readText() }
            connection.disconnect()
            val content = JSONObject(raw).optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content").orEmpty().take(6_000)
            result.put("external", JSONObject().put("used", content.isNotBlank())
                .put("status", if (content.isBlank()) "EMPTY" else "OK").put("text", content))
            result
        } catch (t: Throwable) {
            result.put("external", JSONObject().put("used", false)
                .put("status", "ERROR_${t.javaClass.simpleName}"))
            result
        }
    }
}
