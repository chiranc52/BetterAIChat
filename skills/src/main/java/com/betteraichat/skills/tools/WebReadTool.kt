package com.betteraichat.skills.tools

import com.betteraichat.skills.DeviceTool
import com.betteraichat.skills.ToolContext
import com.betteraichat.skills.intProp
import com.betteraichat.skills.schemaOf
import com.betteraichat.skills.stringProp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup

class WebReadTool : DeviceTool {

    override val name = "web_read"
    override val description = "Fetch a specific webpage and extract its main text content. Usually only needed when web_search's auto-extracted snippet (read_top >= 1) is insufficient or you need to read additional pages from search results. " +
        "The url must be a complete link returned by web_search; to read multiple pages, pass a urls array (up to 3) in a single call. " +
        "If reading fails due to anti-bot protection or JS rendering, do not retry the same URL—try a different source or re-run web_search with different keywords."
    override val readOnly = true
    override val parameters = schemaOf(
        "url" to stringProp("Full URL of the webpage to read (http/https)"),
        "max_chars" to intProp("Maximum number of characters to return, default 3000, max 6000")
    )

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0 Mobile Safari/537.36"

    override suspend fun execute(context: ToolContext, arguments: JsonObject): String =
        withContext(Dispatchers.IO) {
            val urls: List<String> = when (val el = arguments["urls"]) {
                is kotlinx.serialization.json.JsonArray ->
                    el.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                is kotlinx.serialization.json.JsonPrimitive -> listOfNotNull(el.content)
                else -> emptyList()
            }.plus(
                arguments["url"]?.jsonPrimitive?.content?.let { listOf(it) } ?: emptyList()
            ).map { it.trim() }.filter { com.betteraichat.skills.isPublicHttpUrl(it) }.distinct().take(3)
            if (urls.isEmpty()) {
                return@withContext "Missing url parameter: please provide a full URL returned by web_search (or pass a urls array to read multiple pages)."
            }
            if (urls.size > 1) {
                return@withContext fetchMultiple(urls)
            }
            val url = urls.first()
            val maxChars = (arguments["max_chars"]?.jsonPrimitive?.content?.toIntOrNull() ?: 3000).coerceIn(500, 6000)
            try {
                val doc = Jsoup.connect(url)
                    .userAgent(userAgent)
                    .header("Accept-Language", "en-IN,ta;q=0.9,en;q=0.8")
                    .followRedirects(true)
                    .timeout(20_000)
                    .maxBodySize(2 * 1024 * 1024)
                    .get()
                doc.select("script, style, noscript, iframe, nav, footer, header, form, aside, .ad, .ads, .advertisement, .cookie, [aria-hidden=true]").remove()
                val main = doc.selectFirst("article, main, [role=main]")
                val raw = (main ?: doc.body())?.text()?.trim().orEmpty()
                val text = raw.replace(Regex("\\s{2,}"), " ")
                if (text.isEmpty()) {
                    return@withContext "Could not extract main content from this page (JS rendering or access denied). Suggestion: try another source or re-run web_search with different keywords."
                }
                val title = doc.title().trim()
                val excerpt = text.take(maxChars) + if (text.length > maxChars) "\n...(content truncated; increase max_chars if needed)" else ""
                "Page Title: $title\nPage URL: $url\nContent:\n$excerpt"
            } catch (e: java.net.SocketTimeoutException) {
                "Read timeout: the site took too long to respond. Do not retry the same URL; try another source from web_search."
            } catch (e: Exception) {
                "Read failed: ${e.message ?: "Network error"}. Try a different source website or re-run web_search with different keywords."
            }
        }

    private suspend fun fetchMultiple(urls: List<String>): String =
        coroutineScope {
            val pages = urls.map { u ->
                async {
                    try {
                        readPage(u, 1800)
                    } catch (e: Exception) {
                        "(Read failed: ${e.message ?: "Network error"})"
                    }
                }
            }.map { it.await() }
            buildString {
                appendLine("Read ${urls.size} pages:")
                urls.forEachIndexed { i, u ->
                    appendLine()
                    appendLine("[Page ${i + 1}] $u")
                    append(pages.getOrNull(i).orEmpty())
                    appendLine()
                }
            }
        }

    private fun readPage(url: String, maxChars: Int): String {
        val doc = Jsoup.connect(url)
            .userAgent(userAgent)
            .header("Accept-Language", "en-IN,ta;q=0.9,en;q=0.8")
            .followRedirects(true)
            .timeout(20_000)
            .maxBodySize(2 * 1024 * 1024)
            .get()
        doc.select("script, style, noscript, iframe, nav, footer, header, form, aside, .ad, .ads, .advertisement, .cookie, [aria-hidden=true]").remove()
        val main = doc.selectFirst("article, main, [role=main]")
        val raw = (main ?: doc.body())?.text()?.trim().orEmpty()
        val text = raw.replace(Regex("\\s{2,}"), " ")
        if (text.isEmpty()) return "(Could not extract content: JS rendering or access denied)"
        return text.take(maxChars) + if (text.length > maxChars) "…" else ""
    }
}
