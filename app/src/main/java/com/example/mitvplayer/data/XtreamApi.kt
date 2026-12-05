package com.example.mitvplayer.data

import android.net.Uri
import android.util.Base64
import com.example.mitvplayer.Config
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

open class AuthException(message: String) : IOException(message)

/** El servidor respondió 401/403: rechazó la petición antes de revisar usuario y contraseña. */
class AccessDeniedException(val code: Int) : AuthException(
    "El servidor no está dejando entrar desde esta conexión (código $code).\nEspera unos minutos e inténtalo otra vez."
)

/**
 * El servidor sí contestó y la cuenta no sirve: datos incorrectos, vencida (demostración o suscripción) o
 * desactivada. Reintentar (o probar los servidores de respaldo) no cambia nada; solo suma intentos fallidos,
 * y muchos intentos fallidos hacen que el servidor bloquee por un rato el internet del cliente.
 */
class AccountRejectedException(val reason: Reason, message: String) : AuthException(message) {
    /** REJECTED: el servidor no aceptó el usuario sin decir por qué (403): datos mal o cuenta vencida. */
    enum class Reason { WRONG_CREDENTIALS, EXPIRED, DISABLED, REJECTED }
}

/** El servidor contestó 403 al usuario (no a la app): datos mal o demostración/suscripción vencida. */
fun accountRejectedByServer() = AccountRejectedException(
    AccountRejectedException.Reason.REJECTED,
    "El servidor no aceptó este usuario.\nSi era una demostración, ya terminó: escribe el usuario y la contraseña nuevos " +
        "que te enviaron (mayúsculas y minúsculas cuentan)."
)

private fun wrongCredentials() = AccountRejectedException(
    AccountRejectedException.Reason.WRONG_CREDENTIALS,
    "Usuario o contraseña incorrectos.\nEscríbelos igual que como te los enviaron (mayúsculas y minúsculas cuentan)."
)

/**
 * Cliente de la API estándar de Xtream Codes (player_api.php).
 *
 * Las respuestas de estos servidores son poco consistentes (números como texto,
 * arreglos vacíos que llegan como objetos, etc.), por eso se parsea con org.json
 * de forma tolerante en vez de usar un mapeo estricto.
 */
class XtreamApi(private val client: OkHttpClient) {

    // ---------------------------------------------------------------- servidor

    /** Limpia lo que el usuario escriba: agrega http:// y quita /player_api.php, /get.php, etc. */
    fun normalizeServer(raw: String): String {
        var text = raw.trim()
        if (!text.startsWith("http://", ignoreCase = true) && !text.startsWith("https://", ignoreCase = true)) {
            text = "http://$text"
        }
        val url = text.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("La URL del servidor no es válida")

        var path = url.encodedPath
        for (ending in listOf("/player_api.php", "/get.php", "/panel_api.php", "/xmltv.php")) {
            val index = path.indexOf(ending)
            if (index >= 0) path = path.substring(0, index)
        }
        path = path.trimEnd('/')

        val defaultPort = (url.scheme == "http" && url.port == 80) || (url.scheme == "https" && url.port == 443)
        val port = if (defaultPort) "" else ":${url.port}"
        return "${url.scheme}://${url.host}$port$path"
    }

    // ------------------------------------------------------------------- login

    fun login(c: Credentials): AccountInfo {
        // Tiempos cortos: si el servidor no contesta, se avisa pronto en vez de dejar "Entrando…" un minuto.
        val root = parseObject(get(apiUrl(c, null), quick = true))
        val user = root.optJSONObject("user_info") ?: throw wrongCredentials()
        if (user.optInt("auth", 0) != 1) throw wrongCredentials()
        val status = user.str("status") ?: "Active"
        if (status.equals("Expired", ignoreCase = true)) {
            throw AccountRejectedException(
                AccountRejectedException.Reason.EXPIRED,
                "Tu demostración o tu suscripción ya terminó.\nEscribe el usuario y la contraseña nuevos que te enviaron."
            )
        }
        if (!status.equals("Active", ignoreCase = true)) {
            throw AccountRejectedException(
                AccountRejectedException.Reason.DISABLED,
                "Esta cuenta está desactivada (estado: $status).\nComunícate con quien te la vendió."
            )
        }
        val formats = user.optJSONArray("allowed_output_formats")?.let { array ->
            (0 until array.length()).map { array.optString(it) }
        } ?: emptyList()

        return AccountInfo(
            username = user.str("username") ?: c.username,
            status = status,
            expiresAt = user.str("exp_date")?.toLongOrNull(),
            maxConnections = user.str("max_connections")?.toIntOrNull(),
            activeConnections = user.str("active_cons")?.toIntOrNull(),
            allowedFormats = formats,
            timezone = root.optJSONObject("server_info")?.str("timezone"),
            message = user.str("message")
        )
    }

    // -------------------------------------------------------------- categorías

    /** Con [agent] se pide con esa identificación en vez de la actual (para probar sin cambiarla). */
    fun categories(c: Credentials, action: String, agent: String? = null, quick: Boolean = false): List<Category> =
        parseArray(get(apiUrl(c, action), quick = quick, agent = agent)).mapObjects { o ->
            val id = o.str("category_id") ?: return@mapObjects null
            Category(id = id, name = o.str("category_name") ?: id)
        }

    // -------------------------------------------------- ¿llega contenido?

    /**
     * ¿El servidor le manda canales, películas o series a esta cuenta con esta identificación? Pide poquito: las
     * categorías de cada sección y, de las primeras, solo el principio de su lista. true = sí; false = contestó
     * pero sin nada. Si no contesta o rechaza la petición (401/403), lanza la excepción.
     */
    fun hasContent(c: Credentials, agent: String): Boolean {
        var anyCategory = false
        for (kind in Kind.values()) {
            val categories = categories(c, kind.categoriesAction, agent = agent, quick = true)
            anyCategory = anyCategory || categories.isNotEmpty()
            for (category in categories.take(2)) {
                if (listHasItems(apiUrl(c, kind.streamsAction, mapOf("category_id" to category.id)), agent)) return true
            }
        }
        // Hay servidores que no mandan categorías pero sí la lista completa.
        return !anyCategory && listHasItems(apiUrl(c, Kind.LIVE.streamsAction), agent)
    }

    /** Lee solo el principio de la respuesta: ¿es una lista con al menos un elemento? */
    private fun listHasItems(url: HttpUrl, agent: String): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", agent)
            .header("Accept", "application/json")
            .build()
        quickClient.newCall(request).execute().use { response ->
            if (response.code == 401 || response.code == 403) throw AccessDeniedException(response.code)
            if (!response.isSuccessful) throw IOException("El servidor respondió con error ${response.code}")
            val input = response.body?.byteStream() ?: return false
            val head = StringBuilder()
            val buffer = ByteArray(1024)
            while (head.length < 8192) {
                val n = input.read(buffer)
                if (n < 0) break
                head.append(String(buffer, 0, n, Charsets.UTF_8))
                val text = head.trimStart('﻿', ' ', '\n', '\r', '\t')
                if (text.isEmpty()) continue
                if (text[0] != '[') return false
                val rest = text.substring(1).trimStart()
                if (rest.isNotEmpty()) return rest[0] == '{'
            }
            return false
        }
    }

    /**
     * Qué contestó el servidor a una petición, para el aviso de fallas: código, tipo, tamaño y el principio del
     * texto. Nunca lleva la contraseña ni el usuario (si el servidor los repite, se tapan).
     */
    fun describeAnswer(c: Credentials, action: String, agent: String): String = try {
        val request = Request.Builder()
            .url(apiUrl(c, action))
            .header("User-Agent", agent)
            .header("Accept", "application/json")
            .build()
        quickClient.newCall(request).execute().use { response ->
            val body = response.body
            val type = body?.contentType()?.let { "${it.type}/${it.subtype}" } ?: "sin tipo"
            val bytes = ByteArray(240)
            var read = 0
            body?.byteStream()?.let { input ->
                while (read < bytes.size) {
                    val n = input.read(bytes, read, bytes.size - read)
                    if (n < 0) break
                    read += n
                }
            }
            var head = String(bytes, 0, read, Charsets.UTF_8)
            for (secret in listOf(c.password, c.username)) {
                if (secret.length >= 3) head = head.replace(secret, "•••")
            }
            head = head.replace(Regex("\\s+"), " ").trim().take(110)
            val size = body?.contentLength()?.takeIf { it >= 0 }?.let { "$it bytes" } ?: "tamaño ?"
            "HTTP ${response.code} · $type · $size · «$head»"
        }
    } catch (e: Exception) {
        "sin respuesta (${e.javaClass.simpleName})"
    }

    // ------------------------------------------------------- listas completas

    /**
     * Descarga una lista completa (canales, películas o series) directo a un archivo.
     * Con [extra] se pide solo una categoría. Al terminar reemplaza el archivo anterior.
     */
    fun downloadList(
        c: Credentials,
        action: String,
        target: File,
        extra: Map<String, String> = emptyMap(),
        onBytes: ((Long) -> Unit)? = null
    ) {
        val request = Request.Builder()
            .url(apiUrl(c, action, extra))
            .header("User-Agent", Config.USER_AGENT)
            .header("Accept", "application/json")
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code == 401 || response.code == 403) {
                throw AccessDeniedException(response.code)
            }
            if (!response.isSuccessful) {
                throw IOException("El servidor respondió con error ${response.code}")
            }
            val body = response.body ?: throw IOException("Respuesta vacía del servidor")
            val temp = File(target.parentFile, target.name + ".tmp")
            body.byteStream().use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    var reported = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        total += n
                        if (onBytes != null && total - reported >= 512 * 1024) {
                            reported = total
                            onBytes(total)
                        }
                    }
                }
            }
            target.delete()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
        }
    }

    fun parseLive(file: File, defaultCategory: String): List<LiveChannel> =
        file.inputStream().use { parseLive(it, defaultCategory) }

    fun parseMovies(file: File, defaultCategory: String): List<Movie> =
        file.inputStream().use { parseMovies(it, defaultCategory) }

    fun parseSeries(file: File, defaultCategory: String): List<SeriesItem> =
        file.inputStream().use { parseSeries(it, defaultCategory) }

    // Los textos que se repiten miles de veces (categoría, formato, calificación) se guardan una sola vez.

    fun parseLive(input: java.io.InputStream, defaultCategory: String): List<LiveChannel> {
        val pool = HashMap<String, String>()
        return JsonStream.readArray(input, LIVE_KEYS) { v ->
            val id = v[0] ?: return@readArray null
            val archive = if (v[5] == "1" || v[5] == "true") (v[6]?.toIntOrNull() ?: 1).coerceAtLeast(1) else 0
            LiveChannel(
                id = id,
                name = v[1] ?: "Canal $id",
                icon = v[2],
                categoryId = pool.getOrPut(v[3] ?: v[8] ?: defaultCategory) { v[3] ?: v[8] ?: defaultCategory },
                number = v[4]?.toIntOrNull() ?: 0,
                archiveDays = archive,
                added = v[7]?.toLongOrNull() ?: 0L
            )
        }
    }

    fun parseMovies(input: java.io.InputStream, defaultCategory: String): List<Movie> {
        val pool = HashMap<String, String>()
        return JsonStream.readArray(input, VOD_KEYS) { v ->
            val id = v[0] ?: return@readArray null
            val category = v[3] ?: v[7] ?: defaultCategory
            Movie(
                id = id,
                name = v[1] ?: "Película $id",
                poster = v[2],
                categoryId = pool.getOrPut(category) { category },
                extension = (v[4] ?: "mp4").let { ext -> pool.getOrPut(ext) { ext } },
                rating = v[5]?.let { r -> pool.getOrPut(r) { r } },
                added = v[6]?.toLongOrNull() ?: 0L
            )
        }
    }

    fun parseSeries(input: java.io.InputStream, defaultCategory: String): List<SeriesItem> {
        val pool = HashMap<String, String>()
        return JsonStream.readArray(input, SERIES_KEYS) { v ->
            val id = v[0] ?: return@readArray null
            val category = v[3] ?: v[6] ?: defaultCategory
            SeriesItem(
                id = id,
                name = v[1] ?: "Serie $id",
                cover = v[2],
                categoryId = pool.getOrPut(category) { category },
                plot = null,
                rating = v[4]?.let { r -> pool.getOrPut(r) { r } },
                added = v[5]?.toLongOrNull() ?: 0L
            )
        }
    }

    // ------------------------------------------------------- guía y Catch up

    /** Guía completa de un canal (con la marca de qué programas están grabados en el servidor). */
    fun epgTable(c: Credentials, streamId: String): List<EpgEntry> {
        val root = parseObject(get(apiUrl(c, "get_simple_data_table", mapOf("stream_id" to streamId))))
        val listings = root.optJSONArray("epg_listings") ?: return emptyList()
        return listings.mapObjects { o ->
            val start = o.str("start_timestamp")?.toLongOrNull() ?: return@mapObjects null
            val end = o.str("stop_timestamp")?.toLongOrNull() ?: return@mapObjects null
            EpgEntry(
                title = decodeBase64(o.str("title")),
                description = decodeBase64(o.str("description")),
                start = start,
                end = end,
                hasArchive = o.str("has_archive") == "1"
            )
        }
    }

    /** Dirección de un programa ya emitido: el servidor espera la hora en SU zona horaria. */
    fun timeshiftUrl(c: Credentials, streamId: String, startEpochSec: Long, minutes: Int, timezoneId: String?): String {
        val format = SimpleDateFormat("yyyy-MM-dd:HH-mm", Locale.US)
        format.timeZone = if (timezoneId.isNullOrBlank()) TimeZone.getDefault() else TimeZone.getTimeZone(timezoneId)
        val start = format.format(Date(startEpochSec * 1000))
        return "${c.server}/timeshift/${Uri.encode(c.username)}/${Uri.encode(c.password)}/$minutes/$start/$streamId.ts"
    }

    fun shortEpg(c: Credentials, streamId: String, limit: Int = 2): List<EpgEntry> {
        val root = parseObject(
            get(apiUrl(c, "get_short_epg", mapOf("stream_id" to streamId, "limit" to limit.toString())))
        )
        val listings = root.optJSONArray("epg_listings") ?: return emptyList()
        return listings.mapObjects { o ->
            val start = o.str("start_timestamp")?.toLongOrNull() ?: return@mapObjects null
            val end = o.str("stop_timestamp")?.toLongOrNull() ?: return@mapObjects null
            EpgEntry(
                title = decodeBase64(o.str("title")),
                description = decodeBase64(o.str("description")),
                start = start,
                end = end
            )
        }
    }

    fun vodInfo(c: Credentials, vodId: String): MovieInfo {
        val root = parseObject(get(apiUrl(c, "get_vod_info", mapOf("vod_id" to vodId))))
        val info = root.optJSONObject("info") ?: JSONObject()
        return MovieInfo(
            plot = info.str("plot") ?: info.str("description"),
            genre = info.str("genre"),
            releaseDate = info.str("releasedate") ?: info.str("release_date"),
            duration = info.str("duration"),
            cast = info.str("cast") ?: info.str("actors"),
            director = info.str("director"),
            backdrop = info.backdrop(),
            trailer = trailerUrl(info.str("youtube_trailer") ?: info.str("trailer")),
            imdbId = info.str("imdb_id") ?: info.str("imdb"),
            tmdbId = info.str("tmdb_id") ?: info.str("tmdb"),
            originalName = info.str("o_name")
        )
    }

    fun seriesInfo(c: Credentials, seriesId: String): SeriesDetail {
        val root = parseObject(get(apiUrl(c, "get_series_info", mapOf("series_id" to seriesId))))
        val info = root.optJSONObject("info")
        val episodes = mutableListOf<Episode>()

        fun addEpisode(o: JSONObject, seasonFallback: Int) {
            val id = o.str("id") ?: return
            val episodeInfo = o.optJSONObject("info")
            episodes += Episode(
                id = id,
                season = o.str("season")?.toIntOrNull() ?: seasonFallback,
                number = o.str("episode_num")?.toIntOrNull() ?: 0,
                title = o.str("title") ?: "Episodio",
                extension = o.str("container_extension") ?: "mp4",
                plot = episodeInfo?.str("plot"),
                image = episodeInfo?.str("movie_image"),
                durationSecs = episodeInfo?.str("duration_secs")?.toIntOrNull()
            )
        }

        // "episodes" puede venir como objeto {"1":[...], "2":[...]} o como arreglo de arreglos.
        when (val raw = root.opt("episodes")) {
            is JSONObject -> {
                raw.keys().forEach { key ->
                    val list = raw.optJSONArray(key) ?: return@forEach
                    for (i in 0 until list.length()) {
                        list.optJSONObject(i)?.let { addEpisode(it, key.toIntOrNull() ?: 0) }
                    }
                }
            }
            is JSONArray -> {
                for (s in 0 until raw.length()) {
                    val list = raw.optJSONArray(s) ?: continue
                    for (i in 0 until list.length()) {
                        list.optJSONObject(i)?.let { addEpisode(it, s + 1) }
                    }
                }
            }
        }

        val seasons = episodes
            .groupBy { it.season }
            .toSortedMap()
            .mapValues { (_, list) -> list.sortedBy { it.number } }

        return SeriesDetail(
            plot = info?.str("plot"),
            cover = info?.str("cover"),
            genre = info?.str("genre"),
            seasons = seasons,
            backdrop = info?.backdrop(),
            trailer = trailerUrl(info?.str("youtube_trailer") ?: info?.str("trailer")),
            cast = info?.str("cast"),
            director = info?.str("director"),
            releaseDate = info?.str("releaseDate") ?: info?.str("release_date") ?: info?.str("releasedate"),
            imdbId = info?.str("imdb_id") ?: info?.str("imdb"),
            tmdbId = info?.str("tmdb_id") ?: info?.str("tmdb")
        )
    }

    // ----------------------------------------------------------- URLs de video

    fun liveUrl(c: Credentials, streamId: String, format: String): String =
        "${c.server}/live/${Uri.encode(c.username)}/${Uri.encode(c.password)}/$streamId.$format"

    fun movieUrl(c: Credentials, streamId: String, extension: String): String =
        "${c.server}/movie/${Uri.encode(c.username)}/${Uri.encode(c.password)}/$streamId.$extension"

    fun episodeUrl(c: Credentials, episodeId: String, extension: String): String =
        "${c.server}/series/${Uri.encode(c.username)}/${Uri.encode(c.password)}/$episodeId.$extension"

    // ------------------------------------------------------------------ interno

    private fun apiUrl(c: Credentials, action: String?, extra: Map<String, String> = emptyMap()): HttpUrl {
        val builder = (c.server + "/player_api.php").toHttpUrl().newBuilder()
            .addQueryParameter("username", c.username)
            .addQueryParameter("password", c.password)
        if (action != null) builder.addQueryParameter("action", action)
        extra.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        return builder.build()
    }

    /**
     * Pide player_api.php sin usuario ni contraseña y devuelve el código HTTP (null si no hubo respuesta).
     * Este servidor contesta 401 cuando acepta la app (la identificación) pero faltan los datos, y 403 cuando el
     * usuario no sirve: así se distingue "la cuenta no sirve" de "el servidor no deja pasar a la app".
     */
    fun probe(server: String): Int? = try {
        val request = Request.Builder()
            .url((server + "/player_api.php").toHttpUrl())
            .header("User-Agent", Config.USER_AGENT)
            .header("Accept", "application/json")
            .build()
        quickClient.newCall(request).execute().use { it.code }
    } catch (e: Exception) {
        null
    }

    /** Para entrar: se rinde pronto si el servidor no contesta. */
    private val quickClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    private fun get(url: HttpUrl, quick: Boolean = false, agent: String? = null): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", agent ?: Config.USER_AGENT)
            .header("Accept", "application/json")
            .build()
        (if (quick) quickClient else client).newCall(request).execute().use { response ->
            if (response.code == 401 || response.code == 403) {
                throw AccessDeniedException(response.code)
            }
            if (!response.isSuccessful) {
                throw IOException("El servidor respondió con error ${response.code}")
            }
            return response.body?.string() ?: throw IOException("Respuesta vacía del servidor")
        }
    }

    private fun clean(body: String): String = body.trimStart('﻿', ' ', '\n', '\r', '\t').trimEnd()

    private fun parseObject(body: String): JSONObject =
        try {
            JSONObject(clean(body))
        } catch (e: JSONException) {
            throw IOException("El servidor no respondió como un portal Xtream Codes. Revisa la URL.")
        }

    private fun parseArray(body: String): JSONArray {
        val text = clean(body)
        if (!text.startsWith("[")) return JSONArray()
        return try {
            JSONArray(text)
        } catch (e: JSONException) {
            JSONArray()
        }
    }

    private fun decodeBase64(value: String?): String {
        if (value.isNullOrBlank()) return ""
        return try {
            val decoded = String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8).trim()
            if (decoded.contains('�')) value else decoded
        } catch (e: IllegalArgumentException) {
            value
        }
    }

    /** Lee un campo como texto aunque el servidor lo mande como número; devuelve null si está vacío. */
    private fun JSONObject.str(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val text = opt(key)?.toString()?.trim()
        return if (text.isNullOrEmpty() || text == "null") null else text
    }

    /** Imagen de fondo: el servidor la manda como arreglo de direcciones o como una sola. */
    private fun JSONObject.backdrop(): String? {
        when (val raw = opt("backdrop_path")) {
            is JSONArray -> for (i in 0 until raw.length()) {
                val url = raw.optString(i).trim()
                if (url.startsWith("http", ignoreCase = true)) return url
            }
            is String -> if (raw.trim().startsWith("http", ignoreCase = true)) return raw.trim()
        }
        return null
    }

    /** El tráiler llega como código de YouTube o como dirección completa. */
    private fun trailerUrl(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        return when {
            text.isEmpty() -> null
            text.startsWith("http", ignoreCase = true) -> text
            Regex("[A-Za-z0-9_-]{6,20}").matches(text) -> "https://www.youtube.com/watch?v=$text"
            else -> null
        }
    }

    private inline fun <T : Any> JSONArray.mapObjects(transform: (JSONObject) -> T?): List<T> {
        val out = ArrayList<T>(length())
        for (i in 0 until length()) {
            val obj = optJSONObject(i) ?: continue
            transform(obj)?.let { out.add(it) }
        }
        return out
    }
}

private val LIVE_KEYS = arrayOf("stream_id", "name", "stream_icon", "category_id", "num", "tv_archive", "tv_archive_duration", "added", "category_ids")
private val VOD_KEYS = arrayOf("stream_id", "name", "stream_icon", "category_id", "container_extension", "rating", "added", "category_ids")
private val SERIES_KEYS = arrayOf("series_id", "name", "cover", "category_id", "rating", "last_modified", "category_ids")


/** Mensaje entendible para mostrar al usuario. */
fun Throwable.userMessage(): String = when (this) {
    is AuthException -> message ?: "Error de autenticación"
    is UnknownHostException -> "No se encontró el servidor.\nRevisa tu conexión a internet e inténtalo otra vez."
    is SocketTimeoutException, is java.io.InterruptedIOException -> "El servidor tardó demasiado en responder.\nRevisa tu internet e inténtalo otra vez."
    is java.net.ConnectException -> "No se pudo conectar con el servidor.\nRevisa tu internet e inténtalo otra vez."
    is SSLException -> "Error de conexión segura con el servidor."
    is IllegalArgumentException -> message ?: "Dirección no válida"
    else -> message ?: "Ocurrió un error inesperado"
}
