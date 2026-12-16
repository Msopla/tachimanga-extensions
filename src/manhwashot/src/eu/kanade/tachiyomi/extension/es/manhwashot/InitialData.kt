package eu.kanade.tachiyomi.extension.es.manhwashot

import com.eclipsesource.json.Json
import com.eclipsesource.json.JsonObject
import com.eclipsesource.json.JsonValue

/**
 * Datos que ManhwaShot entrega en `<script type="application/json" id="initial-data">`
 * desde diciembre de 2026 (la página ya no trae la ficha en HTML; la web la pinta
 * con JavaScript a partir de este JSON).
 *
 * - `page:"explore"`  catálogo y búsqueda: `items`, `n` (página) y `pages`.
 * - `page:"series"`   ficha: `m` (título, portada, estado…), `chapters`, `chDates`, `chLevels`.
 * - `page:"chapter"`  capítulo: `images`, `allowed`, `lockNotice`, `pgCount`, `pgUrls`, `pgKey`.
 */
internal class InitialData private constructor(val root: JsonObject) {

    val page: String get() = root.str("page")

    data class Series(val url: String, val title: String, val cover: String)

    data class Catalogue(val items: List<Series>, val hasNext: Boolean)

    data class Details(
        val url: String,
        val title: String,
        val cover: String,
        val description: String,
        val genre: String,
        val status: Int,
    )

    /** [number] es el número tal como lo escribe el sitio ("12", "100.2"). [level]: "login", "vip" o "". */
    data class Chapter(val url: String, val number: String, val date: Long, val level: String)

    data class Reader(
        val postId: Long,
        val num: String,
        val images: List<String>,
        val allowed: Boolean,
        val lockLevel: String,
        val banned: Boolean,
        val pgCount: Int,
        val pgUrls: List<String>,
        val pgKey: String,
    )

    fun catalogue(): Catalogue {
        val items = root.arr("items").mapNotNull { it.asObjectOrNull() }.mapNotNull { item ->
            val slug = item.str("slug").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = item.str("title").trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Series(seriesUrl(slug), title, item.str("cover"))
        }.distinctBy { it.url }
        val current = root.int("n", 1)
        val pages = root.int("pages", 1)
        return Catalogue(items, current < pages)
    }

    fun details(): Details {
        val m = root.obj("m") ?: throw IllegalArgumentException("No se pudo obtener la ficha de ManhwaShot.")
        val slug = m.str("slug")
        val title = m.str("title").trim()
        require(slug.isNotBlank() && title.isNotBlank()) { "No se pudo obtener la ficha de ManhwaShot." }
        val description = buildString {
            append(m.str("description").trim())
            val alt = m.str("altTitles").trim()
            if (alt.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("Títulos alternativos: ").append(alt)
            }
        }
        val genre = m.arr("genres").mapNotNull { it.asObjectOrNull()?.str("name")?.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(", ")
        val status = when (m.str("status")) {
            "on-going" -> 1 // ONGOING
            "end" -> 2 // COMPLETED
            "canceled" -> 5 // CANCELLED
            "on-hold" -> 6 // ON_HIATUS
            else -> 0 // UNKNOWN
        }
        return Details(seriesUrl(slug), title, m.str("cover"), description, genre, status)
    }

    fun chapters(): List<Chapter> {
        val slug = root.obj("m")?.str("slug").orEmpty()
        require(slug.isNotBlank()) { "Dirección de manga inválida." }
        val dates = root.obj("chDates")
        val levels = root.obj("chLevels")
        return root.arr("chapters").mapNotNull { value ->
            val number = numberText(value) ?: return@mapNotNull null
            val date = dates?.get(number)?.let { if (it.isNumber) it.asLong() * 1000 else null } ?: 0L
            val level = levels?.get(number)?.takeIf { it.isString }?.asString().orEmpty()
            Chapter(chapterUrl(slug, number), number, date, level)
        }.distinctBy { it.url }
    }

    fun reader(): Reader {
        val lock = root.obj("lockNotice")
        return Reader(
            postId = root.get("postId")?.takeIf { it.isNumber }?.asLong() ?: 0L,
            num = root.get("num")?.let { numberText(it) }.orEmpty(),
            images = root.arr("images").mapNotNull { if (it.isString) it.asString() else null }.filter { it.isNotBlank() },
            allowed = root.get("allowed")?.let { !it.isBoolean || it.asBoolean() } ?: true,
            lockLevel = lock?.str("level").orEmpty(),
            banned = lock?.get("banned")?.let { it.isBoolean && it.asBoolean() } ?: false,
            pgCount = root.int("pgCount", 0),
            pgUrls = root.arr("pgUrls").mapNotNull { if (it.isString) it.asString() else null },
            pgKey = root.str("pgKey"),
        )
    }

    companion object {
        private const val START = "<script type=\"application/json\" id=\"initial-data\">"
        private val NUMBER = Regex("""^\d+(\.\d+)?$""")

        /** Lee el JSON de la página, o null si la página no lo trae (formato anterior). */
        fun from(html: String): InitialData? {
            val start = html.indexOf(START)
            if (start < 0) return null
            val end = html.indexOf("</script>", start)
            if (end < 0) return null
            val value = runCatching { Json.parse(html.substring(start + START.length, end)) }.getOrNull()
            return value?.takeIf { it.isObject }?.let { InitialData(it.asObject()) }
        }

        fun seriesUrl(slug: String) = "/manga/$slug/"

        /** Igual que la web: los capítulos con decimales no llevan "/" final. */
        fun chapterUrl(slug: String, number: String) =
            "/manga/$slug/capitulo-$number" + if (number.contains('.')) "" else "/"

        /** Número tal como viene en el JSON (948, 100.2) sin pasar por Float, para no perder precisión. */
        private fun numberText(value: JsonValue): String? {
            val text = when {
                value.isNumber -> value.toString()
                value.isString -> value.asString()
                else -> return null
            }
            return text.takeIf { NUMBER.matches(it) }
        }

        private fun JsonObject.str(key: String): String =
            get(key)?.takeIf { it.isString }?.asString().orEmpty()

        private fun JsonObject.int(key: String, fallback: Int): Int =
            get(key)?.takeIf { it.isNumber }?.let { runCatching { it.asInt() }.getOrNull() } ?: fallback

        private fun JsonObject.obj(key: String): JsonObject? = get(key)?.takeIf { it.isObject }?.asObject()

        private fun JsonObject.arr(key: String): List<JsonValue> =
            get(key)?.takeIf { it.isArray }?.asArray()?.values().orEmpty()

        private fun JsonValue.asObjectOrNull(): JsonObject? = if (isObject) asObject() else null
    }
}
