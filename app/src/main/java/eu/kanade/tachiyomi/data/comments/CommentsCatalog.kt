package eu.kanade.tachiyomi.data.comments

import eu.kanade.tachiyomi.data.scores.ScoreServer
import eu.kanade.tachiyomi.data.scores.ScoresBackoff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/** The sites the server has, with the user's order and switches, and the languages it translates. */
internal class CommentsCatalog(
    private val scope: CoroutineScope,
    private val client: CommentsClient,
    private val preferences: CommentsPreferences,
    private val backoff: ScoresBackoff,
    private val currentServer: () -> ScoreServer?,
    private val currentServerGen: () -> Long,
    private val isOnline: () -> Boolean,
    private val onUnsupportedServer: (String) -> Unit,
    private val clock: () -> Long,
) {
    private class Load(val server: ScoreServer) {
        lateinit var job: Job

        @Volatile
        var isDone = false
    }

    private val _sites = MutableStateFlow(preferences.mergeSites(preferences.getRememberedSites()))
    val sites: StateFlow<List<CommentSite>> = _sites.asStateFlow()

    private val _languages = MutableStateFlow(preferences.getRememberedLanguages())
    val languages: StateFlow<TranslationLanguages> = _languages.asStateFlow()

    private val lock = Any()
    private var load: Load? = null

    /** Address of the server the list is from. */
    private var loadedFrom: String? = null

    /** Sites in answers of this server that its own list doesn't have. */
    private val unlisted = HashSet<String>()

    fun isLoadedFrom(server: ScoreServer): Boolean = synchronized(lock) { loadedFrom == server.address }

    fun onServerChanged() {
        synchronized(lock) {
            load?.job?.cancel()
            load = null
            loadedFrom = null
            unlisted.clear()
        }
    }

    fun onSwitchesChanged() {
        _sites.value = preferences.mergeSites(preferences.getRememberedSites())
    }

    /** Switched off, also while the server doesn't list it. As it is stored now: [sites] follows a change later. */
    fun isOff(site: String): Boolean {
        val chosen = preferences.getAllSiteConfigs().firstOrNull { it.id.equals(site, ignoreCase = true) }?.enabled
        val isOn = chosen
            ?: preferences.getRememberedSites().firstOrNull { it.site.equals(site, ignoreCase = true) }?.defaultOn
        return isOn == false
    }

    fun isShown(site: String): Boolean = _sites.value.any { it.enabled && it.id.equals(site, ignoreCase = true) }

    /**
     * Before an answer with these [named] sites is shown: gets the list again when one of them is new, as the user's
     * switches and the server's default count for it. A site the server doesn't list even then is asked about once.
     *
     * @return false when the list was needed and didn't come
     */
    suspend fun learn(named: Collection<String>, server: ScoreServer): Boolean {
        val new = named.mapTo(HashSet()) { it.lowercase(Locale.ROOT) } - listed() - synchronized(lock) { unlisted.toSet() }
        if (new.isEmpty()) return true
        if (!load(server)) return false
        synchronized(lock) { unlisted += new - listed() }
        return true
    }

    private fun listed(): Set<String> = _sites.value.mapTo(HashSet()) { it.id.lowercase(Locale.ROOT) }

    /** One at a time, in [scope]: it goes on when those who wait for it leave. False when the list didn't come. */
    suspend fun load(server: ScoreServer): Boolean {
        if (!isOnline() || backoff.isBackingOff()) return false
        val generation = currentServerGen()
        val current = synchronized(lock) {
            load?.takeIf { it.job.isActive && it.server == server } ?: Load(server).also { started ->
                load = started
                started.job = scope.launch { started.isDone = run(server, generation) }
            }
        }
        current.job.join()
        return current.isDone
    }

    private suspend fun run(server: ScoreServer, generation: Long): Boolean {
        val startedAt = clock()
        try {
            val sites = client.getSites(server)
            if (currentServer() != server) return false
            backoff.recordSuccess(generation, startedAt)

            val languages = try {
                client.getLanguages(server)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (currentServer() != server) return false

            // Together at the end, so that nobody asks with only one of them
            preferences.setRememberedSites(sites)
            languages?.let(preferences::setRememberedLanguages)
            synchronized(lock) { loadedFrom = server.address }
            _sites.value = preferences.mergeSites(sites)
            languages?.let { _languages.value = it }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (_: CommentsNotSupportedException) {
            if (currentServer() == server) onUnsupportedServer(server.address)
        } catch (e: Exception) {
            if (currentServer() == server && isOnline() && isCommentsBackoffFailure(e)) {
                backoff.recordFailure(generation, startedAt)
            }
        }
        return false
    }
}
