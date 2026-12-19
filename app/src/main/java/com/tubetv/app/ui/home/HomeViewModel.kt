package com.tubetv.app.ui.home

import com.tubetv.app.Strings
import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.tubetv.app.data.Kiosks
import com.tubetv.app.data.YouTubeSource
import com.tubetv.app.data.library.BrowsedChannel
import com.tubetv.app.data.library.CachedFeed
import com.tubetv.app.data.library.ChannelLibrary
import com.tubetv.app.data.library.FeedCache
import com.tubetv.app.data.library.WatchHistoryDao
import com.tubetv.app.data.library.WatchRecord
import com.tubetv.app.data.model.ChannelSummary
import com.tubetv.app.data.model.VideoSummary
import com.tubetv.app.ui.common.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** One list from several channels' uploads, newest first; videos without a date go last. */
fun mergeLatest(perChannel: List<List<VideoSummary>>, max: Int = 150): List<VideoSummary> =
    perChannel.flatten()
        .distinctBy { it.url }
        .sortedByDescending { it.uploadedAtMs ?: Long.MIN_VALUE }
        .take(max)

/** Takes one from each list in turn, so no single source fills the start; drops repeats. */
fun interleave(lists: List<List<VideoSummary>>): List<VideoSummary> {
    val out = LinkedHashMap<String, VideoSummary>()
    val longest = lists.maxOfOrNull { it.size } ?: 0
    for (i in 0 until longest) for (list in lists) list.getOrNull(i)?.let { out.putIfAbsent(it.url, it) }
    return out.values.toList()
}

/** One of the 首页 tabs' video lists. */
data class FeedState(
    val videos: List<VideoSummary> = emptyList(),
    val loading: Boolean = false,
    val loaded: Boolean = false,
    val error: String? = null,
    /** False when 为你推荐 has nothing of the viewer's yet and shows YouTube's lists instead. */
    val personal: Boolean = true,
    /** Goes up each time a reload replaces the list, so the grid can go back to the top. */
    val generation: Int = 0,
)

/** The newest uploads across the favourite channels. */
data class LatestState(
    val videos: List<VideoSummary> = emptyList(),
    val loading: Boolean = false,
    /** Channels whose videos could not be loaded. */
    val failed: List<String> = emptyList(),
    val error: String? = null,
    /** How many of [videos] the grid shows; scrolling down shows [LATEST_PAGE] more. */
    val shown: Int = LATEST_PAGE,
    /** Goes up each time a refresh starts, so the grid can go back to the top once. */
    val generation: Int = 0,
) {
    val visible get() = videos.take(shown)
    val hasMore get() = shown < videos.size
}

const val LATEST_PAGE = 24

class HomeViewModel(
    private val source: YouTubeSource,
    private val history: WatchHistoryDao,
    private val library: ChannelLibrary,
    private val prefs: SharedPreferences,
    private val cache: FeedCache,
) : ViewModel() {

    /** The open tab (see [HomeTab]), kept across visits to a video and app restarts. */
    private val _selectedTab = MutableStateFlow(
        HomeTab.entries.getOrNull(prefs.getInt(KEY_TAB, HomeTab.Home.ordinal)) ?: HomeTab.Home,
    )
    val selectedTab: StateFlow<HomeTab> = _selectedTab.asStateFlow()

    fun selectTab(tab: HomeTab) {
        if (_selectedTab.value == tab) return
        _selectedTab.value = tab
        prefs.edit().putInt(KEY_TAB, tab.ordinal).apply()
    }

    val continueWatching: StateFlow<List<WatchRecord>> =
        history.recent(CONTINUE_LIMIT).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Null until the database has answered, so the tabs don't flash "no favourites". */
    val favourites: StateFlow<List<ChannelSummary>?> =
        library.favourites.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val browsed: StateFlow<List<BrowsedChannel>?> =
        library.browsed.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val _latest = MutableStateFlow(LatestState())
    val latest: StateFlow<LatestState> = _latest.asStateFlow()
    private var latestJob: Job? = null
    private var latestChannels: List<ChannelSummary> = emptyList()

    init {
        viewModelScope.launch {
            // Show last time's list straight away while the channels are asked again.
            cache.load()[LATEST_CACHE]?.videos?.takeIf { it.isNotEmpty() }?.let { videos ->
                if (_latest.value.videos.isEmpty()) _latest.update { it.copy(videos = videos) }
                videos.groupBy { it.channelUrl }.forEach { (url, list) -> if (url != null) noteUploads(url, list) }
            }
            // Reload the newest videos whenever the set of favourites changes.
            library.favourites.distinctUntilChangedBy { list -> list.map { it.url }.toSet() }.collect {
                latestChannels = it
                refreshLatest()
            }
        }
    }

    /** Each channel's newest upload time we know of, by channel URL, for the "新" marks. */
    private val _newestUpload = MutableStateFlow<Map<String, Long>>(emptyMap())
    val newestUpload: StateFlow<Map<String, Long>> = _newestUpload.asStateFlow()
    private var browsedUpdatesJob: Job? = null

    private fun noteUploads(channelUrl: String, videos: List<VideoSummary>) {
        val newest = videos.mapNotNull { it.uploadedAtMs }.maxOrNull() ?: return
        _newestUpload.update { it + (channelUrl to newest) }
    }

    /** Whether a channel uploaded in the last week and since it was last opened ([lastVisitedAt]). */
    fun hasNew(channelUrl: String, lastVisitedAt: Long?, newest: Map<String, Long>): Boolean {
        val upload = newest[channelUrl] ?: return false
        return upload > System.currentTimeMillis() - NEW_WINDOW_MS && (lastVisitedAt == null || upload > lastVisitedAt)
    }

    /** Looks up the newest uploads of browsed channels (favourites come with 最新视频), once per app run. */
    fun loadBrowsedUpdates() {
        if (browsedUpdatesJob != null) return
        browsedUpdatesJob = viewModelScope.launch {
            val channels = library.browsed.first().take(BROWSED_UPDATES_MAX)
            val gate = Semaphore(CONCURRENT_CHANNELS)
            coroutineScope {
                channels.filter { it.url !in _newestUpload.value }.forEach { c ->
                    launch { gate.withPermit { runCatching { source.latestVideos(c.url) }.getOrNull()?.let { noteUploads(c.url, it) } } }
                }
            }
        }
    }

    fun showMoreLatest() {
        _latest.update { if (it.hasMore) it.copy(shown = it.shown + LATEST_PAGE) else it }
    }

    /**
     * Asks every favourite channel for its newest uploads. What is on screen stays, and each
     * channel's videos are swapped in as soon as that channel answers.
     */
    fun refreshLatest() {
        latestJob?.cancel()
        latestJob = viewModelScope.launch {
            val channels = latestChannels
            if (channels.isEmpty()) {
                _latest.value = LatestState()
                return@launch
            }
            val urls = channels.map { it.url }.toSet()
            val perChannel = _latest.value.videos.filter { it.channelUrl in urls }
                .groupBy { it.channelUrl!! }.toMutableMap()
            val failed = mutableListOf<Pair<ChannelSummary, Exception>>()
            _latest.update {
                LatestState(mergeLatest(perChannel.values.toList()), loading = true, generation = it.generation + 1)
            }
            val gate = Semaphore(LATEST_CONCURRENCY)
            coroutineScope {
                channels.forEach { c ->
                    launch {
                        try {
                            val videos = gate.withPermit { source.latestVideos(c.url) }
                            noteUploads(c.url, videos)
                            perChannel[c.url] = videos.map { it.withChannel(c) }
                            _latest.update { it.copy(videos = mergeLatest(perChannel.values.toList())) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            failed += c to e
                        }
                    }
                }
            }
            _latest.update {
                it.copy(
                    loading = false,
                    failed = failed.map { (c, _) -> c.name },
                    error = failed.takeIf { _ -> it.videos.isEmpty() }?.firstOrNull()?.second?.userMessage(),
                )
            }
            saveFeeds()
        }
    }

    /** The open tab across the top of 首页, kept like [selectedTab]. */
    private val _selectedFeed = MutableStateFlow(
        FeedTab.entries.getOrNull(prefs.getInt(KEY_FEED, 0)) ?: FeedTab.ForYou,
    )
    val selectedFeed: StateFlow<FeedTab> = _selectedFeed.asStateFlow()

    private val _feeds = MutableStateFlow<Map<FeedTab, FeedState>>(emptyMap())
    val feeds: StateFlow<Map<FeedTab, FeedState>> = _feeds.asStateFlow()
    private val feedJobs = mutableMapOf<FeedTab, Job>()
    /** When each tab's list was fetched, so saving one tab doesn't make the others look fresh. */
    private val feedSavedAt = mutableMapOf<FeedTab, Long>()

    init {
        viewModelScope.launch {
            // Show the lists from last time straight away; reload only those that have gone stale.
            val now = System.currentTimeMillis()
            val cached = cache.load()
            _feeds.update { feeds ->
                feeds + FeedTab.entries.mapNotNull { tab ->
                    val c = cached[tab.name] ?: return@mapNotNull null
                    if (feeds[tab] != null) return@mapNotNull null
                    if (tab == FeedTab.ForYou) rememberShown(c.videos.map { it.url })
                    feedSavedAt[tab] = c.savedAtMs
                    tab to FeedState(c.videos, loaded = now - c.savedAtMs < FEED_FRESH_MS, personal = c.personal)
                }
            }
            loadFeed(_selectedFeed.value)?.join()
            // Then the other tabs, one at a time, so switching to them is instant.
            for (tab in FeedTab.entries) loadFeed(tab)?.join()
        }
    }

    fun selectFeed(tab: FeedTab) {
        loadFeed(tab)
        if (_selectedFeed.value == tab) return
        _selectedFeed.value = tab
        prefs.edit().putInt(KEY_FEED, tab.ordinal).apply()
    }

    /**
     * Loads a 首页 tab the first time it opens, when its saved list is stale, or when [force]d (OK on
     * the tab, 重试). Returns the load, or null when the tab is already loaded or loading.
     */
    fun loadFeed(tab: FeedTab, force: Boolean = false): Job? {
        val current = _feeds.value[tab]
        if (!force && current != null && current.loading) return feedJobs[tab]
        if (!force && current != null && current.loaded && current.error == null) return null
        feedJobs[tab]?.cancel()
        return viewModelScope.launch {
            updateFeed(tab) { it.copy(loading = true, error = null) }
            try {
                if (tab.kioskId != null) {
                    val videos = source.kiosk(tab.kioskId)
                    updateFeed(tab) { FeedState(videos, loaded = true, generation = it.generation + 1) }
                } else {
                    loadForYou()
                }
                feedSavedAt[tab] = System.currentTimeMillis()
                saveFeeds()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed reload keeps the list it already had on screen.
                updateFeed(tab) { it.copy(loading = false, loaded = true, error = e.userMessage().takeIf { _ -> it.videos.isEmpty() }) }
            }
        }.also { feedJobs[tab] = it }
    }

    /** Saves the 首页 tabs' lists and 最新视频's, for the next start. */
    private suspend fun saveFeeds() {
        val now = System.currentTimeMillis()
        val feeds = _feeds.value.filterValues { it.error == null && it.videos.isNotEmpty() }
            .map { (tab, f) -> tab.name to CachedFeed(feedSavedAt[tab] ?: now, f.videos, f.personal) }.toMap()
        val latest = _latest.value.videos.takeIf { it.isNotEmpty() }
            ?.let { mapOf(LATEST_CACHE to CachedFeed(now, it)) }.orEmpty()
        cache.save(feeds + latest)
    }

    private fun updateFeed(tab: FeedTab, change: (FeedState) -> FeedState) =
        _feeds.update { it + (tab to change(it[tab] ?: FeedState())) }

    /** Videos 为你推荐 has shown lately, so a reload brings different ones. */
    private val shownForYou = LinkedHashSet<String>()
    /** Each watched video's suggestions, fetched once per app run. */
    private val relatedCache = HashMap<String, List<VideoSummary>>()

    /**
     * 为你推荐: suggestions next to a random few of the videos watched lately, shuffled, leaving out
     * what it showed before, so each reload is a new mix. The list fills in as each answer arrives.
     * With nothing watched yet, YouTube's own lists mixed together.
     */
    private suspend fun loadForYou() = coroutineScope {
        val watched = history.recent(SEED_POOL).first()
        if (watched.isEmpty()) {
            showKioskMix()
            return@coroutineScope
        }
        val watchedUrls = watched.map { it.videoUrl }.toSet()
        val picked = LinkedHashMap<String, VideoSummary>()
        var replaced = false
        // Adds videos to the list on screen; the first batch replaces the old list.
        fun show(videos: List<VideoSummary>) {
            val fresh = videos.filter { it.url !in picked && it.url !in watchedUrls }.take(RECOMMEND_MAX - picked.size)
            if (fresh.isEmpty()) return
            fresh.forEach { picked[it.url] = it }
            updateFeed(FeedTab.ForYou) {
                if (replaced) it.copy(videos = it.videos + fresh)
                else it.copy(videos = fresh, personal = true, generation = it.generation + 1)
            }
            replaced = true
        }
        // A few watched videos at a time, all at once (these run on the main thread between requests,
        // so they take turns safely), until the list is full enough or every watched video was asked.
        val seeds = watched.shuffled().toMutableList()
        while (picked.size < RECOMMEND_MIN && seeds.isNotEmpty()) {
            val batch = seeds.take(SEEDS).also { seeds.removeAll(it) }
            batch.map { seed ->
                async {
                    val related = relatedCache[seed.videoUrl]
                        ?: runCatching { source.related(seed.videoUrl) }.getOrNull()?.also { relatedCache[seed.videoUrl] = it }
                        ?: return@async
                    show(related.filter { it.url !in shownForYou }.shuffled().take(PER_SEED))
                }
            }.awaitAll()
        }
        // Still short (suggestions failed to load, or were all shown before): fill up with suggestions
        // shown before, then YouTube's own lists, rather than leave a few lonely videos.
        if (picked.size < RECOMMEND_MIN) show(relatedCache.values.flatten().distinctBy { it.url }.shuffled())
        if (picked.size < RECOMMEND_MIN) {
            runCatching { kioskMix() }.getOrNull()?.let(::show)
        }
        if (picked.isEmpty()) {
            showKioskMix()
            return@coroutineScope
        }
        rememberShown(picked.keys)
        updateFeed(FeedTab.ForYou) { it.copy(loading = false, loaded = true, error = null) }
    }

    private fun rememberShown(urls: Collection<String>) {
        shownForYou.addAll(urls)
        while (shownForYou.size > SHOWN_MAX) shownForYou.remove(shownForYou.first())
    }

    /** YouTube's lists mixed together, for a viewer with no history yet. */
    private suspend fun showKioskMix() {
        val mixed = kioskMix()
        updateFeed(FeedTab.ForYou) {
            FeedState(mixed.take(RECOMMEND_MAX), loaded = true, personal = false, generation = it.generation + 1)
        }
    }

    /** YouTube's public lists, shuffled and mixed together. */
    private suspend fun kioskMix(): List<VideoSummary> = coroutineScope {
        val kiosks = FeedTab.entries.filter { it.kioskId != null }
            .map { tab -> async { tab to runCatching { source.kiosk(tab.kioskId!!) } } }
            .awaitAll()
        // The other tabs can show what was just fetched instead of asking again.
        kiosks.forEach { (tab, r) ->
            r.getOrNull()?.let { list -> if (_feeds.value[tab]?.loaded != true) updateFeed(tab) { FeedState(list, loaded = true) } }
        }
        val mixed = interleave(kiosks.mapNotNull { it.second.getOrNull()?.shuffled() })
        if (mixed.isEmpty()) kiosks.firstNotNullOfOrNull { it.second.exceptionOrNull() }?.let { throw it }
        mixed
    }

    fun removeFavourite(url: String) = viewModelScope.launch { library.removeFavourite(url) }
    fun addFavourite(channel: ChannelSummary) = viewModelScope.launch { library.addFavourite(channel) }
    fun forgetBrowsed(url: String) = viewModelScope.launch { library.forget(url) }
    fun clearBrowsed() = viewModelScope.launch { library.clearBrowsed() }

    companion object {
        private const val KEY_TAB = "selected_tab_v4"
        /** 继续观看 lists this many of the latest videos watched, finished ones included. */
        private const val CONTINUE_LIMIT = 100
        private const val KEY_FEED = "selected_feed"
        private const val CONCURRENT_CHANNELS = 4
        /** 最新视频 asks this many channels at once; the one-off check of browsed channels, [CONCURRENT_CHANNELS]. */
        private const val LATEST_CONCURRENCY = 8
        private const val LATEST_CACHE = "latest"
        /** 为你推荐 picks its starting videos at random from this many watched lately... */
        private const val SEED_POOL = 20
        /** ...this many of them, and up to [PER_SEED] suggestions from each. */
        private const val SEEDS = 5
        private const val PER_SEED = 10
        private const val SHOWN_MAX = 400
        private const val RECOMMEND_MAX = 40
        /** 为你推荐 keeps asking, then fills up, until it has at least this many. */
        private const val RECOMMEND_MIN = 24
        /** A saved list younger than this is shown without asking YouTube again. */
        private const val FEED_FRESH_MS = 30 * 60_000L
        private const val NEW_WINDOW_MS = 7 * 24 * 3_600_000L
        private const val BROWSED_UPDATES_MAX = 40

        private fun VideoSummary.withChannel(c: ChannelSummary) =
            // The favourite's own address, so a refresh can tell which channel each video came from.
            copy(channelName = channelName ?: c.name, channelUrl = c.url)
    }
}

/** The sections in the bar down the right of the home screen. */
enum class HomeTab {
    Home, Latest, Continue, Favourites, Browsed;

    val label: String get() = when (this) {
        Home -> Strings.home
        Latest -> Strings.latest
        Continue -> Strings.continueWatching
        Favourites -> Strings.favouriteChannels
        Browsed -> Strings.browsedChannels
    }
}

/** The tabs across the top of 首页: picks for the viewer, then YouTube's public lists. */
enum class FeedTab(val kioskId: String?) {
    ForYou(null),
    Live(Kiosks.LIVE),
    Music(Kiosks.MUSIC),
    Gaming(Kiosks.GAMING),
    Movies(Kiosks.MOVIES),
    Podcasts(Kiosks.PODCASTS);

    val label: String get() = if (kioskId == null) Strings.forYou else Kiosks.title(kioskId)
}
