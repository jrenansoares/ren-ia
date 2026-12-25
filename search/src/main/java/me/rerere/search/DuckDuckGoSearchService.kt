package me.rerere.search

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.search.SearchResult.SearchResultItem
import me.rerere.search.SearchService.Companion.httpClient
import okhttp3.FormBody
import okhttp3.Request
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale

private const val DDG_HTML_ENDPOINT = "https://html.duckduckgo.com/html/"
private const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
private const val MAX_SCRAPE_BYTES = 1_500_000
private const val MAX_SCRAPE_CHARS = 12_000

object DuckDuckGoSearchService : SearchService<SearchServiceOptions.DuckDuckGoOptions> {
    override val name: String = "DuckDuckGo"

    @Composable
    override fun Description() {
        Text(stringResource(R.string.duckduckgo_desc))
    }

    override fun parameters(options: SearchServiceOptions.DuckDuckGoOptions): InputSchema =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("query", buildJsonObject {
                    put("type", "string")
                    put("description", SEARCH_QUERY_DESCRIPTION)
                })
            },
            required = listOf("query")
        )

    override fun scrapingParameters(options: SearchServiceOptions.DuckDuckGoOptions): InputSchema =
        InputSchema.Obj(
            properties = buildJsonObject {
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "Public HTTP/HTTPS URL to fetch and read cleanly")
                })
            },
            required = listOf("url")
        )

    override suspend fun search(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.DuckDuckGoOptions
    ): Result<SearchResult> = withContext(Dispatchers.IO) {
        runCatching {
            val query = params["query"]?.jsonPrimitive?.content?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: error("query is required")
            val locale = Locale.getDefault()
            val acceptLanguage = "${locale.language}-${locale.country},${locale.language};q=0.9"
            val maxResults = commonOptions.resultSize.coerceIn(1, 20)

            val form = FormBody.Builder()
                .add("q", query)
                .add("b", "")
                .build()

            val request = Request.Builder()
                .url(DDG_HTML_ENDPOINT)
                .post(form)
                .header("User-Agent", BROWSER_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", acceptLanguage)
                .header("Referer", DDG_HTML_ENDPOINT)
                .build()

            val html = httpClient.newCall(request).await().use { response ->
                if (!response.isSuccessful) {
                    error("DuckDuckGo search failed (HTTP ${response.code})")
                }
                readBoundedUtf8(response.body.byteStream(), MAX_SCRAPE_BYTES)
            }

            val items = parseDuckDuckGoHtml(html, maxResults)
            require(items.isNotEmpty()) {
                "Search failed: no results found"
            }
            SearchResult(items = items)
        }
    }

    override suspend fun scrape(
        params: JsonObject,
        commonOptions: SearchCommonOptions,
        serviceOptions: SearchServiceOptions.DuckDuckGoOptions
    ): Result<ScrapedResult> = withContext(Dispatchers.IO) {
        runCatching {
            val rawUrl = params["url"]?.jsonPrimitive?.content?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: error("url is required")
            require(isSafePublicWebUrl(rawUrl, resolveDns = true)) {
                "Blocked unsafe or non-public URL"
            }

            val locale = Locale.getDefault()
            val acceptLanguage = "${locale.language}-${locale.country},${locale.language};q=0.9"
            val request = Request.Builder()
                .url(rawUrl)
                .header("User-Agent", BROWSER_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.5")
                .header("Accept-Language", acceptLanguage)
                .build()

            val (finalUrl, contentType, bodyText) = httpClient.newCall(request).await().use { response ->
                val resolvedUrl = response.request.url.toString()
                require(isSafePublicWebUrl(resolvedUrl, resolveDns = true)) {
                    "Blocked redirect to unsafe or non-public URL"
                }
                if (!response.isSuccessful) {
                    error("Failed to fetch page (HTTP ${response.code})")
                }
                val mime = response.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                val text = readBoundedUtf8(response.body.byteStream(), MAX_SCRAPE_BYTES)
                Triple(resolvedUrl, mime, text)
            }

            val scraped = if (contentType.contains("text/plain") || contentType.contains("application/json")) {
                ScrapedResultUrl(
                    url = finalUrl,
                    content = bodyText.trim().take(MAX_SCRAPE_CHARS),
                )
            } else {
                extractReadablePage(finalUrl, bodyText)
            }
            ScrapedResult(urls = listOf(scraped))
        }
    }
}

internal fun parseDuckDuckGoHtml(html: String, maxResults: Int = 10): List<SearchResultItem> {
    val doc = Jsoup.parse(html, DDG_HTML_ENDPOINT)
    val results = mutableListOf<SearchResultItem>()
    val seenUrls = HashSet<String>()

    for (element in doc.select("div.result, tr.result")) {
        if (element.hasClass("result--ad") || element.selectFirst(".badge--ad") != null) continue
        val linkEl = element.selectFirst("a.result__a") ?: continue
        val title = linkEl.text().trim()
        val url = unwrapDuckDuckGoUrl(linkEl.attr("href"))
        if (title.isEmpty() || url.isEmpty()) continue
        if (url.contains("duckduckgo.com/y.js", ignoreCase = true)) continue
        if (!seenUrls.add(url)) continue

        val snippet = element.selectFirst(".result__snippet")?.text()?.trim().orEmpty()
        results.add(
            SearchResultItem(
                title = title,
                url = url,
                text = snippet,
            )
        )
        if (results.size >= maxResults) break
    }
    return results
}

internal fun unwrapDuckDuckGoUrl(rawHref: String): String {
    val trimmed = rawHref.trim()
    if (trimmed.isEmpty()) return ""
    val normalized = when {
        trimmed.startsWith("//") -> "https:$trimmed"
        trimmed.startsWith("/") -> "https://duckduckgo.com$trimmed"
        else -> trimmed
    }
    val uri = runCatching { URI(normalized) }.getOrNull() ?: return ""
    val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
    if ((host == "duckduckgo.com" || host.endsWith(".duckduckgo.com")) && uri.path == "/l/") {
        val rawQuery = uri.rawQuery.orEmpty()
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val key = pair.substring(0, idx)
            if (key == "uddg") {
                val decoded = runCatching {
                    URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
                }.getOrNull().orEmpty()
                return if (decoded.startsWith("http://", true) || decoded.startsWith("https://", true)) {
                    decoded
                } else ""
            }
        }
        return ""
    }
    return if (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) normalized else ""
}

internal fun extractReadablePage(url: String, html: String): ScrapedResultUrl {
    val doc = Jsoup.parse(html, url)
    val title = doc.title().trim().takeIf { it.isNotEmpty() }
    val description = doc.selectFirst("meta[name=description], meta[property=og:description]")
        ?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
    val language = doc.selectFirst("html")?.attr("lang")?.trim()?.takeIf { it.isNotEmpty() }

    doc.select("script, style, noscript, iframe, svg, nav, footer, aside, form, template").remove()

    val mainCandidate = doc.selectFirst("article, main, [role=main]")?.text()?.trim().orEmpty()
    val rawText = if (mainCandidate.length >= 200) mainCandidate else doc.body()?.text()?.trim().orEmpty()
    val cleanText = rawText.replace(Regex("\\s+"), " ").trim().take(MAX_SCRAPE_CHARS)

    return ScrapedResultUrl(
        url = url,
        content = cleanText,
        metadata = ScrapedResultMetadata(
            title = title,
            description = description,
            language = language,
        ),
    )
}

internal fun isSafePublicWebUrl(rawUrl: String, resolveDns: Boolean = false): Boolean {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
    if (scheme != "http" && scheme != "https") return false
    val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
    if (host.isEmpty()) return false
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) {
        return false
    }
    if (isPrivateIpLiteral(host)) return false
    if (resolveDns) {
        val addresses = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return false
        if (addresses.isEmpty() || addresses.any { isNonPublicAddress(it) }) return false
    }
    return true
}

private fun isPrivateIpLiteral(host: String): Boolean {
    val unbracketed = host.removePrefix("[").removeSuffix("]")
    val ipv4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$").matchEntire(unbracketed)
    if (ipv4 != null) {
        val parts = (1..4).map { ipv4.groupValues[it].toIntOrNull() ?: return true }
        if (parts.any { it !in 0..255 }) return true
        val (a, b) = parts[0] to parts[1]
        return a == 0 || a == 10 || a == 127 ||
            (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 100 && b in 64..127)
    }
    if (unbracketed.contains(':')) {
        val addr = runCatching { InetAddress.getByName(unbracketed) }.getOrNull() ?: return true
        return isNonPublicAddress(addr)
    }
    return false
}

private fun isNonPublicAddress(addr: InetAddress): Boolean =
    addr.isAnyLocalAddress ||
        addr.isLoopbackAddress ||
        addr.isLinkLocalAddress ||
        addr.isSiteLocalAddress ||
        addr.isMulticastAddress

private fun readBoundedUtf8(stream: java.io.InputStream, maxBytes: Int): String {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8 * 1024)
    var total = 0
    stream.use { input ->
        while (total < maxBytes) {
            val remaining = maxBytes - total
            val read = input.read(buf, 0, minOf(buf.size, remaining))
            if (read == -1) break
            out.write(buf, 0, read)
            total += read
        }
    }
    return out.toString(StandardCharsets.UTF_8.name())
}
