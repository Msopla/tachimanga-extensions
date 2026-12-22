package eu.kanade.tachiyomi.extension.es.manhwaweb

import com.eclipsesource.json.Json
import com.eclipsesource.json.JsonObject
import com.eclipsesource.json.JsonValue
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.URLEncoder

/**
 * ManhwaWeb (manhwaweb.com). La web es una aplicación de JavaScript que lee
 * todo de su API JSON (api.manhwaweb.com):
 *
 * - Biblioteca, populares y búsqueda: /manhwa/library?buscar=…&order_item=…&page=N (30 por página, "next").
 * - Últimos capítulos: /latest/new-manhwa.
 * - Ficha y capítulos: /manhwa/see/{id}. Cada capítulo puede tener varias
 *   versiones (traducciones de grupos distintos); cada una es una entrada.
 * - Lector: /chapters/see_new/{id-del-capítulo}.
 *
 * La URL de una serie es "/manhwa/{id}" y la de un capítulo "/leer/{id}", igual
 * que en la web, para que "Abrir en WebView" lleve a la página correcta.
 */
class ManhwaWeb : HttpSource() {

    override val name = "ManhwaWeb"

    override val lang = "es"

    override val baseUrl = "https://manhwaweb.com"

    private val apiUrl = "https://api.manhwaweb.com"

    override val supportsLatest = true

    override val client: OkHttpClient = network.cloudflareClient

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    private val apiHeaders: Headers by lazy {
        headers.newBuilder().set("Accept", "application/json, text/plain, */*").build()
    }

    // ===== Catálogo =====

    override fun popularMangaRequest(page: Int): Request = libraryRequest(page, "", "popularidad")

    override fun popularMangaParse(response: Response): MangasPage = parseLibrary(response)

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request =
        libraryRequest(page, query.trim(), "popularidad")

    override fun searchMangaParse(response: Response): MangasPage = parseLibrary(response)

    override fun latestUpdatesRequest(page: Int): Request = api("/latest/new-manhwa")

    override fun latestUpdatesParse(response: Response): MangasPage {
        val manhwas = json(response).obj("manhwas")
        val items = manhwas?.arr("_manhwas").orEmpty()
            .ifEmpty { manhwas?.arr("manhwas_esp").orEmpty() + manhwas?.arr("manhwas_raw").orEmpty() }
        val mangas = items.mapNotNull { it.asObjectOrNull() }.mapNotNull { item ->
            val id = item.str("id_rel").ifEmpty { item.str("id_manhwa") }.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            SManga.create().apply {
                url = "/manhwa/$id"
                title = item.str("name_manhwa").trim().ifEmpty { id }
                thumbnail_url = item.str("img").ifEmpty { null }
            }
        }.distinctBy { it.url }
        // La web muestra una sola página de últimos capítulos.
        return MangasPage(mangas, false)
    }

    private fun libraryRequest(page: Int, query: String, order: String): Request = api(
        "/manhwa/library?buscar=" + URLEncoder.encode(query, "UTF-8").replace("+", "%20") +
            "&estado=&tipo=&erotico=&demografia=&order_item=$order&order_dir=desc" +
            "&page=${maxOf(0, page - 1)}&generes=",
    )

    private fun parseLibrary(response: Response): MangasPage {
        val root = json(response)
        val mangas = root.arr("data").mapNotNull { it.asObjectOrNull() }.mapNotNull { item ->
            val id = item.str("real_id").ifEmpty { item.str("_id") }.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            SManga.create().apply {
                url = "/manhwa/$id"
                title = item.str("name_esp").trim().ifEmpty { item.str("the_real_name").trim() }.ifEmpty { id }
                thumbnail_url = item.str("_imagen").ifEmpty { null }
            }
        }
        val hasNext = root.get("next")?.let { it.isBoolean && it.asBoolean() } ?: false
        return MangasPage(mangas, hasNext)
    }

    // ===== Serie =====

    override fun getMangaUrl(manga: SManga): String = baseUrl + manga.url

    override fun mangaDetailsRequest(manga: SManga): Request = api("/manhwa/see/" + seriesId(manga.url))

    // Por defecto la app pide los capítulos a baseUrl + manga.url (la página web, que es
    // HTML). Los capítulos vienen en la misma respuesta JSON de la ficha.
    override fun chapterListRequest(manga: SManga): Request = mangaDetailsRequest(manga)

    override fun mangaDetailsParse(response: Response): SManga {
        val d = json(response)
        require(d.str("real_id").isNotEmpty() || d.str("_id").isNotEmpty()) { "ManhwaWeb no encontró esta serie." }
        return SManga.create().apply {
            title = d.str("name_esp").trim().ifEmpty { d.str("the_real_name").trim() }.ifEmpty { d.str("_name").trim() }
            thumbnail_url = d.str("_imagen").ifEmpty { null }
            author = names(d.arr("autor")).ifEmpty { d.obj("_extras")?.arr("autores").orEmpty().strings() }
                .joinToString(", ").ifEmpty { null }
            artist = names(d.arr("artista")).joinToString(", ").ifEmpty { null }
            description = buildString {
                append(d.str("_sinopsis").trim())
                val others = (d.arr("others_name").strings() + d.str("the_real_name"))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it != title }
                    .distinct()
                if (others.isNotEmpty()) {
                    if (isNotEmpty()) append("\n\n")
                    append("Otros nombres: ").append(others.joinToString(" · "))
                }
            }
            genre = (
                d.arr("_categoris").flatMap { c -> c.asObjectOrNull()?.let { o -> o.names().map { o.str(it) } }.orEmpty() } +
                    listOf(d.str("_tipo"), d.str("_demografi")).map { it.replaceFirstChar(Char::uppercase) }
                )
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(", ")
            val hiatus = d.obj("_extras")?.get("hiatus")?.let { it.isBoolean && it.asBoolean() } ?: false
            status = when {
                hiatus -> SManga_ON_HIATUS
                else -> when (d.str("_status")) {
                    "publicandose" -> SManga_ONGOING
                    "finalizado" -> SManga_COMPLETED
                    "pausado" -> SManga_ON_HIATUS
                    "cancelado", "abandonado" -> SManga_CANCELLED
                    else -> SManga_UNKNOWN
                }
            }
            initialized = true
        }
    }

    // ===== Capítulos =====

    override fun chapterListParse(response: Response): List<SChapter> {
        val d = json(response)
        // "chapters" es la lista completa (con versiones). "chapters_esp"/"chapters_raw" son
        // listas antiguas con enlaces sin el sufijo de versión ("-12" en vez de "-12_01") que la
        // API ya no acepta: solo se usan si "chapters" viene vacía, completando el sufijo.
        val main = d.arr("chapters")
        val legacy = main.isEmpty()
        val all = if (legacy) d.arr("chapters_esp") + d.arr("chapters_raw") else main
        val chapters = all.mapNotNull { it.asObjectOrNull() }.flatMap { chapter ->
            val number = chapter.get("chapter")?.let { numberText(it) } ?: return@flatMap emptyList()
            val versions = chapter.arr("versions").mapNotNull { it.asObjectOrNull() }
                .ifEmpty { listOf(chapter) }
            versions.mapNotNull { version ->
                val raw = path(version.str("link").ifEmpty { chapter.str("link") }) ?: return@mapNotNull null
                val path = if (legacy && !raw.substringAfterLast('-').contains('_')) raw + "_01" else raw
                val groups = version.arr("joint").mapNotNull { j ->
                    val o = j.asObjectOrNull() ?: return@mapNotNull null
                    (o.obj("grupo")?.str("name") ?: o.str("name")).trim().ifEmpty { null }
                }.distinct()
                val created = version.get("create") ?: chapter.get("create")
                SChapter.create().apply {
                    url = path
                    name = "Capítulo $number"
                    chapter_number = number.toFloatOrNull() ?: -1f
                    date_upload = created?.takeIf { it.isNumber }?.asLong() ?: 0L
                    scanlator = groups.joinToString(", ").ifEmpty { null }
                }
            }
        }.distinctBy { it.url }
        require(chapters.isNotEmpty() || d.int("_numero_cap") == 0) {
            "ManhwaWeb no devolvió la lista de capítulos; vuelve a intentarlo o ábrela en WebView."
        }
        return chapters.sortedWith(compareByDescending<SChapter> { it.chapter_number }.thenByDescending { it.date_upload })
    }

    // ===== Páginas =====

    override fun getChapterUrl(chapter: SChapter): String = baseUrl + chapter.url

    override fun pageListRequest(chapter: SChapter): Request =
        api("/chapters/see_new/" + chapter.url.trimEnd('/').substringAfterLast('/'))

    override fun pageListParse(response: Response): List<Page> {
        val d = json(response)
        val images = d.arr("img").strings().filter { it.startsWith("http://") || it.startsWith("https://") }
        require(images.isNotEmpty()) {
            if (d.str("roto") == "si") {
                "ManhwaWeb marca este capítulo como dañado; prueba otra versión del capítulo."
            } else {
                "No se encontraron imágenes; revisa este capítulo en WebView."
            }
        }
        return images.mapIndexed { i, url -> Page(i, "", url) }
    }

    override fun imageUrlParse(response: Response): String =
        throw UnsupportedOperationException("Las páginas contienen la URL de imagen.")

    // ===== Utilidades =====

    private fun api(path: String): Request = Request.Builder().url(apiUrl + path).headers(apiHeaders).get().build()

    private fun json(response: Response): JsonObject {
        response.use {
            if (!it.isSuccessful) {
                throw IllegalStateException(
                    "ManhwaWeb respondió HTTP ${it.code}. Abre la fuente en WebView y vuelve a intentarlo.",
                )
            }
            val body = it.body?.string().orEmpty()
            val value = runCatching { Json.parse(body) }.getOrNull()
            if (value == null || !value.isObject) {
                throw IllegalStateException(
                    "ManhwaWeb no devolvió datos válidos. Abre la fuente en WebView por si pide verificación.",
                )
            }
            return value.asObject()
        }
    }

    /** "/manhwa/{id}" o la URL completa de la web → id. */
    private fun seriesId(url: String): String = url.trimEnd('/').substringAfterLast('/')

    /** Ruta de una URL de la web ("https://manhwaweb.com/leer/x" → "/leer/x"). */
    private fun path(url: String): String? {
        if (url.isBlank()) return null
        val noHost = url.substringAfter("://", url).let { if (url.contains("://")) "/" + it.substringAfter('/') else it }
        return noHost.takeIf { it.startsWith("/leer/") }
    }

    private fun names(values: List<JsonValue>): List<String> =
        values.mapNotNull { v -> v.asObjectOrNull()?.str("name")?.trim()?.ifEmpty { null } ?: v.takeIf { it.isString }?.asString() }

    private companion object {
        // Valores de SManga (constantes de la API de extensiones).
        const val SManga_UNKNOWN = 0
        const val SManga_ONGOING = 1
        const val SManga_COMPLETED = 2
        const val SManga_CANCELLED = 5
        const val SManga_ON_HIATUS = 6

        private val NUMBER = Regex("""^\d+(\.\d+)?$""")

        fun numberText(value: JsonValue): String? {
            val text = when {
                value.isNumber -> value.toString()
                value.isString -> value.asString().trim()
                else -> return null
            }
            return text.takeIf { NUMBER.matches(it) }
        }

        fun JsonObject.str(key: String): String = get(key)?.takeIf { it.isString }?.asString().orEmpty()

        fun JsonObject.int(key: String): Int = get(key)?.takeIf { it.isNumber }?.let { runCatching { it.asInt() }.getOrNull() } ?: 0

        fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isObject }?.asObject()

        fun JsonObject.arr(key: String): List<JsonValue> = get(key)?.takeIf { it.isArray }?.asArray()?.values().orEmpty()

        fun JsonValue.asObjectOrNull(): JsonObject? = if (isObject) asObject() else null

        fun List<JsonValue>.strings(): List<String> = mapNotNull { if (it.isString) it.asString() else null }
    }
}
