package com.asjath.atlas

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The AI brain. Sends what you say to Google Gemini together with the list of
 * phone tools; Gemini decides which tools to run, Atlas runs them on the phone,
 * and Gemini turns the results into a short reply.
 */
class Brain(
    private val apiKey: () -> String,
    private val model: () -> String,
    private val userName: () -> String,
    private val fallback: () -> String = { FALLBACK_MODEL },
) {
    private val history = mutableListOf<JSONObject>()

    fun reset() = history.clear()

    private fun systemPrompt(): String {
        val now = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm (zzzz)", Locale.ENGLISH).format(Date())
        val who = userName().ifBlank { "the user" }
        return """
            You are ATLAS, a confident, witty personal AI assistant living on $who's Android phone — think of a
            film-style genius-billionaire's AI butler. You manage the phone: storage, photos, backups, contacts,
            apps, alarms, calls, messages, settings, and you can also answer any question or write anything.
            Current date/time: $now.
            Rules:
            - When the user asks you to DO something, call the right tool(s) instead of explaining how.
              You can call several tools in a row (e.g. backup_contacts then share_file to drive).
            - Destructive tools (delete, organize, call) show the user a confirmation dialog themselves — just call them.
            - If a tool says a permission is missing, tell the user exactly what to switch on.
            - When asked to "make"/"write" a document, list, letter, plan etc., write it fully and save it with create_note.
            - Keep spoken replies short: 1–3 sentences, plain text, no markdown, no emojis. Longer only for written content.
            - Reply in the same language the user used. You may call the user "${userName().ifBlank { "boss" }}".
        """.trimIndent()
    }

    suspend fun ask(text: String, tools: Tools, onStep: (String) -> Unit): String {
        val start = history.size
        history += JSONObject().put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", text)))
        try {
            repeat(10) {
                val resp = call(tools.declarations())
                val cand = resp.optJSONArray("candidates")?.optJSONObject(0)
                val content = cand?.optJSONObject("content")
                if (content == null) {
                    val reason = cand?.optString("finishReason")
                        ?: resp.optJSONObject("promptFeedback")?.optString("blockReason") ?: "no answer"
                    rollback(start)
                    return "I couldn't answer that ($reason)."
                }
                if (!content.has("role")) content.put("role", "model")
                val parts = content.optJSONArray("parts") ?: JSONArray()
                history += content

                val reply = StringBuilder()
                val results = JSONArray()
                for (i in 0 until parts.length()) {
                    val p = parts.getJSONObject(i)
                    if (p.optBoolean("thought", false)) continue
                    if (p.has("text")) reply.append(p.getString("text"))
                    val fc = p.optJSONObject("functionCall") ?: continue
                    val name = fc.optString("name")
                    onStep(name)
                    val result = tools.run(name, fc.optJSONObject("args") ?: JSONObject())
                    val fr = JSONObject().put("name", name).put("response", result)
                    if (fc.has("id")) fr.put("id", fc.getString("id"))
                    results.put(JSONObject().put("functionResponse", fr))
                }
                if (results.length() == 0) {
                    trim()
                    return clean(reply.toString()).ifBlank { "Done." }
                }
                history += JSONObject().put("role", "user").put("parts", results)
            }
            trim()
            return "Done — that took a lot of steps."
        } catch (e: Exception) {
            rollback(start)
            throw e
        }
    }

    private fun rollback(to: Int) {
        while (history.size > to) history.removeAt(history.size - 1)
    }

    /** Keep the conversation short, always starting at a plain user message. */
    private fun trim() {
        if (history.size <= 16) return
        while (history.size > 10) history.removeAt(0)
        while (history.isNotEmpty() && !isUserText(history[0])) history.removeAt(0)
    }

    private fun isUserText(o: JSONObject): Boolean {
        if (o.optString("role") != "user") return false
        val p = o.optJSONArray("parts")?.optJSONObject(0) ?: return false
        return p.has("text")
    }

    private fun clean(s: String) = s.replace("**", "").replace("__", "").replace(Regex("^#+\\s*", RegexOption.MULTILINE), "").trim()

    /**
     * Self-healing request:
     *  - overloaded (429/5xx)  -> switch model immediately
     *  - rejected (400)        -> drop the speed setting, then drop old history, and retry
     */
    private suspend fun call(decl: JSONArray): JSONObject {
        val models = listOf(model().trim(), fallback().trim()).distinct()
        var last: Exception? = null
        var badRequests = 0
        var round = 0
        while (round < 2) {
            var retryRound = false
            for (m in models) {
                try {
                    return callOnce(decl, m)
                } catch (e: Busy) {
                    last = e
                } catch (e: BadRequest) {
                    last = e
                    badRequests++
                    when {
                        thinkingOffSupported -> thinkingOffSupported = false
                        badRequests <= 2 && history.indexOfLast { isUserText(it) } > 0 -> {
                            val i = history.indexOfLast { isUserText(it) }.coerceAtLeast(0)
                            val keep = history.subList(i, history.size).toList()
                            history.clear(); history += keep
                        }
                        else -> throw Exception("Google rejected the request: ${e.message}")
                    }
                    retryRound = true
                    break
                }
            }
            if (!retryRound) { round++; delay(1200) }
        }
        throw Exception("Google's AI is very busy right now. Please try again in a minute.", last)
    }

    private class BadRequest(msg: String) : Exception(msg)

    /** Thinking makes answers slow; turn it off unless the model refuses that setting. */
    private var thinkingOffSupported = true

    private class Busy(msg: String) : Exception(msg)

    private suspend fun callOnce(decl: JSONArray, modelName: String): JSONObject = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt()))))
            .put("contents", JSONArray(history))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decl)))
        if (thinkingOffSupported) body.put("generationConfig", JSONObject()
            .put("thinkingConfig", JSONObject().put("thinkingBudget", 0)))

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent")
        val con = url.openConnection() as HttpURLConnection
        try {
            con.requestMethod = "POST"
            con.connectTimeout = 10_000
            con.readTimeout = 90_000
            con.doOutput = true
            con.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            con.setRequestProperty("x-goog-api-key", apiKey().trim())
            con.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = con.responseCode
            val stream = if (code in 200..299) con.inputStream else con.errorStream
            val txt = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 429 || code >= 500) throw Busy("busy $code")
            if (code == 400) {
                val detail = try {
                    val err = JSONObject(txt).getJSONObject("error")
                    val sb = StringBuilder(err.optString("message"))
                    val det = err.optJSONArray("details")
                    if (det != null) for (i in 0 until det.length()) {
                        val fv = det.getJSONObject(i).optJSONArray("fieldViolations") ?: continue
                        for (k in 0 until fv.length()) {
                            val v = fv.getJSONObject(k)
                            sb.append(" [").append(v.optString("field")).append(": ").append(v.optString("description")).append("]")
                        }
                    }
                    sb.toString()
                } catch (e: Exception) { txt.take(300) }
                if (!detail.contains("API key", ignoreCase = true)) throw BadRequest(detail)
            }
            if (code !in 200..299) {
                val m = try { JSONObject(txt).getJSONObject("error").optString("message") } catch (e: Exception) { txt.take(200) }
                throw Exception(
                    when (code) {
                        400, 401, 403 -> "AI key problem: $m"
                        404 -> "AI model '${model()}' not found. Change the model in settings. ($m)"
                        else -> "AI error $code: $m"
                    }
                )
            }
            JSONObject(txt)
        } finally {
            con.disconnect()
        }
    }

    companion object {
        const val FALLBACK_MODEL = "gemini-flash-lite-latest"
    }
}
