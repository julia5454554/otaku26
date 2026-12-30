package eu.kanade.tachiyomi.extension.pt.muitohentai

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
import kotlin.time.Duration.Companion.seconds

@Source
abstract class MuitoHentai : KeiSource() {

    // Recentes = /mangas/; Populares/Navegar = /ranking-mangas (conteudos distintos).
    override val supportsLatest = true

    // O CDN de imagens (muitohentai.club) derruba a conexao sem Referer; imagens nao contam no rate limit.
    override fun OkHttpClient.Builder.configureClient() = rateLimit(4, 1.seconds) {
        !it.host.endsWith("muitohentai.club")
    }

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/121.0.0.0 Safari/537.36"

    // Prefixos de paginas de HQ/manga do site (o /hentai/ e video e fica de fora).
    private val contentPrefixes = setOf(
        "hentai-manga",
        "manhwa",
        "hq-ero",
        "parody-manga",
        "parody-hq",
    )

    private val nonContentPaths = setOf(
        "mangas", "manga", "ranking-mangas", "ranking-hentais", "ranking-do-site",
        "buscar", "buscar-manga", "genero", "generos-dos-mangas", "generos-dos-hentais",
        "hentai", "info", "arquivos", "wp-content", "wp-json", "login", "cadastro",
        "forum", "comunidade", "dmca.html", "recovery-password",
    )

    private fun isContentUrl(href: String): Boolean {
        if (href.isBlank()) return false
        val clean = href.substringBefore("?").substringBefore("#")
        val host = clean.substringAfter("://", "").substringBefore("/").lowercase()
        if (host != "www.muitohentai.com" && host != "muitohentai.com") return false
        val path = clean.substringAfter("://", "").substringAfter("/", "").trim('/')
        if (path.isEmpty()) return false
        val first = path.substringBefore("/").lowercase()
        if (first in nonContentPaths) return false
        return first in contentPrefixes
    }

    private fun relativeUrl(href: String): String {
        val normalized = href.replaceFirst("https://muitohentai.com", baseUrl)
        return normalized.removePrefix(baseUrl).ifBlank { "/" }
    }

    private fun mangaUrlFor(manga: SManga): String {
        val url = manga.url
        return if (url.startsWith("http")) url else "$baseUrl/${url.trimStart('/')}"
    }

    private fun selectedPath(filters: FilterList, name: String): String = filters.filterIsInstance<SelectFilter>()
        .firstOrNull { it.name == name }
        ?.selectedPath()
        .orEmpty()

    // --- Listagem /mangas/ (lista em article.item.tvshows) ---

    private fun Element.cardToSManga(): SManga? {
        val link = selectFirst("h3 a[href]") ?: selectFirst("a[href]") ?: return null
        val href = link.absUrl("href")
        if (href.isBlank() || !isContentUrl(href)) return null

        val title = link.text().trim().takeIf { it.isNotEmpty() }
            ?: selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null

        // Poster original em webp (ex.: 1280x1844) servido direto pelo CDN.
        val img = selectFirst(".poster img[src]") ?: selectFirst("img[src]") ?: return null
        val cover = img.absUrl("src").trim()

        return SManga.create().apply {
            this.title = title
            this.thumbnail_url = cover
            this.url = relativeUrl(href)
        }
    }

    // --- Ranking /ranking-mangas (ul.ul_sidebar li) ---

    private fun Element.rankingToSManga(): SManga? {
        val link = select("a.series[href]").firstOrNull { it.text().trim().isNotEmpty() } ?: return null
        val href = link.absUrl("href")
        if (href.isBlank() || !isContentUrl(href)) return null

        val title = link.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val cover = selectFirst("img[src]")?.absUrl("src")?.trim().orEmpty()

        return SManga.create().apply {
            this.title = title
            this.thumbnail_url = cover
            this.url = relativeUrl(href)
        }
    }

    private fun hasNextPage(document: Document): Boolean = document.select("a[href]").any { a ->
        val text = a.text().trim()
        text == "»" || text.equals("Próximo", ignoreCase = true) || text.startsWith("Próximo", ignoreCase = true)
    }

    private suspend fun fetchMangaList(url: String): MangasPage {
        val document = client.get(url).asJsoup()
        val mangas = document.select("article.item")
            .mapNotNull { it.cardToSManga() }
            .distinctBy { it.url }
        return MangasPage(mangas, hasNextPage(document))
    }

    private suspend fun fetchRanking(page: Int): MangasPage {
        val url = "$baseUrl/ranking-mangas" + if (page > 1) "?paginacao=$page" else ""
        val document = client.get(url).asJsoup()
        val mangas = document.select("ul.ul_sidebar li")
            .mapNotNull { it.rankingToSManga() }
            .distinctBy { it.url }
        return MangasPage(mangas, hasNextPage(document))
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = fetchMangaList("$baseUrl/mangas/" + if (page > 1) "$page" else "")

    override suspend fun getPopularManga(page: Int): MangasPage = fetchRanking(page)

    // --- Filtros (aba Navegar) ---

    private val genreOptions = arrayOf(
        "Todos" to "",
        "Aventura" to "aventura",
        "Anal" to "anal",
        "Boquete" to "boquete",
        "Brinquedos" to "brinquedos",
        "Comédia" to "comedia",
        "Dark Skin" to "dark-skin",
        "Drama" to "drama",
        "Ecchi" to "ecchi",
        "Enfermeira" to "enfermeira",
        "Esporte" to "esporte",
        "Ficção" to "ficcao",
        "Futanari" to "futanari",
        "Harém" to "harem",
        "Incesto" to "incesto",
        "Magia" to "magia",
        "Masturbação" to "masturbacao",
        "Milf" to "milf",
        "Mistério" to "misterio",
        "Monstros" to "monstros",
        "Netorare" to "netorare",
        "Peitões" to "peitoes",
        "Professora" to "professora",
        "Romance" to "romance",
        "Seinen" to "seinen",
        "Sobrenatural" to "sobrenatural",
        "Tentáculos" to "tentaculos",
        "Vampiros" to "vampiros",
        "Vida Escolar" to "vida-escolar",
        "Virgem" to "virgem",
        "Yaoi" to "yaoi",
        "Yuri" to "yuri",
    )

    private val letterOptions = arrayOf(
        "Todas" to "",
        "0-9" to "0-9",
        "A" to "a", "B" to "b", "C" to "c", "D" to "d", "E" to "e", "F" to "f",
        "G" to "g", "H" to "h", "I" to "i", "J" to "j", "K" to "k", "L" to "l",
        "M" to "m", "N" to "n", "O" to "o", "P" to "p", "Q" to "q", "R" to "r",
        "S" to "s", "T" to "t", "U" to "u", "V" to "v", "W" to "w", "X" to "x",
        "Y" to "y", "Z" to "z",
    )

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        Filter.Header("Filtros do Muito Hentai"),
        SelectFilter("Gênero", genreOptions),
        SelectFilter("Letra", letterOptions),
    )

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val q = query.trim()
        if (q.isNotEmpty()) {
            // A busca do site (/buscar-manga/?q=) nao pagina.
            if (page > 1) return MangasPage(emptyList(), false)
            val document = client.get("$baseUrl/buscar-manga/?q=${URLEncoder.encode(q, "UTF-8")}").asJsoup()
            val mangas = document.select("article.item")
                .mapNotNull { it.cardToSManga() }
                .distinctBy { it.url }
            return MangasPage(mangas, false)
        }

        val genre = selectedPath(filters, "Gênero")
        val letter = selectedPath(filters, "Letra")

        // O site aceita um filtro por vez: genero tem prioridade sobre letra.
        val url = when {
            genre.isNotEmpty() -> "$baseUrl/mangas/genero/$genre" + if (page > 1) "/$page" else ""
            letter.isNotEmpty() -> "$baseUrl/mangas/letra/$letter" + if (page > 1) "/$page" else "/"
            else -> return getPopularManga(page)
        }
        return fetchMangaList(url)
    }

    // --- Detalhe + capitulos ---

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!isContentUrl(url.toString())) return null
        val manga = SManga.create().apply { this.url = url.encodedPath }
        return fetchMangaUpdate(manga, emptyList(), true, false).manga.takeIf { it.title.isNotBlank() }
    }

    private fun parseDescription(document: Document): String {
        val block = document.select("div.backgroundpost").firstOrNull { bg ->
            bg.selectFirst("div.titlebars")?.text()?.contains("Sinopse", ignoreCase = true) == true
        } ?: return ""
        val text = block.text().trim().replaceFirst(Regex("^Sinopse\\s*"), "").trim()
        if (text.isEmpty() || text.startsWith("Sem sinopse", ignoreCase = true)) return ""
        return text
    }

    private fun chapterRegex() = Regex("/capitulo-(\\d+)")

    private fun parseChapters(document: Document): List<SChapter> {
        return document.select("a[href*='capitulo-']")
            .mapNotNull { a ->
                val href = a.absUrl("href")
                val match = chapterRegex().find(href) ?: return@mapNotNull null
                val number = match.groupValues[1].toFloatOrNull() ?: return@mapNotNull null
                val fallback = "Capítulo ${match.groupValues[1]}"
                val caption = a.closest(".caption") ?: a.parent()
                val base = caption?.selectFirst("p")?.text()?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
                val sub = a.text().trim()
                val genericSub = Regex("^cap[ií]tulo\\s*\\d+$", RegexOption.IGNORE_CASE).matches(sub)
                val name = if (sub.isEmpty() || genericSub) base else "$base - $sub"

                SChapter.create().apply {
                    this.name = name
                    this.url = relativeUrl(href)
                    this.chapter_number = number
                }
            }
            .distinctBy { it.url }
            .sortedBy { it.chapter_number }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(mangaUrlFor(manga)).asJsoup()

        val title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.title().substringBefore(" traduzido").trim()

        // Capa original: img.alignnone do post (posters em webp 1280x1844 no CDN).
        val cover = document.selectFirst("img.alignnone[src]")?.absUrl("src")?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("img[src*='/posters']")?.absUrl("src")?.trim().orEmpty()

        val genres = document.select("a[href*='/mangas/genero/']")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        val updated = SManga.create().apply {
            this.url = manga.url
            this.title = title
            this.thumbnail_url = cover
            this.description = parseDescription(document)
            this.genre = genres.joinToString(", ")
        }

        val chapterList = if (fetchChapters) parseChapters(document) else emptyList()
        return SMangaUpdate(updated, chapterList)
    }

    // --- Paginas ---

    private val arrayRegex = Regex("var\\s+arr\\s*=\\s*(\\[.*?\\])\\s*;", RegexOption.DOT_MATCHES_ALL)

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = if (chapter.url.startsWith("http")) chapter.url else "$baseUrl${chapter.url}"
        val document = client.get(chapterUrl).asJsoup()
        val html = document.outerHtml()

        val images = linkedSetOf<String>()

        // Primeira pagina vem no DOM; as demais no array JS "var arr = [...]".
        document.select("#gallery_imgs_manga img[src]").forEach { img ->
            val url = img.absUrl("src").trim()
            if (url.startsWith("http")) images.add(url)
        }

        arrayRegex.find(html)?.groupValues?.get(1)?.let { raw ->
            runCatching {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val url = arr.optString(i).trim()
                    if (url.startsWith("http")) images.add(url)
                }
            }
        }

        if (images.isEmpty()) {
            document.select("img[src*='/arquivos/images/']").forEach { img ->
                val url = img.absUrl("src").trim()
                if (url.startsWith("http")) images.add(url)
            }
        }

        return images.mapIndexed { index, imageUrl ->
            Page(index, url = chapterUrl, imageUrl = imageUrl)
        }
    }

    // --- Imagem ---

    override fun imageRequest(page: Page): Request = Request.Builder()
        .url(page.imageUrl!!)
        .header("Referer", "$baseUrl/")
        .header("User-Agent", userAgent)
        .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
        .build()
}

private class SelectFilter(
    name: String,
    private val options: Array<Pair<String, String>>,
) : Filter.Select<String>(
    name,
    options.map { it.first }.toTypedArray(),
) {
    fun selectedPath(): String = options.getOrNull(state)?.second.orEmpty()
}
