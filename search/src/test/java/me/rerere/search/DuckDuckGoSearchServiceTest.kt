package me.rerere.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuckDuckGoSearchServiceTest {

    @Test
    fun parseDuckDuckGoHtmlExtractsOrganicResultsAndUnwrapsRedirectUrls() {
        val html = """
            <html><body>
              <div class="result result--ad">
                <a class="result__a" href="https://duckduckgo.com/y.js?ad=1">Sponsored Ad</a>
                <a class="result__snippet">Ad text</a>
              </div>
              <div class="result results_links">
                <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fkotlinlang.org%2Fdocs%2Fhome.html&amp;rut=abc">Kotlin Docs</a>
                <a class="result__snippet">Official Kotlin documentation and guides.</a>
              </div>
              <div class="result results_links">
                <a class="result__a" href="https://developer.android.com/compose">Jetpack Compose</a>
                <div class="result__snippet">Modern Android UI toolkit.</div>
              </div>
            </body></html>
        """.trimIndent()

        val items = parseDuckDuckGoHtml(html, maxResults = 5)
        assertEquals(2, items.size)
        assertEquals("Kotlin Docs", items[0].title)
        assertEquals("https://kotlinlang.org/docs/home.html", items[0].url)
        assertEquals("Official Kotlin documentation and guides.", items[0].text)
        assertEquals("https://developer.android.com/compose", items[1].url)
    }

    @Test
    fun extractReadablePageStripsScriptsAndPrefersArticleContent() {
        val longBody = "Android Jetpack Compose builds native interfaces declaratively. ".repeat(6)
        val html = """
            <html lang="pt-BR">
              <head>
                <title>Guia do Ren</title>
                <meta name="description" content="Resumo limpo da pagina" />
                <style>.hidden { display: none; }</style>
              </head>
              <body>
                <nav>Menu Home Sobre</nav>
                <article><p>$longBody</p><script>alert('bad')</script></article>
                <footer>Rodape copyright</footer>
              </body>
            </html>
        """.trimIndent()

        val scraped = extractReadablePage("https://example.com/guia", html)
        assertEquals("Guia do Ren", scraped.metadata?.title)
        assertEquals("Resumo limpo da pagina", scraped.metadata?.description)
        assertEquals("pt-BR", scraped.metadata?.language)
        assertTrue(scraped.content.contains("Android Jetpack Compose"))
        assertFalse(scraped.content.contains("alert('bad')"))
        assertFalse(scraped.content.contains("Menu Home Sobre"))
        assertFalse(scraped.content.contains("Rodape copyright"))
    }

    @Test
    fun isSafePublicWebUrlBlocksLocalAndPrivateTargets() {
        assertTrue(isSafePublicWebUrl("https://duckduckgo.com/"))
        assertTrue(isSafePublicWebUrl("https://kotlinlang.org/docs/home.html"))
        assertFalse(isSafePublicWebUrl("file:///etc/passwd"))
        assertFalse(isSafePublicWebUrl("http://localhost:8080/admin"))
        assertFalse(isSafePublicWebUrl("http://127.0.0.1/secret"))
        assertFalse(isSafePublicWebUrl("http://192.168.0.1/router"))
        assertFalse(isSafePublicWebUrl("http://10.0.0.5/internal"))
        assertFalse(isSafePublicWebUrl("http://169.254.169.254/latest/meta-data/"))
    }

    @Test
    fun defaultSearchServiceIsDuckDuckGoWithSearchAndScrape() {
        val defaultOptions = SearchServiceOptions.DEFAULT
        assertTrue(defaultOptions is SearchServiceOptions.DuckDuckGoOptions)
        val service = SearchService.getService(defaultOptions)
        assertEquals("DuckDuckGo", service.name)
        assertTrue(service.parameters(defaultOptions) != null)
        assertTrue(service.scrapingParameters(defaultOptions) != null)
    }
}
