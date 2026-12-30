package eu.kanade.tachiyomi.extension.pt.hentaitokyo

import eu.kanade.tachiyomi.source.model.Filter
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
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class HentaiTokyo : KeiSource() {

    override val supportsLatest = true

    // Limite so nas paginas HTML: imagens em /wp-content/uploads/ ficam de fora.
    override fun OkHttpClient.Builder.configureClient() = rateLimit(4, 1.seconds) {
        !it.encodedPath.startsWith("/wp-content/uploads/")
    }

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ENGLISH)

    private val resizedImageRegex = Regex(
        "-\\d+x\\d+(?=\\.(?:webp|jpe?g|png|gif)(?:\\?|$))",
        RegexOption.IGNORE_CASE,
    )

    private val nonContentPaths = setOf(
        "cadastro", "contato", "entrar", "registrar", "login",
        "category", "categoria", "tag", "tags", "cor", "tradutor",
        "author", "wp-json", "feed", "page", "galeria",
        "download_manga", "add_favorito",
    )

    private fun isContentUrl(href: String): Boolean {
        if (!href.startsWith(baseUrl)) return false
        val path = href.removePrefix(baseUrl).substringBefore("?").substringBefore("#").trim('/').lowercase()
        if (path.isEmpty()) return false
        return path.split("/").none { it in nonContentPaths }
    }

    private fun isContentImage(url: String): Boolean {
        val host = url.substringAfter("://", "").substringBefore("/").lowercase()
        return (host == "hentaitokyo.net" || host == "www.hentaitokyo.net") &&
            url.contains("/wp-content/uploads/")
    }

    private fun normalizeImageUrl(raw: String): String = raw.trim().replace(resizedImageRegex, "")

    private fun Element.bestImageUrl(): String {
        val fromSrcset = attr("srcset").split(",").mapNotNull { entry ->
            val parts = entry.trim().split(Regex("\\s+"))
            val candidate = parts.firstOrNull().orEmpty()
            val width = parts.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0
            candidate.takeIf { it.isNotEmpty() }?.let { it to width }
        }.maxByOrNull { it.second }?.first

        val raw = fromSrcset ?: absUrl("src").ifBlank { absUrl("data-src") }
        if (raw.isBlank()) return ""
        val resolved = if (raw.startsWith("http")) raw else "$baseUrl/${raw.trimStart('/')}"
        return normalizeImageUrl(resolved)
    }

    private fun extractTitle(document: Document): String {
        document.selectFirst("h1.post-titulo")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }

        val og = document.selectFirst("meta[property=og:title]")?.attr("content").orEmpty().trim()
        if (og.isNotEmpty()) return og.substringBefore(" » ").substringBefore(" - ").trim()
        return document.title().substringBefore(" » ").trim()
    }

    private fun labeledValues(document: Document, label: String): List<String> {
        return document.select("ul.post-itens li").firstOrNull { li ->
            val strong = li.selectFirst("strong") ?: return@firstOrNull false
            strong.text().trim().removeSuffix(":").trim().equals(label, ignoreCase = true)
        }
            ?.select("a[href]")
            ?.map { it.text().trim() }
            ?.filter {
                it.isNotEmpty() &&
                    !it.equals("Login", ignoreCase = true) &&
                    !it.equals("Registre-se", ignoreCase = true)
            }
            .orEmpty()
    }

    private fun parseDate(document: Document): Long {
        val dateText = document.selectFirst("meta[property=article:published_time]")?.attr("content")
            ?: return 0L
        return dateText.take(19).let {
            runCatching { dateFormat.parse(it)?.time }.getOrNull()
        } ?: 0L
    }

    // --- Listagem ---

    private fun Element.toSManga(): SManga? {
        val a = select("a[href]").firstOrNull { it.selectFirst("img") != null }
            ?: selectFirst("a[href]")
            ?: return null
        val href = a.absUrl("href")
        if (href.isBlank() || !isContentUrl(href)) return null

        val title = selectFirst("span.thumb-titulo")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: a.attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null

        val thumb = selectFirst("span.thumb-imagem img, img")
            ?.bestImageUrl()
            .orEmpty()

        return SManga.create().apply {
            this.title = title
            this.thumbnail_url = thumb
            this.url = href.removePrefix(baseUrl)
        }
    }

    private fun parseListing(document: Document): MangasPage {
        val mangas = document.select("div.thumb-conteudo")
            .mapNotNull { it.toSManga() }
            .distinctBy { it.url }

        val hasNext = document.selectFirst("link[rel=next][href]") != null

        return MangasPage(mangas, hasNext)
    }

    override suspend fun getPopularManga(page: Int): MangasPage {
        val url = if (page == 1) {
            "$baseUrl/category/sem-censura/"
        } else {
            "$baseUrl/category/sem-censura/page/$page/"
        }
        return parseListing(client.get(url).asJsoup())
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val url = if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/"
        return parseListing(client.get(url).asJsoup())
    }

    private val categoryOptions = arrayOf(
        "Todas" to "",
        "Sem Censura" to "sem-censura",
        "Hentai" to "hentai",
        "Manga Hentai" to "manga-hentai",
        "Doujinshi" to "doujinshi",
        "Anime Hentai" to "anime-hentai",
        "Cartoon" to "cartoon",
        "Comics" to "comics",
        "Hentai 3D" to "hentai-3d",
        "Hentai com Live Action" to "hentai-com-live-action",
        "JAV" to "jav",
        "Imagens" to "imagens",
        "One Shot" to "one-shot",
    )

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Categorias do site"),
        CategoryFilter(categoryOptions),
    )

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val slug = filters.filterIsInstance<CategoryFilter>()
            .firstOrNull()
            ?.selectedSlug()
            .orEmpty()
        val q = query.trim()

        val url = buildString {
            append(baseUrl)
            if (slug.isNotEmpty()) append("/category/").append(slug)
            if (page > 1) append("/page/").append(page)
            append("/")
            if (q.isNotEmpty()) append("?s=").append(URLEncoder.encode(q, "UTF-8"))
        }
        return parseListing(client.get(url).asJsoup())
    }

    // --- Detalhes + capitulos ---

    private fun mangaUrlFor(manga: SManga): String {
        val url = manga.url
        return if (url.startsWith("http")) url else "$baseUrl/${url.trimStart('/')}"
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.pathSegments.none { it.isNotBlank() }) return null
        val fullUrl = url.toString()
        if (!isContentUrl(fullUrl)) return null
        return fetchMangaUpdate(
            SManga.create().apply { this.url = url.encodedPath },
            emptyList(),
            true,
            false,
        ).manga
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(mangaUrlFor(manga)).asJsoup()

        val date = parseDate(document)
        val translator = labeledValues(document, "Tradutor").joinToString(", ").ifBlank { null }
        val genres = (labeledValues(document, "Categorias") + labeledValues(document, "Tags")).distinct()
        val author = labeledValues(document, "Artista").joinToString(", ").ifBlank { null }

        val description = document.select("div.post-texto p")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n")
            .ifBlank {
                document.selectFirst("div.post-texto")?.text()?.trim()
                    ?.replaceFirst(Regex("(?i)^\\s*Sinopse\\s*:?\\s*"), "")
                    .orEmpty()
            }
            .ifBlank {
                document.selectFirst("meta[property=og:description]")?.attr("content")?.trim().orEmpty()
            }

        val cover = document.selectFirst("div.post-capa img")
            ?.let { it.absUrl("src").ifBlank { it.absUrl("data-src") } }
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content").orEmpty()

        val updated = SManga.create().apply {
            this.url = manga.url
            this.title = extractTitle(document)
            this.thumbnail_url = cover
            this.description = description
            this.genre = genres.joinToString(", ")
            this.author = author
            this.status = SManga.COMPLETED
        }

        val chapterList = if (fetchChapters) {
            parseChapters(document, manga.url, date, translator)
        } else {
            emptyList()
        }

        return SMangaUpdate(updated, chapterList)
    }

    private fun parseChapters(
        document: Document,
        mangaUrl: String,
        date: Long,
        translator: String?,
    ): List<SChapter> {
        val volumeChapters = parseVolumeChapters(document, date, translator)
        if (volumeChapters.isNotEmpty()) return numberChapters(volumeChapters)

        val tabChapters = parseTabChapters(document, mangaUrl, date, translator)
        if (tabChapters.isNotEmpty()) return numberChapters(tabChapters)

        return listOf(
            SChapter.create().apply {
                this.name = "Capítulo Único"
                this.url = mangaUrl
                this.date_upload = date
                this.scanlator = translator
                this.chapter_number = 1f
            },
        )
    }

    private fun parseVolumeChapters(
        document: Document,
        date: Long,
        translator: String?,
    ): List<SChapter> {
        return document.select("div.dropdown-lista-eps a[href], ul.dropdown-lista-eps a[href]")
            .mapNotNull { a ->
                val href = a.absUrl("href")
                if (!href.startsWith(baseUrl)) return@mapNotNull null
                val name = a.text().trim().ifBlank { a.attr("title").trim() }
                if (name.isEmpty()) return@mapNotNull null
                href.removePrefix(baseUrl) to name
            }
            .distinctBy { it.first }
            .map { (url, name) ->
                SChapter.create().apply {
                    this.name = name
                    this.url = url
                    this.date_upload = date
                    this.scanlator = translator
                }
            }
    }

    private fun parseTabChapters(
        document: Document,
        mangaUrl: String,
        date: Long,
        translator: String?,
    ): List<SChapter> {
        return document.select("div.galeriaTabItem").mapNotNull { item ->
            val tab = item.selectFirst("div.galeriaTab[data-id], .galeriaTab[data-id]") ?: return@mapNotNull null
            val dataId = tab.attr("data-id").trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null

            val capTitle = item.selectFirst("div.galeriaTabCapitulo, .galeriaTabCapitulo")?.text()?.trim().orEmpty()
            val subTitle = item.selectFirst("div.galeriaTabTitulo, .galeriaTabTitulo")?.text()?.trim().orEmpty()
            val name = buildString {
                append(capTitle.ifBlank { "Capitulo $dataId" })
                if (subTitle.isNotEmpty() && !subTitle.equals(capTitle, ignoreCase = true)) {
                    append(" - ")
                    append(subTitle)
                }
            }

            SChapter.create().apply {
                this.name = name
                this.url = "$mangaUrl#cap$dataId"
                this.date_upload = date
                this.scanlator = translator
            }
        }.distinctBy { it.url }
    }

    private fun numberChapters(chapters: List<SChapter>): List<SChapter> = chapters.mapIndexed { index, chapter ->
        chapter.apply { chapter_number = (index + 1).toFloat() }
    }

    // --- Paginas ---

    private fun isJunkImage(img: Element, url: String): Boolean {
        if (img.id().equals("imageAd", ignoreCase = true)) return true
        if (img.hasClass("wp-smiley")) return true

        val alt = img.attr("alt")
        if (alt.equals("Foto final", ignoreCase = true)) return true
        if (alt.contains("Credito", ignoreCase = true)) return true
        if (alt.contains("Doacao", ignoreCase = true)) return true
        if (alt.contains("Telegram", ignoreCase = true)) return true

        if (img.parents().any { it.hasClass("imagemFinalGlobal") }) return true
        if (url.contains("Credito-MH", ignoreCase = true)) return true
        if (url.contains("QR-CODE", ignoreCase = true) || url.contains("DOACAO", ignoreCase = true)) return true
        if (url.contains("TELEGRAM", ignoreCase = true)) return true

        return false
    }

    private fun extractImagesFromScope(scope: Element, selector: String): List<String> {
        return scope.select(selector).mapNotNull { img ->
            val candidates = listOf(img.absUrl("data-src"), img.absUrl("src"))
                .filter { it.isNotBlank() && !it.startsWith("data:") }
            val raw = candidates.firstOrNull { isContentImage(it) } ?: return@mapNotNull null
            if (isJunkImage(img, raw)) return@mapNotNull null
            raw.trim()
        }.distinct()
    }

    private fun extractPostId(document: Document): String? {
        val href = document.selectFirst("a[href*='/add_favorito/']")?.attr("href")
            ?: document.selectFirst("a[href*='/download_manga/']")?.attr("href")
            ?: return null
        return Regex("""/(?:add_favorito|download_manga)/(\d+)""").find(href)?.groupValues?.getOrNull(1)
    }

    private fun parseGalleryReaderPages(html: String): List<String> {
        val match = Regex("""var\s+pages\s*=\s*(\[.*?]);""", RegexOption.DOT_MATCHES_ALL)
            .find(html) ?: return emptyList()

        return try {
            val array = JSONArray(match.groupValues[1])
            (0 until array.length()).mapNotNull { index ->
                array.optString(index).trim().takeIf { it.startsWith("http") }
            }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val rawUrl = chapter.url.substringBefore("#")
        val anchor = chapter.url.substringAfter("#", "")
        val dataId = when {
            anchor.startsWith("cap") -> anchor.removePrefix("cap")
            anchor.startsWith("galeria-") -> anchor.removePrefix("galeria-")
            else -> ""
        }.takeIf { it.isNotEmpty() }

        val pageUrl = if (rawUrl.startsWith("http")) rawUrl else "$baseUrl$rawUrl"
        val document = client.get(pageUrl).asJsoup()

        val images = if (dataId != null) {
            val scope = document.selectFirst("div.galeriaConteudo#galeria-$dataId")
                ?: document.selectFirst("#galeria-$dataId")
                ?: document
            extractImagesFromScope(scope, "img")
        } else {
            extractImagesFromScope(
                document,
                "div.post-box ul.post-fotos li img, " +
                    "div.post-box div.galeriaHtml img, " +
                    "div.listaImagens ul.post-fotos li img, " +
                    "div.listaImagens div.galeriaHtml img",
            )
        }

        val resolved = if (images.isNotEmpty()) {
            images
        } else {
            val postId = extractPostId(document)
            if (postId == null) {
                emptyList()
            } else {
                val galleryUrl = "$baseUrl/galeria?id=$postId&img=1"
                val html = client.get(galleryUrl, ensureSuccess = false).use { response ->
                    if (response.isSuccessful) response.body.string() else ""
                }
                if (html.isBlank()) emptyList() else parseGalleryReaderPages(html)
            }
        }

        return resolved.mapIndexed { index, url -> Page(index, url = pageUrl, imageUrl = url) }
    }

    // --- Imagem ---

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

private class CategoryFilter(
    private val options: Array<Pair<String, String>>,
) : Filter.Select<String>(
    "Categoria",
    options.map { it.first }.toTypedArray(),
) {
    fun selectedSlug(): String = options.getOrNull(state)?.second.orEmpty()
}
