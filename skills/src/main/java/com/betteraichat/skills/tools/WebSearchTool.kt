package com.betteraichat.skills.tools

import com.betteraichat.skills.DeviceTool
import com.betteraichat.skills.ToolContext
import com.betteraichat.skills.boolProp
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
import org.jsoup.nodes.Document
import java.net.URLDecoder

class WebSearchTool : DeviceTool {

    override val name = "web_search"
    override val description = "Search the web for real-time information (merges and deduplicates results from Bing, Brave, DuckDuckGo, and Mojeek, max 2 per domain, ranked by keyword relevance). " +
        "Usage: provide specific keyword phrases in query (e.g., '2026 Nobel Prize physics winner' instead of just 'Nobel Prize'). " +
        "For multi-angle research (comparisons, multiple topics), query can be a string array (up to 3 items) to run in one call. " +
        "Automatically extracts body text from the top 1 result by default (control via read_top 0-3). Results are cached for 5 minutes; " +
        "pass refresh=true for time-sensitive follow-ups. If empty or irrelevant, rephrase or add time/location qualifiers rather than repeating similar words."
    override val readOnly = true
    override val parameters = schemaOf(
        "query" to stringProp("Specific search keywords; or a string array of up to 3 queries for multi-angle search"),
        "max_results" to intProp("Number of results to return (1-8, default 5)"),
        "read_top" to intProp("Automatically extract full text from top N results (0-3, default 1). 0 = links and snippets only"),
        "refresh" to boolProp("Force bypass cache and search fresh (default false). Use true for real-time queries"),
        required = listOf("query")
    )

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125.0 Mobile Safari/537.36"

    private data class SearchResult(val title: String, val url: String, val snippet: String)

    companion object {
        private const val CACHE_TTL_MS = 300_000L
        private val cache = LinkedHashMap<String, Pair<List<SearchResult>, Long>>(32)
        private val cacheLock = Any()
    }

    override suspend fun execute(context: ToolContext, arguments: JsonObject): String =
        withContext(Dispatchers.IO) {
            val queries: List<String> = when (val el = arguments["query"]) {
                is kotlinx.serialization.json.JsonArray ->
                    el.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }
                is kotlinx.serialization.json.JsonPrimitive -> listOfNotNull(el.content)
                else -> emptyList()
            }.map { cleanQuery(it) }.filter { it.length >= 2 }.take(3)
            if (queries.isEmpty()) return@withContext "Invalid query: please provide specific keywords with at least 2 characters."
            val query = queries.first()
            val max = (arguments["max_results"]?.jsonPrimitive?.content?.toIntOrNull() ?: 5).coerceIn(1, 8)
            val readTop = (arguments["read_top"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1).coerceIn(0, 3)
            val refresh = arguments["refresh"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true
            val cacheKey = "${queries.joinToString("|")}|$max|$readTop"
            val now = System.currentTimeMillis()
            val cached = if (refresh) null else synchronized(cacheLock) {
                cache[cacheKey]?.takeIf { now - it.second < CACHE_TTL_MS }?.first
            }
            val (results, engineNote) = if (cached != null) {
                cached to null
            } else {
                val perQuery = queries.map { q -> searchAllEngines(q) }
                val note = perQuery.mapNotNull { it.second }.firstOrNull()
                val merged = mergeAcrossQueries(queries, perQuery.map { it.first })
                if (merged.isNotEmpty()) {
                    synchronized(cacheLock) {
                        cache[cacheKey] = merged to now
                        if (cache.size > 40) {
                            cache.entries.removeAll { now - it.value.second > CACHE_TTL_MS }
                        }
                    }
                }
                merged to note
            }
            if (results.isEmpty()) {
                return@withContext "No search results found. ${engineNote ?: ""} " +
                    "Suggestion: rephrase with more specific keywords, dates, or location."
            }
            buildString {
                val label = if (queries.size > 1) queries.joinToString(" | ") else query
                appendLine("Search results for \"$label\" (${results.size} items, multi-engine merged)${if (refresh) " (fresh search)" else ""}:")
                val shown = results.take(max)
                shown.forEachIndexed { i, r ->
                    appendLine("${i + 1}. ${r.title.take(150)}")
                    appendLine("   URL: ${r.url}")
                    if (r.snippet.isNotBlank()) appendLine("   Snippet: ${r.snippet.take(260)}")
                }
                engineNote?.let {
                    appendLine()
                    append(it)
                }
                if (readTop > 0) {
                    var collected = 0
                    val perBody = 5000 / readTop
                    val attempts = shown.take(8)
                    val bodies = coroutineScope {
                        attempts.map { r ->
                            async {
                                try {
                                    extractBody(r.url, perBody)
                                } catch (e: Exception) {
                                    ""
                                }
                            }
                        }.map { it.await() }
                    }
                    attempts.forEachIndexed { i, r ->
                        if (collected >= readTop) return@forEachIndexed
                        val body = bodies.getOrNull(i).orEmpty()
                        if (body.isNotBlank()) {
                            appendLine()
                            appendLine("--- Content from Result ${i + 1} (${r.title.take(60)}) ---")
                            append(body)
                            collected++
                        }
                    }
                    if (collected == 0) {
                        appendLine()
                        append("(Could not extract full page content due to anti-bot protection or JS rendering. The snippets above are usually sufficient.)")
                    }
                }
            }
        }

    private fun cleanQuery(raw: String): String {
        var q = raw
        if (q.length >= 2 && q.first() == '"' && q.last() == '"') q = q.drop(1).dropLast(1)
        return q.trim().take(120)
    }

    private val NOISE_RE = Regex(
        "^(Copyright|©|Advertisement|Share|Follow us|Subscribe|Related Articles|Sign in|Log in|" +
            "Read more|Cookie|Privacy Policy|\\d+\\s*(min read|views|likes|comments)|\\d+\\s*(mins|hours|days)\\s*ago).*",
        RegexOption.IGNORE_CASE
    )

    private val TRACKING_PARAM_RE = Regex(
        "utm_source|utm_medium|utm_campaign|utm_term|utm_content|spm|from|ref|refer|referrer|source|" +
            "from_source|from_column|fr=|ncid|icid|gclid|fbclid|share_token|share_medium|share_source"
    )

    private fun cleanUrl(raw: String): String {
        var url = raw.trim()
        if (!url.startsWith("http")) return url
        val qIdx = url.indexOf('?')
        if (qIdx < 0) return url
        val base = url.substring(0, qIdx)
        val kept = url.substring(qIdx + 1).split("&")
            .filter { p -> !TRACKING_PARAM_RE.containsMatchIn(p) }
        return if (kept.isEmpty()) base else "$base?${kept.joinToString("&")}"
    }

    private fun extractBody(url: String, budget: Int): String {
        if (!com.betteraichat.skills.isPublicHttpUrl(url)) return ""
        val doc = Jsoup.connect(url)
            .userAgent(userAgent)
            .header("Accept-Language", "en-IN,ta;q=0.9,en;q=0.8")
            .followRedirects(true)
            .timeout(15_000)
            .maxBodySize(3 * 1024 * 1024)
            .get()
        doc.select("script, style, noscript, iframe, nav, footer, header, form, aside, .ad, .ads, .advertisement, .cookie, [aria-hidden=true]").remove()
        val main = doc.selectFirst("article, main, [role=main]") ?: doc.body()
        val out = StringBuilder()
        var len = 0
        var last = ""
        main.select("p, h1, h2, h3, h4, h5, li, pre, blockquote").forEach { el ->
            if (len >= budget) return@forEach
            val t = el.text().trim().replace(Regex("\\s+"), " ")
            if (t.isEmpty() || t.length < 8) return@forEach
            if (NOISE_RE.matches(t)) return@forEach
            if (t == last || last.contains(t) || t.contains(last)) return@forEach
            out.append(t).append('\n')
            len += t.length + 1
            last = t
        }
        var text = out.toString().trim()
        if (text.length < 150) {
            text = main.text().trim().replace(Regex("\\s{2,}"), " ")
        }
        if (text.isEmpty()) return ""
        return text.take(budget) + if (text.length > budget) "\n...(truncated; use web_read to read full page)" else ""
    }

    private data class EngineOutcome(val results: List<SearchResult>, val ok: Boolean)

    private fun mergeAcrossQueries(queries: List<String>, perQuery: List<List<SearchResult>>): List<SearchResult> {
        val merged = LinkedHashMap<String, SearchResult>()
        val domainCount = HashMap<String, Int>()
        val seenTitles = HashSet<String>()
        perQuery.forEach { list ->
            list.forEach { r ->
                val clean = cleanUrl(r.url)
                val domain = runCatching { java.net.URI(clean).host.orEmpty() }.getOrDefault("")
                val titleKey = r.title.lowercase().replace(Regex("[\\s\\p{Punct}]+"), "")
                if (domainCount[domain] ?: 0 >= 2) return@forEach
                if (titleKey.isNotBlank() && !seenTitles.add(titleKey)) return@forEach
                if (merged.putIfAbsent(clean, r.copy(url = clean)) == null) {
                    domainCount[domain] = (domainCount[domain] ?: 0) + 1
                }
            }
        }
        val terms = queries.flatMap { q ->
            q.lowercase().split(Regex("[\\s,，。、+]+")).filter { it.length >= 2 }
        }.distinct().ifEmpty { queries.map { it.lowercase() } }
        return merged.values.sortedByDescending { r ->
            val title = r.title.lowercase()
            val snippet = r.snippet.lowercase()
            terms.sumOf { t -> (if (title.contains(t)) 3 else 0) + (if (snippet.contains(t)) 1 else 0) }
        }
    }

    private suspend fun searchAllEngines(query: String): Pair<List<SearchResult>, String?> {
        val engines = listOf(
            ::searchBing,
            ::searchBrave,
            ::searchDuckDuckGo,
            ::searchMojeek
        )
        val outcomes = coroutineScope {
            engines.map { engine ->
                async {
                    try {
                        EngineOutcome(engine(query), true)
                    } catch (e: Exception) {
                        EngineOutcome(emptyList(), false)
                    }
                }
            }.map { it.await() }
        }
        val merged = LinkedHashMap<String, SearchResult>()
        val domainCount = HashMap<String, Int>()
        outcomes.forEach { o ->
            if (merged.size >= 10) return@forEach
            o.results.forEach { r ->
                if (r.url.startsWith("http") && r.title.isNotBlank()) {
                    val clean = cleanUrl(r.url)
                    val domain = runCatching { java.net.URI(clean).host.orEmpty() }.getOrDefault("")
                    if (domainCount[domain] ?: 0 >= 2) return@forEach
                    if (merged.putIfAbsent(clean, r.copy(url = clean)) == null) {
                        domainCount[domain] = (domainCount[domain] ?: 0) + 1
                    }
                }
            }
        }
        val okCount = outcomes.count { it.ok }
        val note = if (okCount == 0) {
            "(All 4 search engines unavailable: check network or rate limits and try again later.)"
        } else if (okCount < 2) {
            "(Note: only $okCount/4 search engines responded; results may be incomplete. Retry with refresh=true if needed.)"
        } else null
        return merged.values.toList() to note
    }

    private fun fetch(url: String, query: String): Document =
        Jsoup.connect(url)
            .data("q", query)
            .header("Accept-Language", "en-IN,ta;q=0.9,en;q=0.8")
            .header("Referer", "https://www.google.com/")
            .userAgent(userAgent)
            .timeout(8_000)
            .followRedirects(true)
            .get()

    private fun searchBing(query: String): List<SearchResult> {
        val doc = fetch("https://www.bing.com/search", query)
        return doc.select("li.b_algo").mapNotNull { el ->
            val h2 = el.selectFirst("h2") ?: return@mapNotNull null
            val a = el.selectFirst("h2 a[href]") ?: el.selectFirst("a:has(h2)")
            var url = a?.attr("href") ?: return@mapNotNull null
            url = decodeBingUrl(url)
            if (!url.startsWith("http")) return@mapNotNull null
            val snippet = el.selectFirst(".b_caption p")?.text()?.trim().orEmpty()
            SearchResult(h2.text().trim(), url, snippet)
        }
    }

    private fun searchBrave(query: String): List<SearchResult> {
        val doc = Jsoup.connect("https://search.brave.com/search")
            .data("q", query)
            .header("Accept-Language", "en-IN,ta;q=0.9,en;q=0.8")
            .userAgent(userAgent)
            .timeout(8_000)
            .get()
        return doc.select("div.snippet").mapNotNull { el ->
            val a = el.selectFirst("a[href]") ?: return@mapNotNull null
            val url = a.attr("href")
            if (!url.startsWith("http")) return@mapNotNull null
            val title = el.selectFirst(".snippet-title, .title")?.text()?.trim()
                ?: a.text().trim()
            val snippet = el.selectFirst(".snippet-description")?.text()?.trim().orEmpty()
            SearchResult(title, url, snippet)
        }
    }

    private fun searchDuckDuckGo(query: String): List<SearchResult> {
        val doc = Jsoup.connect("https://html.duckduckgo.com/html/")
            .data("q", query)
            .header("Accept-Language", "en-IN,ta;q=0.9,en;q=0.8")
            .userAgent(userAgent)
            .timeout(8_000)
            .get()
        return doc.select("div.result").mapNotNull { el ->
            val a = el.selectFirst("a.result__a") ?: return@mapNotNull null
            val url = decodeDdgUrl(a.attr("href"))
            if (!url.startsWith("http")) return@mapNotNull null
            val snippet = el.selectFirst(".result__snippet")?.text()?.trim().orEmpty()
            SearchResult(a.text().trim(), url, snippet)
        }
    }

    private fun searchMojeek(query: String): List<SearchResult> {
        val doc = Jsoup.connect("https://www.mojeek.com/search")
            .data("q", query)
            .header("Accept-Language", "en-IN,ta;q=0.9,en;q=0.8")
            .userAgent(userAgent)
            .timeout(8_000)
            .get()
        return doc.select("ul.results-standard li, .result").mapNotNull { el: org.jsoup.nodes.Element ->
            val a = el.selectFirst("a.title, h2 a") ?: return@mapNotNull null
            val url = a.attr("href")
            if (!url.startsWith("http")) return@mapNotNull null
            val snippet = el.selectFirst("p.s, .s")?.text()?.trim().orEmpty()
            SearchResult(a.text().trim(), url, snippet)
        }
    }

    private fun decodeBingUrl(raw: String): String {
        if (!raw.contains("/ck/a")) return raw
        val encoded = Regex("u=a1([0-9A-Za-z+/=]+)").find(raw)?.groupValues?.get(1) ?: return raw
        return runCatching {
            val decoded = String(android.util.Base64.decode(encoded, android.util.Base64.DEFAULT), Charsets.UTF_8)
            decoded.takeIf { it.startsWith("http") } ?: raw
        }.getOrDefault(raw)
    }

    private fun decodeDdgUrl(raw: String): String {
        val clean = raw.removePrefix("//")
        val encoded = Regex("uddg=([^&]+)").find(raw)?.groupValues?.get(1) ?: return clean
        return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(clean)
    }
}
