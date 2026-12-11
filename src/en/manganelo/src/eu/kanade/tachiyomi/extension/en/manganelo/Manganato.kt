package eu.kanade.tachiyomi.extension.en.manganelo

import eu.kanade.tachiyomi.multisrc.mangabox.ApiResponse
import eu.kanade.tachiyomi.multisrc.mangabox.GenreFilter
import eu.kanade.tachiyomi.multisrc.mangabox.MangaBox
import eu.kanade.tachiyomi.multisrc.mangabox.SortFilter
import eu.kanade.tachiyomi.multisrc.mangabox.StatusFilter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.utils.asJsoup
import keiyoushi.utils.parseAs
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import org.jsoup.nodes.Document
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class Manganato : MangaBox() {

    private val hasNewFrontend: Boolean
        get() = baseUrl.contains("natumanga.com") || baseUrl.contains("natomanga.com")

    override fun getMangaUrl(manga: SManga): String {
        if (LEGACY_DOMAINS.any { manga.url.startsWith(it) }) {
            throw Exception(MIGRATE_MESSAGE)
        }
        return super.getMangaUrl(manga)
    }

    // ============================== New frontend ==============================

    override fun parsePopularManga(response: Response): MangasPage = if (hasNewFrontend) {
        parseMangaGrid(response.asJsoup(), response.pageNumber())
    } else {
        super.parsePopularManga(response)
    }

    override fun parseLatestUpdates(response: Response): MangasPage = if (hasNewFrontend) {
        parseMangaGrid(response.asJsoup(), response.pageNumber())
    } else {
        super.parseLatestUpdates(response)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        if (!hasNewFrontend) {
            return super.getSearchMangaList(page, query, filters)
        }

        val builder = if (query.isNotBlank()) {
            "$baseUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
        } else {
            var sort: String? = null
            var status: String? = null
            var genre: String? = null
            filters.forEach {
                when (it) {
                    is SortFilter -> sort = it.toUriPart()
                    is StatusFilter -> status = it.toUriPart()
                    is GenreFilter -> genre = it.toUriPart()
                    else -> {}
                }
            }

            val path = genre
                .takeUnless { it.isNullOrBlank() || it == "all" }
                ?.let { "/genre/$it" }
                ?: "/genre/all"
            "$baseUrl$path".toHttpUrl().newBuilder().also { b ->
                filterId(sort, status)?.takeIf { it != "4" }?.let { b.addQueryParameter("filter", it) }
            }
        }

        builder.addQueryParameter("page", page.toString())
        return parseMangaGrid(client.get(builder.build()).asJsoup(), page)
    }

    override fun parseMangaDetails(document: Document): SManga {
        if (!hasNewFrontend) {
            return super.parseMangaDetails(document)
        }

        return SManga.create().apply {
            document.location().toHttpUrlOrNull()?.let {
                url = it.toString()
                getMangaSlug(this)
            }

            title = document.selectFirst("h1:not(.sr-only)")?.text().orEmpty()
            thumbnail_url = document.select("img[src*=\"/thumb/\"]").firstOrNull()?.absUrl("src")
            description = document.selectFirst(".prose-summary")?.text()?.takeIf { it.isNotBlank() }

            document.selectFirst("h1 + p")?.text()?.takeIf { it.isNotBlank() }?.let {
                description = listOfNotNull(description, "$ALT_NAME_PREFIX$it").joinToString("\n\n")
            }

            author = listOf("Author", "Authors")
                .firstNotNullOfOrNull { detailValue(document, it) }
            status = when (detailValue(document, "Status")?.lowercase()) {
                "ongoing" -> SManga.ONGOING
                "completed" -> SManga.COMPLETED
                else -> SManga.UNKNOWN
            }
            genre = mangaGenres(document)
        }
    }

    override suspend fun parseChapterList(manga: SManga): List<SChapter> {
        if (!hasNewFrontend) {
            return super.parseChapterList(manga)
        }

        val slug = getMangaSlug(manga)
        val response = client.get("$baseUrl/api/manga/$slug/chapters?limit=-1")
        val result = runCatching { response.parseAs<ApiResponse>() }.getOrNull() ?: return emptyList()
        if (!result.success) return emptyList()

        return result.data?.chapters.orEmpty().mapNotNull { chapter ->
            val chapterSlug = chapter.chapterSlug ?: return@mapNotNull null

            SChapter.create().apply {
                name = chapter.chapterName ?: "Chapter"
                url = "/manga/$slug/$chapterSlug"
                chapter_number = chapter.chapterNum ?: 0f
                scanlator = baseUrl.replace("https://", "")
                date_upload = parseApiDate(chapter.updatedAt)
            }
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        if (!hasNewFrontend) {
            return super.getPageList(chapter)
        }

        val document = client.get(getChapterUrl(chapter)).asJsoup()
        return document.select("div[data-reader-pages] img").mapIndexedNotNull { index, img ->
            val imageUrl = img.absUrl("src").ifBlank { img.attr("src") }
            imageUrl.takeIf { it.isNotBlank() }?.let { Page(index, document.location(), it) }
        }
    }

    private fun parseMangaGrid(document: Document, page: Int): MangasPage {
        val mangas = document.select("h3 > a[href^=\"/manga/\"]")
            .map { anchor ->
                SManga.create().apply {
                    url = anchor.attr("href")
                    title = anchor.attr("title").ifBlank { anchor.text() }
                    thumbnail_url = anchor.parents().firstOrNull { it.hasClass("group") }
                        ?.selectFirst("img")
                        ?.absUrl("src")
                }
            }
            .distinctBy { it.url }
        return MangasPage(mangas, hasNextPage(document, page))
    }

    private fun hasNextPage(document: Document, page: Int): Boolean = document.select("a[href]").any {
        val href = it.absUrl("href").ifBlank { it.attr("href") }
        href.toHttpUrlOrNull()?.queryParameter("page")?.toIntOrNull() == page + 1
    }

    private fun Response.pageNumber(): Int = request.url.queryParameter("page")?.toIntOrNull() ?: 1

    private fun detailValue(document: Document, label: String): String? = document
        .select("span")
        .firstOrNull { it.ownText().trim().equals(label, ignoreCase = true) }
        ?.parent()
        ?.select("span")
        ?.lastOrNull()
        ?.text()
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    // Detail pages also render a site-wide genre menu as a list of links; only the chips next
    // to the description belong to the manga.
    private fun mangaGenres(document: Document): String? = document
        .select("a[href^=\"/genre/\"]")
        .filterNot { it.attr("href") == "/genre/all" }
        .filterNot { anchor -> anchor.parents().any { it.tagName() == "li" } }
        .joinToString { it.text() }
        .takeIf { it.isNotBlank() }

    private fun parseApiDate(value: String?): Long {
        if (value.isNullOrBlank()) return 0L
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .parse(value)
                ?.time
                ?: 0L
        }.getOrDefault(0L)
    }

    private fun filterId(sort: String?, status: String?): String? {
        val s = sort ?: "latest"
        val st = status ?: "all"
        return when (s) {
            "newest" -> when (st) {
                "completed" -> "2"
                "ongoing" -> "3"
                else -> "1"
            }
            "latest" -> when (st) {
                "completed" -> "5"
                "ongoing" -> "6"
                else -> "4"
            }
            "topview" -> when (st) {
                "completed" -> "8"
                "ongoing" -> "9"
                else -> "7"
            }
            else -> null
        }
    }

    companion object {
        private const val ALT_NAME_PREFIX = "Alternative Name: "

        private val LEGACY_DOMAINS = arrayOf(
            "https://chapmanganato.to/",
            "https://manganato.com/",
            "https://readmanganato.com/",
        )
        private const val MIGRATE_MESSAGE = "Migrate this entry from \"Manganato\" to \"Manganato\" to continue reading"
    }
}
