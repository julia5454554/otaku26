package eu.kanade.tachiyomi.extension.pt.onihentai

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
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Source
abstract class OniHentai : KeiSource() {

    override val supportsLatest = true

    // Only throttle the HTML site; the image CDN answers covers in bursts.
    override fun OkHttpClient.Builder.configureClient() = rateLimit(5, 1.seconds) { it.host == "onihentai.com" }

    // Cover fetches reuse source.headers: drop the cross-origin Origin and send a full browser UA.
    override fun Headers.Builder.configureHeaders(): Headers.Builder = apply {
        removeAll("Origin")
        set(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/131.0.0.0 Mobile Safari/537.36",
        )
        set("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
    }

    // ─── Listagens ───────────────────────────────────────────────────────

    // Aba Popular: só obras do gênero Doujinshi, ordenadas por popularidade.
    override suspend fun getPopularManga(page: Int): MangasPage = parseListing(client.get(listingUrl("popular", page, genre = "doujinshi")).asJsoup(), page)

    override suspend fun getLatestUpdates(page: Int): MangasPage = parseListing(client.get(listingUrl(null, page)).asJsoup(), page)

    private fun listingUrl(sort: String?, page: Int, genre: String? = null): String = "$baseUrl/obras".toHttpUrl().newBuilder().apply {
        if (genre != null) addQueryParameter("genres", genre)
        if (sort != null) addQueryParameter("sort", sort)
        addQueryParameter("page", page.toString())
    }.build().toString()

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val q = query.trim()
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.selectedValue().orEmpty()
        val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.selectedValue().orEmpty()
        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.selectedValue().orEmpty()
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.selectedValue().orEmpty()

        val builder = (if (q.isEmpty()) "$baseUrl/obras" else "$baseUrl/busca").toHttpUrl().newBuilder()
        if (q.isNotEmpty()) builder.addQueryParameter("q", q)
        if (genre.isNotEmpty()) builder.addQueryParameter("genres", genre)
        if (status.isNotEmpty()) builder.addQueryParameter("status", status)
        if (type.isNotEmpty()) builder.addQueryParameter("type", type)
        if (sort.isNotEmpty()) builder.addQueryParameter("sort", sort)
        builder.addQueryParameter("page", page.toString())

        return parseListing(client.get(builder.build()).asJsoup(), page)
    }

    private fun parseListing(document: Document, page: Int): MangasPage {
        val mangas = document.select("article")
            .mapNotNull { it.toSManga() }
            .distinctBy { it.url }

        val nextPage = Regex("""[?&]page=${page + 1}(?:&|#|$)""")
        val hasNext = document.select("a[href]").any { nextPage.containsMatchIn(it.absUrl("href")) }

        return MangasPage(mangas, hasNext)
    }

    private fun Element.toSManga(): SManga? {
        val link = selectFirst("h3 a[href]") ?: return null
        val href = link.absUrl("href").trim()
        if (!href.startsWith("$baseUrl/obra/")) return null

        val title = link.text().trim().takeIf { it.isNotEmpty() } ?: return null
        val thumb = coverUrl(selectFirst("img"))

        return SManga.create().apply {
            this.title = title
            thumbnail_url = thumb
            url = href.removePrefix(baseUrl)
        }
    }

    /** Largest candidate in the card's srcSet, promoted to the 960w -lg file. */
    private fun coverUrl(img: Element?): String {
        if (img == null) return ""
        val best = img.attr("srcset")
            .split(',')
            .mapNotNull { part ->
                val bits = part.trim().split(srcsetSplitRegex)
                val url = bits.firstOrNull().orEmpty()
                if (!url.startsWith("http")) return@mapNotNull null
                val width = bits.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0
                url to width
            }
            .maxByOrNull { it.second }
            ?.first

        val raw = best
            ?: img.absUrl("src").takeIf { it.isNotBlank() }
            ?: img.absUrl("data-src")

        return raw.orEmpty().replace(thumbSizeRegex, "-lg.webp")
    }

    // ─── Detalhes e capítulos ────────────────────────────────────────────

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val segments = url.encodedPath.trim('/').split('/')
        if (segments.size < 2 || segments[0] != "obra") return null
        return fetchMangaUpdate(
            SManga.create().apply { this.url = "/obra/${segments[1]}" },
            emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        ).manga
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga)).asJsoup()
        val updated = parseDetails(document, manga.url)
        val chapterList = if (fetchChapters) parseAllChapters(document, manga.url) else emptyList()
        return SMangaUpdate(updated, chapterList)
    }

    private fun parseDetails(document: Document, mangaUrl: String): SManga = SManga.create().apply {
        url = mangaUrl
        title = document.selectFirst("h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()

        thumbnail_url = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim().orEmpty()
            .replace(thumbSizeRegex, "-lg.webp")

        description = document.selectFirst("p.whitespace-pre-line")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim().orEmpty()

        val statusClass = document.select("span[class*=bg-status-]").firstOrNull()?.className().orEmpty()
        status = when {
            statusClass.contains("bg-status-ongoing") -> SManga.ONGOING
            statusClass.contains("bg-status-completed") -> SManga.COMPLETED
            statusClass.contains("bg-status-hiatus") -> SManga.ON_HIATUS
            statusClass.contains("bg-status-cancelled") -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }

        author = detailValue(document, "Autor")
        artist = detailValue(document, "Artista")

        genre = detailElement(document, "Gêneros")
            ?.select("a[href^=/genero/]")
            ?.map { it.text().trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?.joinToString(", ")
            .orEmpty()
    }

    private fun detailElement(document: Document, label: String): Element? {
        val dt = document.select("dt").firstOrNull { it.text().trim().equals(label, ignoreCase = true) }
            ?: return null
        return dt.nextElementSibling()
    }

    private fun detailValue(document: Document, label: String): String = detailElement(document, label)?.text()?.trim().orEmpty()

    private suspend fun parseAllChapters(firstDocument: Document, mangaUrl: String): List<SChapter> {
        val result = LinkedHashMap<String, SChapter>()
        val prefix = "$baseUrl${mangaUrl.trimEnd('/')}/"
        val visited = HashSet<String>()

        var document: Document? = firstDocument
        var guard = 0
        while (document != null && guard++ < 100) {
            document.select("section#capitulos a[href]").forEach { a ->
                val href = a.absUrl("href").substringBefore("#").trim()
                if (!href.startsWith(prefix) || !href.contains("/capitulo-")) return@forEach
                val path = href.removePrefix(baseUrl)
                if (result.containsKey(path)) return@forEach

                val name = a.selectFirst("span.text-sm")?.text()?.trim()
                    ?: a.selectFirst("span")?.text()?.trim()
                    ?: "Capítulo"
                val date = a.selectFirst("time[datetime]")?.attr("datetime")
                    ?.let { Instant.parseOrNull(it)?.toEpochMilliseconds() }
                    ?: 0L

                result[path] = SChapter.create().apply {
                    this.url = path
                    this.name = name
                    date_upload = date
                    chapter_number = parseChapterNumber(path)
                }
            }

            val nextHref = (
                document.selectFirst("section#capitulos a[href*=capitulos]")
                    ?: document.selectFirst("a[href*=capitulos]")
                )
                ?.absUrl("href")
                ?.substringBefore("#")
                ?.trim()
            document = if (!nextHref.isNullOrBlank() && nextHref.startsWith(baseUrl) && visited.add(nextHref)) {
                client.get(nextHref).asJsoup()
            } else {
                null
            }
        }

        return result.values.sortedWith(compareBy<SChapter>({ it.chapter_number }, { it.name }))
    }

    private fun parseChapterNumber(url: String): Float {
        val match = chapterNumberRegex.find(url) ?: return -1f
        val whole = match.groupValues[1]
        val frac = match.groupValues.getOrNull(2).orEmpty()
        return (if (frac.isEmpty()) whole else "$whole.$frac").toFloatOrNull() ?: -1f
    }

    // ─── Páginas ─────────────────────────────────────────────────────────

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val pageUrl = getChapterUrl(chapter)
        val document = client.get(pageUrl).asJsoup()

        val images = document.select("img[data-position]")
            .sortedBy { it.attr("data-position").toIntOrNull() ?: Int.MAX_VALUE }
            .mapNotNull { img ->
                val src = img.absUrl("src").trim().ifBlank { img.absUrl("data-src").trim() }
                if (!src.startsWith("https://api.onihentai.com/media/")) return@mapNotNull null
                src
            }
            .distinct()

        return images.mapIndexed { i, imageUrl -> Page(i, url = pageUrl, imageUrl = imageUrl) }
    }

    // ─── Requests de imagem ──────────────────────────────────────────────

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

    // ─── Filtros ─────────────────────────────────────────────────────────

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        GenreFilter(),
        StatusFilter(),
        TypeFilter(),
        SortFilter(),
    )

    companion object {
        private val chapterNumberRegex = Regex("""/capitulo-(\d+)(?:-(\d+))?""")
        private val thumbSizeRegex = Regex("""-(?:sm|md)(?=\.webp)""", RegexOption.IGNORE_CASE)
        private val srcsetSplitRegex = Regex("""\s+""")
    }
}

private open class UriPartFilter(
    displayName: String,
    private val options: Array<Pair<String, String>>,
) : Filter.Select<String>(displayName, options.map { it.first }.toTypedArray()) {
    fun selectedValue(): String = options[state].second
}

private class GenreFilter : UriPartFilter("Gênero", genreOptions)
private class StatusFilter : UriPartFilter("Status", statusOptions)
private class TypeFilter : UriPartFilter("Tipo", typeOptions)
private class SortFilter : UriPartFilter("Ordenar por", sortOptions)

private val genreOptions = arrayOf(
    "Todos" to "",
    "Ação" to "acao",
    "Action" to "action",
    "Adult" to "adult",
    "Adultério" to "adulterio",
    "Adulto" to "adulto",
    "Adventure" to "adventure",
    "Ahegao" to "ahegao",
    "AmorPuro" to "amorpuro",
    "Anal" to "anal",
    "App" to "app",
    "Artes Marciais" to "artes-marciais",
    "Atleta" to "atleta",
    "Aventura" to "aventura",
    "BBW" to "bbw",
    "BDSM" to "bdsm",
    "Biquíni" to "biquini",
    "Bondage" to "bondage",
    "Boquete" to "boquete",
    "Brinquedos" to "brinquedos",
    "Bunda Grande" to "bunda-grande",
    "Camisinha" to "camisinha",
    "Campus" to "campus",
    "Cartoon" to "cartoon",
    "Casada" to "casada",
    "Chantagem" to "chantagem",
    "Club" to "club",
    "Clube" to "clube",
    "Colegial" to "colegial",
    "Comédia" to "comedia",
    "Comedy" to "comedy",
    "Creampie" to "creampie",
    "Dark Skin" to "dark-skin",
    "Demonio" to "demonio",
    "Demônios" to "demonios",
    "Dormindo" to "dormindo",
    "Doujinshi" to "doujinshi",
    "Drama" to "drama",
    "Dupla Penetracao" to "dupla-penetracao",
    "Ecchi" to "ecchi",
    "Elfa" to "elfa",
    "Elfas" to "elfas",
    "Empregada" to "empregada",
    "Enfermeira" to "enfermeira",
    "Enfermeiras" to "enfermeiras",
    "Escolar" to "escolar",
    "Esporte" to "esporte",
    "Esportes" to "esportes",
    "Estrupo" to "estrupo",
    "Estupro" to "estupro",
    "Exibicionismo" to "exibicionismo",
    "Familia" to "familia",
    "Fantasia" to "fantasia",
    "Femdom" to "femdom",
    "Ficção" to "ficcao",
    "Ficcao Cientifica" to "ficcao-cientifica",
    "Filmando" to "filmando",
    "FOODDELIVERY" to "fooddelivery",
    "Futanari" to "futanari",
    "Grávida" to "gravida",
    "Grupal" to "grupal",
    "Gyaru" to "gyaru",
    "Hardcore" to "hardcore",
    "Harém" to "harem",
    "Hentai" to "hentai",
    "Hentai Sem Censura" to "hentai-sem-censura",
    "História" to "historia",
    "Historical" to "historical",
    "Histórico" to "historico",
    "Horror" to "horror",
    "HQs" to "hqs",
    "Incesto" to "incesto",
    "Irmã" to "irma",
    "Isekai" to "isekai",
    "Josei" to "josei",
    "Lactação" to "lactacao",
    "Lingerie" to "lingerie",
    "Madrasta" to "madrasta",
    "Mãe" to "mae",
    "Magia" to "magia",
    "Mangá Hentai" to "manga-hentai",
    "Manhwa" to "manhwa",
    "Manhwa Hentai" to "manhwa-hentai",
    "Massagem" to "massagem",
    "Masturbação" to "masturbacao",
    "Mature" to "mature",
    "Milf" to "milf",
    "Militar" to "militar",
    "Mind Break" to "mind-break",
    "Mind Control" to "mind-control",
    "Misterio" to "misterio",
    "Monstros" to "monstros",
    "Nacional" to "nacional",
    "Nerd" to "nerd",
    "Netorare" to "netorare",
    "Netori" to "netori",
    "Novel" to "novel",
    "NTL" to "ntl",
    "NTR" to "ntr",
    "Óculos" to "oculos",
    "One shot" to "one-shot",
    "Oral" to "oral",
    "Orgia" to "orgia",
    "Paizuri" to "paizuri",
    "Peitinhos" to "peitinhos",
    "Peitões" to "peitoes",
    "Peitos Grande" to "peitos-grande",
    "Pelos Pubianos" to "pelos-pubianos",
    "Pornhwa" to "pornhwa",
    "Professor(a)" to "professor-a",
    "Professora" to "professora",
    "Prostituição" to "prostituicao",
    "Psicológico" to "psicologico",
    "Raio-X" to "raio-x",
    "Relacionamento secreto" to "relacionamento-secreto",
    "Revenge" to "revenge",
    "Romance" to "romance",
    "Samurai" to "samurai",
    "School Life" to "school-life",
    "Sci-fi" to "sci-fi",
    "Seinen" to "seinen",
    "Sem Censura" to "sem-censura",
    "Shounen Ai" to "shounen-ai",
    "Sistema" to "sistema",
    "Slice of Life" to "slice-of-life",
    "SM" to "sm",
    "Smut" to "smut",
    "Sobrenatural" to "sobrenatural",
    "Sports" to "sports",
    "Submissao" to "submissao",
    "Super poderes" to "super-poderes",
    "Supernatural" to "supernatural",
    "Tia" to "tia",
    "Tomboy" to "tomboy",
    "Tomgirl" to "tomgirl",
    "Tragédia" to "tragedia",
    "Traicao" to "traicao",
    "Tsundere" to "tsundere",
    "Vida Cotidiana" to "vida-cotidiana",
    "Vida Escolar" to "vida-escolar",
    "Vingança" to "vinganca",
    "Virgem" to "virgem",
    "Vizinha" to "vizinha",
    "Voyeur" to "voyeur",
    "Webtoon" to "webtoon",
    "Yandere" to "yandere",
    "Yaoi" to "yaoi",
    "Yuri" to "yuri",
)

private val statusOptions = arrayOf(
    "Todos" to "",
    "Em lançamento" to "ONGOING",
    "Completo" to "COMPLETED",
    "Em hiato" to "HIATUS",
    "Cancelado" to "CANCELLED",
)

private val typeOptions = arrayOf(
    "Todos" to "",
    "Mangá" to "MANGA",
    "Manhwa" to "MANHWA",
    "Manhua" to "MANHUA",
    "Webtoon" to "WEBTOON",
    "Outro" to "OTHER",
)

private val sortOptions = arrayOf(
    "Últimas atualizações" to "",
    "Recém-publicados" to "new",
    "A–Z" to "az",
    "Mais bem avaliados" to "rating",
    "Mais lidos" to "popular",
)
