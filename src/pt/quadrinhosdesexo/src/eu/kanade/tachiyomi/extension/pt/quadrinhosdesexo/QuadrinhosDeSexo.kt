package eu.kanade.tachiyomi.extension.pt.quadrinhosdesexo

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import kotlin.time.Duration.Companion.seconds

@Source
abstract class QuadrinhosDeSexo : KeiSource() {

    override val supportsLatest = true

    // Limita apenas as páginas HTML: as capas/páginas vêm da CDN e, se entrarem
    // no mesmo balde de 5 req/s, vários cards ficam sem carregar automaticamente.
    override fun OkHttpClient.Builder.configureClient() = rateLimit(5, 1.seconds) { !it.encodedPath.startsWith("/wp-content/uploads/") }

    // ─── Filtros de URL ───────────────────────────────────────────────────

    private val resizedImageRegex = Regex("-\\d+x\\d+(?=\\.(?:webp|jpe?g|png|gif)$)")

    private fun isContentImageUrl(url: String): Boolean = url.contains("assets.quadrinhosdesexo.com") ||
        url.contains("quadrinhosdesexo.com/wp-content/uploads/")

    /** Normaliza a URL: codifica caracteres não-ASCII (ex.: "–" → %E2%80%93)
     * e remove apenas o sufixo de redimensionamento no final do caminho.
     * Não remove "-300x400" de nomes duplos como "-300x400.jpg.webp", que
     * virariam um arquivo inexistente (404). */
    private fun normalizeImageUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val url = trimmed.toHttpUrlOrNull() ?: return trimmed
        val cleanPath = url.encodedPath.replace(resizedImageRegex, "")
        return url.newBuilder().encodedPath(cleanPath).build().toString()
    }

    /** Escolhe a maior variante disponível em srcset, com fallback para src/data-src. */
    private fun bestThumbnailUrl(img: Element): String {
        val fromSrcset = img.attr("srcset").split(",").mapNotNull { entry ->
            val parts = entry.trim().split(Regex("\\s+"))
            val candidate = parts.firstOrNull().orEmpty()
            val width = parts.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0
            candidate.takeIf { it.isNotEmpty() }?.let { it to width }
        }.maxByOrNull { it.second }?.first

        val raw = fromSrcset
            ?: img.absUrl("src").ifBlank { img.absUrl("data-src") }
        if (raw.isEmpty()) return ""
        val resolved = if (raw.startsWith("http")) raw else "$baseUrl/${raw.trimStart('/')}"
        return normalizeImageUrl(resolved)
    }

    /** Primeira imagem em resolução original da galeria (capa em alta qualidade). */
    private fun firstFullCover(scope: Element): String? = scope.select("img.attachment-full, img.size-full")
        .mapNotNull { img ->
            val src = img.absUrl("src").ifBlank { img.absUrl("data-src") }
            if (!isContentImageUrl(src) ||
                img.id().equals("imageAd", ignoreCase = true) ||
                resizedImageRegex.containsMatchIn(src)
            ) {
                null
            } else {
                normalizeImageUrl(src)
            }
        }
        .firstOrNull { it.isNotEmpty() }

    /** Uma única chamada à REST API do WordPress resolve a capa full de todos
     * os cards da página, evitando uma requisição por card. Falha silenciosamente
     * mantendo as miniaturas do HTML como fallback. */
    private suspend fun fetchHighResCovers(slugs: List<String>): Map<String, String> {
        if (slugs.isEmpty()) return emptyMap()
        val url = "$baseUrl/wp-json/wp/v2/posts".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("slug", slugs.joinToString(","))
            ?.addQueryParameter("per_page", minOf(slugs.size, 100).toString())
            ?.addQueryParameter("_fields", "link,content")
            ?.build() ?: return emptyMap()

        return try {
            val posts = JSONArray(client.get(url.toString()).body.string())
            val covers = mutableMapOf<String, String>()
            for (i in 0 until posts.length()) {
                val post = posts.getJSONObject(i)
                val slug = post.optString("link").trimEnd('/').substringAfterLast('/')
                val content = post.optJSONObject("content")?.optString("rendered").orEmpty()
                if (slug.isEmpty() || content.isEmpty()) continue
                firstFullCover(Jsoup.parseBodyFragment(content))?.let { covers[slug] = it }
            }
            covers
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private val adHostRegex = Regex(
        "(?i)(hqporno\\.com\\.br|webpsts\\.com|pornojapa\\.com)",
    )

    private val nonContentPaths = setOf(
        "acesso", "cadastro", "contato", "entrar", "registrar", "login",
        "category", "categorias", "categoria", "tag", "tags",
        "author", "wp-json", "feed", "page", "search", "busca",
    )

    private fun isAdUrl(href: String): Boolean = adHostRegex.containsMatchIn(href)

    private fun isNonContentUrl(href: String): Boolean {
        val path = href.removePrefix(baseUrl).trim('/').lowercase()
        if (path.isEmpty()) return true
        return path in nonContentPaths ||
            path.split("/").any { it in nonContentPaths }
    }

    // ─── Busca ────────────────────────────────────────────────────────────

    private fun buildSearchQuery(rawQuery: String): String = URLEncoder.encode(rawQuery.trim(), "UTF-8")

    // ─── Listagem ─────────────────────────────────────────────────────────

    private fun Element.toSManga(): SManga? {
        // Se o card inteiro for anúncio → pular
        val adAnchor = selectFirst("a.ane-ads")
        if (adAnchor != null) return null

        val a = select("a[href]").firstOrNull {
            val h = it.absUrl("href")
            h.startsWith(baseUrl) &&
                !isAdUrl(h) &&
                !isNonContentUrl(h) &&
                it.selectFirst("img") != null
        } ?: return null

        val href = a.absUrl("href")
        if (href.isEmpty() || isAdUrl(href) || isNonContentUrl(href)) return null

        val title = selectFirst("span.cn-title a")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: a.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val thumb = a.selectFirst("img, div.cn-thumb img")
            ?.let(::bestThumbnailUrl)
            .orEmpty()

        return SManga.create().apply {
            this.title = title
            this.thumbnail_url = thumb
            this.url = href.removePrefix(baseUrl)
        }
    }

    private suspend fun parseListPage(document: Document): MangasPage {
        val mangas = document.select("li.cn-item")
            .mapNotNull { it.toSManga() }
            .distinctBy { it.url }

        // Capas em alta resolução direto na listagem (popular/recentes/busca)
        val covers = fetchHighResCovers(mangas.map { it.url.trim('/').substringAfterLast('/') })
        mangas.forEach { manga ->
            covers[manga.url.trim('/').substringAfterLast('/')]?.let { manga.thumbnail_url = it }
        }

        val hasNext = document.selectFirst(
            "a.next.page-numbers[href], " +
                "link[rel=next], " +
                "a[rel=next][href]",
        ) != null

        return MangasPage(mangas, hasNext)
    }

    override suspend fun getPopularManga(page: Int) = parseListPage(client.get("$baseUrl/page/$page/").asJsoup())

    override suspend fun getLatestUpdates(page: Int) = getPopularManga(page)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (query.isBlank()) return getPopularManga(page)
        val encoded = buildSearchQuery(query)
        val url = if (page == 1) {
            "$baseUrl/?s=$encoded"
        } else {
            "$baseUrl/page/$page/?s=$encoded"
        }
        return parseListPage(client.get(url).asJsoup())
    }

    // ─── Detalhes do mangá ────────────────────────────────────────────────

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.count { it.isNotBlank() } < 1) return null
        val fullUrl = url.toString()
        if (isAdUrl(fullUrl) || isNonContentUrl(fullUrl)) return null
        return fetchMangaUpdate(
            SManga.create().apply { this.url = url.encodedPath },
            emptyList(),
            true,
            true,
        ).manga
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga)).asJsoup()

        val imageCount = document.select("div.cn-texts img.attachment-full").size
        if (imageCount == 0) {
            return SMangaUpdate(
                SManga.create().apply {
                    url = manga.url
                    title = extractTitle(document).ifBlank { "Sem título" }
                    description = "⚠️ Este conteúdo não parece ser quadrinho."
                    status = SManga.CANCELLED
                },
                emptyList(),
            )
        }

        val tags = document.select("a[rel=tag], .cn-links .tag a, .cn-links a[href*=/tag/]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        // Descrição completa: pega o primeiro <p> real dentro de .cn-texts
        // (ignora parágrafos com iframe de ad e parágrafos muito curtos)
        val description = document.select("div.cn-texts > p")
            .map { it.text().trim() }
            .firstOrNull { it.length > 30 && !it.contains("iframe", ignoreCase = true) }
            .orEmpty()
            .ifBlank {
                document.selectFirst("meta[property=og:description]")
                    ?.attr("content")?.trim().orEmpty()
            }

        // og:image é sempre a miniatura 260x360; a primeira imagem full da galeria
        // é a capa em alta resolução (ex.: 1280x1840, ~10x mais dados).
        val cover = firstFullCover(document.selectFirst("div.cn-texts") ?: document)
            ?: normalizeImageUrl(
                document.selectFirst("meta[property=og:image]")?.attr("content").orEmpty(),
            )

        return SMangaUpdate(
            SManga.create().apply {
                url = manga.url
                title = extractTitle(document)
                thumbnail_url = cover
                this.description = description
                genre = tags.joinToString(", ")
            },
            parseChapters(manga.url),
        )
    }

    private fun extractTitle(document: Document): String {
        document.selectFirst("h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }

        val og = document.selectFirst("meta[property=og:title]")?.attr("content").orEmpty()
        if (og.isNotEmpty()) {
            return og.substringBefore(" - Hentai").substringBefore(" - Quadrinhos").trim()
        }
        return document.title().substringBefore(" -").trim()
    }

    private fun parseChapters(mangaUrl: String): List<SChapter> {
        // Sempre capítulo único (cada post = 1 quadrinho completo)
        return listOf(
            SChapter.create().apply {
                name = "Capítulo Único"
                url = mangaUrl
                date_upload = 0L
            },
        )
    }

    // ─── Páginas ──────────────────────────────────────────────────────────

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val rawUrl = chapter.url.substringBefore("#")
        val pageUrl = if (rawUrl.startsWith("http")) rawUrl else "$baseUrl$rawUrl"
        val document = client.get(pageUrl).asJsoup()

        val scope: Element = document.selectFirst("div.cn-texts") ?: document

        val images = scope.select("img").mapNotNull { img ->
            val src = img.absUrl("src").ifBlank { img.absUrl("data-src") }
            if (src.isBlank()) return@mapNotNull null

            // Só aceita imagens hospedadas no domínio/CDN do site
            if (!isContentImageUrl(src)) return@mapNotNull null

            // Ignora ads disfarçados de imagem
            val id = img.id()
            if (id.equals("imageAd", ignoreCase = true)) return@mapNotNull null

            val cls = img.className()
            // Aceita só as imagens da galeria (attachment-full)
            val isGallery = cls.contains("attachment-full") ||
                cls.contains("size-full") ||
                img.parent()?.tagName() == "dt"

            if (!isGallery) return@mapNotNull null

            // Ignora thumbs redimensionadas (sufixos tipo -213x300)
            if (resizedImageRegex.containsMatchIn(src)) {
                return@mapNotNull null
            }

            normalizeImageUrl(src)
        }.distinct()

        return images.mapIndexed { i, url -> Page(i, url = pageUrl, imageUrl = url) }
    }

    // ─── Requests de imagem ───────────────────────────────────────────────

    override fun imageRequest(page: Page): Request = Request.Builder()
        .url(page.imageUrl!!)
        .header("Referer", page.url)
        .header(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36",
        )
        .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
        .header("Sec-Fetch-Dest", "image")
        .header("Sec-Fetch-Mode", "no-cors")
        .header("Sec-Fetch-Site", "same-origin")
        .build()
}
