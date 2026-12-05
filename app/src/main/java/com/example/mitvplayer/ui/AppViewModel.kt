package com.example.mitvplayer.ui

import com.example.mitvplayer.data.AccessDeniedException
import com.example.mitvplayer.data.AccountRejectedException
import com.example.mitvplayer.data.AuthException
import android.app.Application
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.mitvplayer.Config
import com.example.mitvplayer.MiTvApp
import com.example.mitvplayer.PlayItem
import com.example.mitvplayer.PlaybackQueue
import com.example.mitvplayer.liveItemFor
import com.example.mitvplayer.data.AppNotice
import com.example.mitvplayer.data.AppNotices
import com.example.mitvplayer.data.KidsProfile
import com.example.mitvplayer.PlayerActivity
import com.example.mitvplayer.ResumeTag
import com.example.mitvplayer.RecordingManager
import com.example.mitvplayer.RecordingScheduler
import com.example.mitvplayer.RecordingService
import com.example.mitvplayer.ScheduledRecording
import com.example.mitvplayer.UpdateManager
import com.example.mitvplayer.data.AccountInfo
import com.example.mitvplayer.data.Credentials
import com.example.mitvplayer.data.EpgEntry
import com.example.mitvplayer.data.Episode
import com.example.mitvplayer.data.Kind
import com.example.mitvplayer.data.Library
import com.example.mitvplayer.data.LiveChannel
import com.example.mitvplayer.data.Movie
import com.example.mitvplayer.data.MovieInfo
import com.example.mitvplayer.data.ParentalControl
import com.example.mitvplayer.data.ResumeEntry
import com.example.mitvplayer.data.SubtitleQuery
import com.example.mitvplayer.data.SeriesDetail
import com.example.mitvplayer.data.SeriesItem
import com.example.mitvplayer.data.cleanTitle
import com.example.mitvplayer.data.userMessage
import com.example.mitvplayer.data.yearOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class SearchScope(val label: String) {
    ALL("Todo"),
    LIVE("En vivo"),
    MOVIES("Películas"),
    SERIES("Series")
}

/** Nombre corto de la pantalla (para las mediciones de la prueba). */
fun Screen.qaName(): String = this::class.java.name.substringAfterLast('.').substringAfterLast('$')

sealed interface Screen {
    data object Login : Screen
    data object Home : Screen
    data object Live : Screen
    data object Radio : Screen
    data object Movies : Screen
    data object SeriesList : Screen
    data class MovieDetails(val movie: Movie) : Screen
    data class SeriesDetails(val series: SeriesItem) : Screen
    data object Epg : Screen
    data class EpgChannels(val categoryId: String, val title: String) : Screen
    data object CatchUp : Screen
    data class CatchUpChannels(val categoryId: String, val title: String) : Screen
    data class CatchUpPrograms(val channel: LiveChannel) : Screen
    data object Multi : Screen
    data class Search(val scope: SearchScope) : Screen
    data object Account : Screen
    data object Notifications : Screen
    data object Settings : Screen
    data object Recordings : Screen
    data object Continue : Screen
    data class EpgGrid(val categoryId: String, val title: String) : Screen
    data object KidsCategories : Screen
}

/** Estado de la búsqueda de versiones nuevas. */
sealed interface UpdateState {
    data object Idle : UpdateState
    data class Available(val version: Int) : UpdateState
    data class Downloading(val percent: Int) : UpdateState
}

data class LoginUiState(
    val loading: Boolean = false,
    val error: String? = null
)

class AppViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = (application as MiTvApp).repository

    /** Control parental: PIN y bloqueo de las categorías para adultos. */
    val parental = ParentalControl(application)

    /** Perfil Niños: solo categorías infantiles; para salir hace falta el PIN. */
    val kids = KidsProfile(application)

    // -------------------------------------------------------------- navegación

    /** Pila de pantallas. El primer elemento es Login o Home; lo demás se abre encima. */
    var stack by mutableStateOf<List<Screen>>(listOf(Screen.Login))
        private set

    /** Último botón enfocado del inicio, para volver a él al regresar. */
    var homeFocus: Int = 0

    // ------------------------------------------------------- actualizaciones de la app

    var update by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set

    /** true = ya se le avisó y dijo "más tarde" (no se vuelve a mostrar hasta que abra la app otra vez). */
    var updateDismissed by mutableStateOf(false)

    private var updateFile: java.io.File? = null

    /** Busca una versión nueva. [manual] = true muestra mensajes aunque no haya nada nuevo. */
    fun checkForUpdate(manual: Boolean = false) {
        if (Config.QA_BUILD) return
        if (update is UpdateState.Downloading) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            val latest = UpdateManager.latestVersion()
            val current = UpdateManager.currentVersion(app)
            when {
                latest == null -> if (manual) {
                    Toast.makeText(app, "No se pudo buscar actualizaciones. Revisa tu conexión.", Toast.LENGTH_LONG).show()
                }
                latest > current -> {
                    update = UpdateState.Available(latest)
                    updateDismissed = false
                }
                else -> if (manual) {
                    Toast.makeText(app, "Ya tienes la última versión (${UpdateManager.currentName(app)}).", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Descarga la versión nueva y abre el instalador de Android. */
    fun startUpdate() {
        val app = getApplication<Application>()
        val version = (update as? UpdateState.Available)?.version ?: return
        viewModelScope.launch {
            try {
                val cached = updateFile
                val file = if (cached != null && cached.exists()) {
                    cached
                } else {
                    update = UpdateState.Downloading(0)
                    UpdateManager.download(app) { percent -> update = UpdateState.Downloading(percent) }
                        .also { updateFile = it }
                }
                val opened = UpdateManager.install(app, file)
                update = UpdateState.Available(version)
                updateDismissed = true
                if (!opened) {
                    Toast.makeText(
                        app,
                        "Activa \"Permitir desde esta fuente\" para Red Max Plus y vuelve a pulsar Actualizar en Ajustes.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                update = UpdateState.Available(version)
                updateDismissed = true
                Toast.makeText(app, "No se pudo descargar la actualización. Inténtalo de nuevo en Ajustes.", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ------------------------------------------------------------------- login

    var server by mutableStateOf(Config.PORTAL_URL)
    var username by mutableStateOf("")
    var password by mutableStateOf("")
    var rememberMe by mutableStateOf(true)
    var loginState by mutableStateOf(LoginUiState())
        private set

    /**
     * Usuario y contraseña los puso la app (de la sesión guardada), no el cliente. Al empezar a escribir en uno
     * de esos campos se vacía primero: así el usuario nuevo no se pega al viejo ("demo123cliente5").
     */
    var credentialsPrefilled by mutableStateOf(false)
        private set

    /** La entrada en curso (se puede cancelar desde la pantalla). */
    private var loginJob: Job? = null

    /** El cliente empieza a escribir en Usuario o en Contraseña. */
    fun startEditingCredentials(usernameField: Boolean) {
        if (!credentialsPrefilled) return
        if (usernameField) username = ""
        password = ""
        credentialsPrefilled = false
    }

    /** "Cancelar" mientras dice "Entrando…": se deja escribir de inmediato. */
    fun cancelLogin() {
        loginJob?.cancel()
        loginJob = null
        loginState = LoginUiState()
    }

    var liveFormat by mutableStateOf("m3u8")
        private set

    val account: AccountInfo? get() = repo.account
    val library: Library? get() = repo.library

    // --------------------------------------------------------------- contenido

    val live = BrowseState<LiveChannel>(
        kind = Kind.LIVE,
        scope = viewModelScope,
        fetch = { force, progress -> repo.liveCatalog(force, progress) },
        favorites = { repo.library?.favLive },
        recents = { repo.library?.recentLive },
        hideAdult = { parental.locked },
        kidsOnly = { kids.active },
        kidsAllows = { kids.allows(Kind.LIVE, it) },
        beforeRetry = { repo.forgetContentSearch() }
    )

    /** La radio son las categorías de En vivo cuyo nombre dice "radio". */
    val radio = BrowseState<LiveChannel>(
        kind = Kind.LIVE,
        scope = viewModelScope,
        fetch = { _, progress -> repo.liveCatalog(false, progress) },
        favorites = { repo.library?.favLive },
        recents = { repo.library?.recentLive },
        categoryFilter = { it.name.contains("radio", ignoreCase = true) },
        hideAdult = { parental.locked },
        kidsOnly = { kids.active },
        kidsAllows = { kids.allows(Kind.LIVE, it) },
        beforeRetry = { repo.forgetContentSearch() }
    )

    val movies = BrowseState<Movie>(
        kind = Kind.MOVIES,
        scope = viewModelScope,
        fetch = { force, progress -> repo.movieCatalog(force, progress) },
        favorites = { repo.library?.favMovies },
        recents = { repo.library?.recentMovies },
        hideAdult = { parental.locked },
        kidsOnly = { kids.active },
        kidsAllows = { kids.allows(Kind.MOVIES, it) },
        beforeRetry = { repo.forgetContentSearch() }
    )

    val series = BrowseState<SeriesItem>(
        kind = Kind.SERIES,
        scope = viewModelScope,
        fetch = { force, progress -> repo.seriesCatalog(force, progress) },
        favorites = { repo.library?.favSeries },
        recents = { repo.library?.recentSeries },
        hideAdult = { parental.locked },
        kidsOnly = { kids.active },
        kidsAllows = { kids.allows(Kind.SERIES, it) },
        beforeRetry = { repo.forgetContentSearch() }
    )

    // ----------------------------------------------------------- pantalla múltiple

    /** Las tres listas ya llegaron y ninguna trajo nada (sin error): el servidor no mandó contenido a esta cuenta. */
    val noContent: Boolean
        get() = live.arrivedEmpty && movies.arrivedEmpty && series.arrivedEmpty

    /** "Reintentar" del aviso de que no llegó contenido: se vuelven a pedir las tres listas. */
    fun retryContent() {
        repo.forgetContentSearch()
        live.retry()
        movies.retry()
        series.retry()
    }

    // ----------------------------------------------------------- pantalla múltiple (diseño)

    /** Índice del diseño elegido en [MultiLayouts]; null = aún no se elige. */
    var multiLayout by mutableStateOf<Int?>(null)
        private set
    val multiChannels = mutableStateListOf<LiveChannel?>()
    var multiActive by mutableStateOf(0)

    init {
        // La sesión guardada se lee fuera de la pantalla (abrir el almacén cifrado tarda en algunos equipos).
        // Mientras tanto, si se sabe que hay sesión, ya se muestra "Entrando…".
        if (repo.hasSavedSessionHint() != false) {
            loginState = LoginUiState(loading = true)
            loginJob = viewModelScope.launch {
                val stored = withContext(Dispatchers.IO) {
                    try {
                        repo.savedCredentials()
                    } catch (e: Exception) {
                        null
                    }
                }
                if (stored == null) {
                    loginState = LoginUiState()
                    return@launch
                }
                // Si la app trae el servidor fijo, se usa ese aunque la sesión guardada tenga otro:
                // así, cuando el proveedor cambia de dominio, nadie tiene que cerrar sesión.
                val saved = if (Config.PORTAL_URL.isNotBlank()) stored.copy(server = Config.PORTAL_URL) else stored
                server = saved.server
                username = saved.username
                password = saved.password
                credentialsPrefilled = true
                doLogin(saved, remember = true, automatic = true)
            }
        }
    }

    // ------------------------------------------------------------------- login

    fun submitLogin() {
        if (loginState.loading) return
        val serverValue = if (Config.PORTAL_URL.isNotBlank()) Config.PORTAL_URL else server
        if (serverValue.isBlank()) {
            loginState = LoginUiState(error = "Escribe la URL del servidor")
            return
        }
        if (username.isBlank() || password.isEmpty()) {
            loginState = LoginUiState(error = "Escribe tu usuario y contraseña")
            return
        }
        val credentials = Credentials(serverValue.trim(), username.trim(), password.trim())
        loginJob?.cancel()
        loginJob = viewModelScope.launch { doLogin(credentials, rememberMe) }
    }

    private suspend fun doLogin(credentials: Credentials, remember: Boolean, automatic: Boolean = false) {
        loginState = LoginUiState(loading = true)
        // Primero el servidor principal; si no responde o rechaza la conexión, se prueban los de
        // respaldo (Config.BACKUP_URLS) con el mismo usuario y contraseña.
        val servers = if (Config.PORTAL_URL.isNotBlank()) {
            (listOf(credentials.server) + Config.BACKUP_URLS).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        } else {
            listOf(credentials.server)
        }
        val errors = mutableListOf<Exception>()
        for (serverUrl in servers) {
            try {
                repo.login(credentials.copy(server = serverUrl), remember)
                credentialsPrefilled = false
                resetBrowsing()
                liveFormat = repo.liveFormat
                loginState = LoginUiState()
                homeFocus = 0
                stack = listOf(Screen.Home)
                preload()
                checkForUpdate()
                loadNotices()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: AccountRejectedException) {
                // El servidor contestó y la cuenta no sirve (vencida, desactivada o datos incorrectos). Probar los
                // de respaldo solo sumaría intentos fallidos, y con muchos el servidor bloquea el internet del cliente.
                errors += e
                break
            } catch (e: Exception) {
                errors += e
            }
        }
        val rejected = errors.firstOrNull { it is AccountRejectedException } as AccountRejectedException?
        if (rejected != null) {
            // La cuenta guardada ya no sirve (por ejemplo, se acabó la demostración): se olvida para que la app no la
            // vuelva a probar cada vez que se abre, y los campos quedan vacíos para escribir la nueva.
            repo.forgetSavedSessionIf(credentials)
            if (automatic || credentialsPrefilled) {
                username = ""
                password = ""
                credentialsPrefilled = false
            }
        }
        // Lo que dijo el servidor sobre la cuenta es lo más útil; si no contestó, el primer error.
        val shown = rejected ?: errors.firstOrNull { it is AuthException && it !is AccessDeniedException } ?: errors.firstOrNull()
        val message = shown?.userMessage() ?: "No se pudo entrar"
        loginState = LoginUiState(error = message)
        com.example.mitvplayer.FailureReport.login(
            getApplication(),
            user = credentials.username,
            reason = when (rejected?.reason) {
                AccountRejectedException.Reason.EXPIRED -> "cuenta vencida"
                AccountRejectedException.Reason.DISABLED -> "cuenta desactivada"
                AccountRejectedException.Reason.WRONG_CREDENTIALS -> "usuario o contraseña incorrectos"
                AccountRejectedException.Reason.REJECTED -> "el servidor no aceptó el usuario (vencido o datos mal)"
                null -> if (shown is AccessDeniedException) "el servidor rechazó la conexión (${shown.code})" else "sin respuesta del servidor"
            },
            detail = message.lineSequence().first(),
            automatic = automatic
        )
    }

    /**
     * La cuenta dejó de servir mientras se usaba la app (el reproductor lo detectó): se cierra la sesión y la
     * pantalla de entrada queda lista para escribir el usuario nuevo, con el aviso de qué pasó.
     */
    fun endSession(message: String) {
        val rejected = repo.credentials
        lockParental()
        repo.logout()
        if (rejected != null) repo.forgetSavedSessionIf(rejected)
        resetBrowsing()
        username = ""
        password = ""
        credentialsPrefilled = false
        loginState = LoginUiState(error = message)
        stack = listOf(Screen.Login)
    }

    /** Lee las tres listas en segundo plano, a la vez, para que ya estén al abrir cada sección. */
    private fun preload() {
        viewModelScope.launch {
            val started = System.nanoTime()
            val jobs = listOf(
                async { live.loadNow() },
                async { movies.loadNow() },
                async { series.loadNow() }
            )
            jobs.awaitAll()
            com.example.mitvplayer.data.PerfLog.log { "las tres listas listas en ${com.example.mitvplayer.data.PerfLog.ms(started)} ms" }
        }
    }

    // ----------------------------------------------------------- perfil Niños

    /** Pone o quita el perfil Niños (quitarlo pide el PIN antes, en la pantalla). */
    fun setKidsMode(on: Boolean) {
        kids.turn(on)
        if (on) parental.lock()
        live.ensureSelectionVisible()
        radio.ensureSelectionVisible()
        movies.ensureSelectionVisible()
        series.ensureSelectionVisible()
    }

    // --------------------------------------------------- avisos de Red Max Plus

    /** Avisos vigentes que publica el dueño de la app (docs/avisos.json en GitHub). */
    var notices by mutableStateOf<List<AppNotice>>(emptyList())
        private set

    /** Aviso que se muestra al abrir la app (el primero que aún no se ha visto). */
    var noticeToShow by mutableStateOf<AppNotice?>(null)
        private set

    fun loadNotices() {
        if (Config.QA_BUILD) return
        val app = getApplication<Application>()
        viewModelScope.launch {
            val list = AppNotices.fetch()
            notices = list
            noticeToShow = list.firstOrNull { it.always || !AppNotices.seen(app, it.id) }
        }
    }

    fun dismissNotice() {
        val shown = noticeToShow ?: return
        AppNotices.markSeen(getApplication(), shown.id)
        noticeToShow = null
    }

    /** Vuelve a esconder el contenido para adultos. */
    fun lockParental() {
        parental.lock()
        live.ensureSelectionVisible()
        radio.ensureSelectionVisible()
        movies.ensureSelectionVisible()
        series.ensureSelectionVisible()
    }

    fun logout() {
        lockParental()
        repo.logout()
        resetBrowsing()
        password = ""
        loginState = LoginUiState()
        stack = listOf(Screen.Login)
    }

    private fun resetBrowsing() {
        live.reset()
        radio.reset()
        movies.reset()
        series.reset()
        multiLayout = null
        multiChannels.clear()
        multiActive = 0
    }

    // --------------------------------------------------------------- navegación

    fun open(screen: Screen) {
        com.example.mitvplayer.QaProbe.opened(screen.qaName())
        stack = stack + screen
    }

    fun openMovie(movie: Movie, restoreFocus: Boolean = true) {
        movies.restoring = restoreFocus
        repo.library?.recentMovies?.touch(movie.id)
        com.example.mitvplayer.QaProbe.opened("MovieDetails")
        stack = stack + Screen.MovieDetails(movie)
    }

    fun openSeries(item: SeriesItem, restoreFocus: Boolean = true) {
        series.restoring = restoreFocus
        repo.library?.recentSeries?.touch(item.id)
        com.example.mitvplayer.QaProbe.opened("SeriesDetails")
        stack = stack + Screen.SeriesDetails(item)
    }

    /** Prueba automática: vuelve al inicio y abre la pantalla pedida (solo si ya hay sesión). */
    fun qaOpen(screen: Screen) {
        if (stack.firstOrNull() != Screen.Home) return
        stack = listOf(Screen.Home)
        open(screen)
    }

    fun back() {
        if (stack.size > 1) {
            com.example.mitvplayer.QaProbe.opened(stack[stack.size - 2].qaName())
            stack = stack.dropLast(1)
        }
    }

    // ------------------------------------------------------------------ ajustes

    fun toggleLiveFormat() {
        val next = if (liveFormat == "m3u8") "ts" else "m3u8"
        repo.liveFormat = next
        liveFormat = next
    }

    /** Vuelve a descargar las tres listas. */
    fun refreshAll() {
        viewModelScope.launch {
            live.loadNow(force = true)
            radio.loadNow(force = true)
            movies.loadNow(force = true)
            series.loadNow(force = true)
        }
    }

    fun clearFavorites() {
        repo.library?.clearFavorites()
    }

    fun clearHistory() {
        repo.library?.clearHistory()
    }

    // ---------------------------------------------------------------- favoritos

    fun isFavorite(kind: Kind, id: String): Boolean = repo.library?.favorites(kind)?.has(id) ?: false

    fun toggleFavorite(kind: Kind, id: String) {
        repo.library?.favorites(kind)?.toggle(id)
    }

    // ----------------------------------------------------------------- detalles

    suspend fun loadMovieInfo(movie: Movie): MovieInfo? =
        try {
            repo.movieInfo(movie.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    suspend fun loadSeriesDetail(item: SeriesItem): SeriesDetail = repo.seriesDetail(item.id)

    // ---------------------------------------------------------------------- guía

    suspend fun epgFor(channelId: String): List<EpgEntry> =
        try {
            repo.epgNowNext(channelId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    suspend fun epgTable(channelId: String): List<EpgEntry> = repo.epgTable(channelId)

    /** Guía completa de un canal con caché (para la cuadrícula); si falla, devuelve vacío. */
    suspend fun epgTableFor(channelId: String): List<EpgEntry> =
        try {
            repo.epgTableCached(channelId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }

    // ------------------------------------------------------------ reproducción

    fun liveUrl(channel: LiveChannel): String = repo.liveUrl(channel.id)

    fun markWatched(channel: LiveChannel) {
        repo.library?.recentLive?.touch(channel.id)
    }

    fun playLive(context: Context, channels: List<LiveChannel>, index: Int) {
        channels.getOrNull(index)?.let { markWatched(it) }
        val playItems = channels.map { channel -> liveItemFor(channel, repo.liveUrl(channel.id)) }
        // Para ir a un canal por su número aunque no esté en esta lista (respeta el control parental y el perfil Niños).
        PlaybackQueue.directory = live.visibleItems
        PlayerActivity.start(context, playItems, index)
    }

    /** [fromStart] = true empieza desde el principio aunque haya un minuto guardado. */
    fun playMovie(context: Context, movie: Movie, fromStart: Boolean = false, info: MovieInfo? = null) {
        repo.library?.recentMovies?.touch(movie.id)
        val item = PlayItem(
            title = movie.name,
            subtitle = null,
            url = repo.movieUrl(movie),
            isLive = false,
            resume = ResumeTag("movie", movie.id, movie.extension, movie.poster, movie.categoryId),
            fromStart = fromStart,
            subs = SubtitleQuery(
                kind = "movie",
                titles = listOfNotNull(info?.originalName?.let { cleanTitle(it) }?.takeIf { it.isNotBlank() }, cleanTitle(movie.name)).distinct(),
                year = yearOf(movie.name) ?: info?.releaseDate?.take(4)?.toIntOrNull(),
                imdbId = info?.imdbId,
                tmdbId = info?.tmdbId,
                cacheKey = "movie_${movie.id}"
            )
        )
        PlayerActivity.start(context, listOf(item), 0)
    }

    /** Minuto guardado de un episodio, si se dejó a medias. */
    fun savedEpisode(episodeId: String): ResumeEntry? = repo.library?.progress?.find("episode", episodeId)

    /** Abre el tráiler en YouTube (o en el navegador). */
    fun openTrailer(context: Context, url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(context, "No hay ninguna app para abrir el tráiler. Instala YouTube o un navegador.", Toast.LENGTH_LONG).show()
        }
    }

    /** Minuto guardado de una película, si se dejó a medias. */
    fun savedMovie(movie: Movie): ResumeEntry? = repo.library?.progress?.find("movie", movie.id)

    /** Continúa algo que se dejó a medias (desde "Continuar viendo"). */
    fun playResume(context: Context, entry: ResumeEntry) {
        val url = if (entry.type == "movie") repo.movieUrlById(entry.id, entry.ext) else repo.episodeUrlById(entry.id, entry.ext)
        val item = PlayItem(
            title = entry.title,
            subtitle = entry.subtitle,
            url = url,
            isLive = false,
            resume = ResumeTag(entry.type, entry.id, entry.ext, entry.image, entry.category),
            subs = if (entry.type == "movie") {
                SubtitleQuery(
                    kind = "movie",
                    titles = listOf(cleanTitle(entry.title)),
                    year = yearOf(entry.title),
                    cacheKey = "movie_${entry.id}"
                )
            } else {
                val numbers = Regex("""T(\d+)\s*·\s*E(\d+)""").find(entry.subtitle.orEmpty())
                SubtitleQuery(
                    kind = "episode",
                    titles = listOf(cleanTitle(entry.title)),
                    season = numbers?.groupValues?.get(1)?.toIntOrNull(),
                    episode = numbers?.groupValues?.get(2)?.toIntOrNull(),
                    cacheKey = "episode_${entry.id}"
                )
            }
        )
        PlayerActivity.start(context, listOf(item), 0)
    }

    fun removeResume(entry: ResumeEntry) {
        repo.library?.progress?.remove(entry.type, entry.id)
    }

    /** "Continuar viendo" sin lo que el control parental esconde. */
    val resumeEntries: List<ResumeEntry>
        get() = repo.library?.progress?.entries.orEmpty().filter { entry ->
            val state = if (entry.type == "movie") movies else series
            !state.isBlocked(entry.category)
        }

    /** Reproduce el episodio elegido y, al terminar, sigue con los siguientes (también de otras temporadas). */
    fun playEpisode(context: Context, show: SeriesItem, detail: SeriesDetail, episode: Episode) {
        repo.library?.recentSeries?.touch(show.id)
        val all = detail.seasons.values.flatten()
        val start = all.indexOfFirst { it.id == episode.id }.coerceAtLeast(0)
        val playItems = all.map { e ->
            PlayItem(
                title = show.name,
                subtitle = "T${e.season} · E${e.number} — ${e.title}",
                url = repo.episodeUrl(e),
                isLive = false,
                resume = ResumeTag("episode", e.id, e.extension, e.image ?: show.cover, show.categoryId),
                subs = SubtitleQuery(
                    kind = "episode",
                    titles = listOf(cleanTitle(show.name)),
                    imdbId = detail.imdbId,
                    tmdbId = detail.tmdbId,
                    season = e.season,
                    episode = e.number,
                    cacheKey = "episode_${e.id}"
                )
            )
        }
        PlayerActivity.start(context, playItems, start)
    }

    /** Reproduce un programa ya emitido (Catch up). */
    fun playArchive(context: Context, channel: LiveChannel, entry: EpgEntry) {
        val item = PlayItem(
            title = channel.name,
            subtitle = "${formatHm(entry.start)} – ${formatHm(entry.end)}  ${entry.title}",
            url = repo.archiveUrl(channel, entry),
            isLive = false
        )
        PlayerActivity.start(context, listOf(item), 0)
    }

    fun playFile(context: Context, title: String, fileUrl: String) {
        PlayerActivity.start(context, listOf(PlayItem(title, null, fileUrl, isLive = false)), 0)
    }

    // ---------------------------------------------------------------- grabación

    /** Graba el canal (máximo 2 horas) y lo guarda en la memoria del dispositivo. [minutes] = null graba el máximo. */
    fun startRecording(context: Context, channel: LiveChannel, minutes: Int? = null) {
        if (RecordingManager.current != null) {
            Toast.makeText(context, "Ya hay una grabación en curso. Puedes detenerla en Grabaciones.", Toast.LENGTH_LONG).show()
            return
        }
        val activity = context.findActivity()
        if (activity != null) {
            val needed = ArrayList<String>()
            // Android 13+: sin este permiso la grabación funciona, pero no se ve el aviso con el botón "Detener".
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.POST_NOTIFICATIONS)
            // Android 9 o menos: hace falta para guardar en la carpeta Películas.
            if (Build.VERSION.SDK_INT < 29 &&
                context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (needed.isNotEmpty()) activity.requestPermissions(needed.toTypedArray(), 77)
        }
        RecordingService.start(context, repo.recordUrl(channel.id), channel.name, minutes)
        Toast.makeText(
            context,
            "Grabando ${channel.name}. Máximo 2 horas; se guarda sola en Películas/Red Max Plus.",
            Toast.LENGTH_LONG
        ).show()
    }

    // ---------------------------------------------------- grabaciones programadas

    /** Grabaciones programadas desde la guía (observable). */
    val scheduledRecordings: List<ScheduledRecording>
        get() = RecordingScheduler.store(getApplication()).items

    fun isScheduled(channelId: String, startSec: Long): Boolean =
        RecordingScheduler.store(getApplication()).has(channelId, startSec)

    /** Programa que el canal grabe este programa cuando empiece. */
    fun scheduleRecording(context: Context, channel: LiveChannel, entry: EpgEntry) {
        val store = RecordingScheduler.store(context)
        RecordingScheduler.schedule(
            context,
            ScheduledRecording(
                id = store.idFor(channel.id, entry.start),
                channelId = channel.id,
                channelName = channel.name,
                title = entry.title.ifBlank { channel.name },
                startSec = entry.start,
                endSec = entry.end
            )
        )
        // Para que la grabación funcione con la app cerrada hace falta que la sesión esté guardada y el permiso de avisos.
        val activity = context.findActivity()
        if (activity != null && Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 77)
        }
        val tail = if (rememberMe) "" else " Activa \"Mantener la sesión iniciada\" al entrar para que también funcione con la app cerrada."
        Toast.makeText(
            context,
            "Listo: se grabará ${entry.title.ifBlank { channel.name }} a las ${formatHm(entry.start)}.$tail",
            Toast.LENGTH_LONG
        ).show()
    }

    fun cancelScheduled(context: Context, id: String) {
        RecordingScheduler.cancel(context, id)
    }

    // ----------------------------------------------------------- pantalla múltiple

    fun chooseMultiLayout(index: Int) {
        val cells = MultiLayouts.getOrNull(index) ?: return
        multiLayout = index
        multiActive = 0
        // Los canales ya elegidos se conservan mientras quepan en el diseño nuevo.
        val previous = multiChannels.toList()
        multiChannels.clear()
        repeat(cells.size) { multiChannels.add(previous.getOrNull(it)) }
    }
}
