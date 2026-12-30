package eu.kanade.tachiyomi.extension.pt.hentaifusion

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
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class HentaiFusion : KeiSource() {

    // Recentes desativada: o conteudo da home fica na aba Navegar, onde os filtros funcionam.
    override val supportsLatest = false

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
        "category", "tag", "tags", "tipo", "cor", "parodia",
        "page", "author", "wp-json", "feed", "wp-content", "wp-admin",
        "cadastro", "contato", "entrar", "login", "registrar",
    )

    private fun isContentUrl(href: String): Boolean {
        val host = href.substringAfter("://", "").substringBefore("/").substringBefore("?").lowercase()
        if (host != "hentaifusion.me" && host != "www.hentaifusion.me") return false
        val path = href.substringAfter("://", "").substringAfter("/", "")
            .substringBefore("?").substringBefore("#").trim('/').lowercase()
        if (path.isEmpty()) return false
        return path.split("/").none { it in nonContentPaths }
    }

    private fun isContentImage(url: String): Boolean {
        val host = url.substringAfter("://", "").substringBefore("/").lowercase()
        return (host == "hentaifusion.me" || host == "www.hentaifusion.me") &&
            url.contains("/wp-content/uploads/")
    }

    private fun normalizeImageUrl(raw: String): String = raw.trim().replace(resizedImageRegex, "")

    private fun relativeUrl(href: String): String {
        val normalized = href.replaceFirst("https://www.hentaifusion.me", baseUrl)
        return normalized.removePrefix(baseUrl).ifBlank { "/" }
    }

    private fun Element.bestImageUrl(): String {
        val srcset = attr("srcset").ifBlank { attr("data-lazy-srcset") }
        val fromSrcset = srcset.split(",").mapNotNull { entry ->
            val parts = entry.trim().split(Regex("\\s+"))
            val candidate = parts.firstOrNull().orEmpty()
            val width = parts.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0
            candidate.takeIf { it.isNotEmpty() && !it.startsWith("data:") }?.let { it to width }
        }.maxByOrNull { it.second }?.first

        val raw = fromSrcset
            ?: absUrl("data-lazy-src").ifBlank { absUrl("data-src") }.ifBlank { absUrl("src") }
        if (raw.isBlank() || raw.startsWith("data:")) return ""
        val resolved = if (raw.startsWith("http")) raw else "$baseUrl/${raw.trimStart('/')}"
        return normalizeImageUrl(resolved)
    }

    private fun extractTitle(document: Document): String {
        document.selectFirst("h1.post-titulo")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }

        val og = document.selectFirst("meta[property=og:title]")?.attr("content").orEmpty().trim()
        if (og.isNotEmpty()) return og.substringBefore(" - Hentai Fusion").substringBefore(" - ").trim()
        return document.title().substringBefore(" - Hentai Fusion").substringBefore(" - ").trim()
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

        // Pega a maior resolucao disponivel e remove o sufixo -WxH para a capa original.
        val thumb = selectFirst("span.thumb-imagem img, img")
            ?.bestImageUrl()
            .orEmpty()

        return SManga.create().apply {
            this.title = title
            this.thumbnail_url = thumb
            this.url = relativeUrl(href)
        }
    }

    private fun parseListing(document: Document): MangasPage {
        val mangas = document.select("div.thumb-conteudo")
            .mapNotNull { it.toSManga() }
            .distinctBy { it.url }

        val hasNext = document.selectFirst("link[rel=next][href]") != null ||
            document.selectFirst("ul.paginacao li.next a[href]") != null

        return MangasPage(mangas, hasNext)
    }

    // A lista principal (chip Popular / aba Navegar) carrega a home, igual a Recentes fazia.
    override suspend fun getPopularManga(page: Int): MangasPage = getLatestUpdates(page)

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val url = if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/"
        return parseListing(client.get(url).asJsoup())
    }

    // --- Filtros (aba Navegar) ---

    private val categoryOptions = arrayOf(
        "Todas" to "",
        "Hentai" to "hentai",
        "Mangás Hentai" to "mangas-hentai",
        "Doujin" to "doujin",
        "HQ Hentai" to "hq-hentai",
        "Quadrinhos Eróticos" to "quadrinhos-eroticos",
    )

    private val parodiaOptions = arrayOf(
        "Todas" to "",
        "Naruto Hentai" to "naruto-hentai",
        "Dragon Ball Super" to "dragon-ball-super",
    )

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Categorias do site"),
        SelectFilter("Categoria", categoryOptions),
        SelectFilter("Paródia", parodiaOptions),
    )

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val category = filters.filterIsInstance<SelectFilter>()
            .firstOrNull { it.name == "Categoria" }
            ?.selectedSlug()
            .orEmpty()
        val parodia = filters.filterIsInstance<SelectFilter>()
            .firstOrNull { it.name == "Paródia" }
            ?.selectedSlug()
            .orEmpty()
        val q = query.trim()

        val pathSegment = when {
            category.isNotEmpty() -> "category/$category"
            parodia.isNotEmpty() -> "parodia/$parodia"
            else -> null
        }
        if (pathSegment == null && q.isEmpty()) return getLatestUpdates(page)

        val url = buildString {
            append(baseUrl)
            if (pathSegment != null) append("/").append(pathSegment)
            if (page > 1) append("/page/").append(page)
            append("/")
            if (q.isNotEmpty()) append("?s=").append(URLEncoder.encode(q, "UTF-8"))
        }
        return parseListing(client.get(url).asJsoup())
    }

    // --- Detalhes + capitulo unico ---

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
        val genres = (labeledValues(document, "Categorias") + labeledValues(document, "Tags")).distinct()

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
            ?.bestImageUrl()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content").orEmpty()

        val updated = SManga.create().apply {
            this.url = manga.url
            this.title = extractTitle(document)
            this.thumbnail_url = cover
            this.description = description
            this.genre = genres.joinToString(", ")
            this.status = SManga.COMPLETED
        }

        val chapterList = if (fetchChapters) {
            listOf(
                SChapter.create().apply {
                    this.name = "Capítulo Único"
                    this.url = manga.url
                    this.date_upload = date
                    this.chapter_number = 1f
                },
            )
        } else {
            emptyList()
        }

        return SMangaUpdate(updated, chapterList)
    }

    // --- Paginas ---

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val url = if (chapter.url.startsWith("http")) chapter.url else "$baseUrl${chapter.url}"
        val document = client.get(url).asJsoup()

        val images = document.select("ul.post-fotos li img")
            .mapNotNull { img ->
                val raw = listOf(
                    img.absUrl("data-lazy-src"),
                    img.absUrl("data-src"),
                    img.absUrl("src"),
                ).firstOrNull { it.isNotBlank() && !it.startsWith("data:") && isContentImage(it) }
                    ?: return@mapNotNull null
                normalizeImageUrl(raw)
            }
            .distinct()

        return images.mapIndexed { index, imageUrl -> Page(index, url = url, imageUrl = imageUrl) }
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

private class SelectFilter(
    name: String,
    private val options: Array<Pair<String, String>>,
) : Filter.Select<String>(
    name,
    options.map { it.first }.toTypedArray(),
) {
    fun selectedSlug(): String = options.getOrNull(state)?.second.orEmpty()
}
