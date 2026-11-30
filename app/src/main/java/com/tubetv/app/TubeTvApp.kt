package com.tubetv.app

import android.app.Application
import com.tubetv.app.data.Connection
import com.tubetv.app.data.RetryingSource
import com.tubetv.app.data.YouTubeSource
import com.tubetv.app.data.library.AppDatabase
import com.tubetv.app.data.library.ChannelLibrary
import com.tubetv.app.data.library.SearchHistory
import com.tubetv.app.data.library.WatchHistoryDao
import com.tubetv.app.data.update.UpdateChecker
import com.tubetv.app.data.youtube.NewPipeSource
import com.tubetv.app.data.youtube.StreamHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.util.Locale
import java.util.concurrent.TimeUnit

class TubeTvApp : Application() {

    lateinit var http: OkHttpClient
        private set
    /** For the video player: sends each stream request with the user agent YouTube expects for it. */
    lateinit var playerHttp: OkHttpClient
        private set
    lateinit var source: YouTubeSource
        private set
    lateinit var connection: Connection
        private set
    lateinit var history: WatchHistoryDao
        private set
    lateinit var library: ChannelLibrary
        private set
    lateinit var searchHistory: SearchHistory
        private set
    lateinit var updates: UpdateChecker
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var prefetchJob: Job? = null

    /**
     * Gets a video ready to play once its card has kept focus for a moment, so scrolling past
     * cards doesn't fetch every one of them.
     */
    fun prefetch(url: String) {
        prefetchJob?.cancel()
        prefetchJob = scope.launch {
            delay(PREFETCH_DELAY_MS)
            source.prefetch(url)
        }
    }

    /**
     * Saves where the viewer is in a video. Runs here rather than in the player's own scope, which is
     * cancelled as soon as the player closes and would drop the save made on the way out.
     */
    fun saveWatch(record: com.tubetv.app.data.library.WatchRecord) {
        scope.launch { history.upsert(record) }
    }

    override fun onCreate() {
        super.onCreate()
        Strings.language = UiLanguage.of(languageLocale(titleLanguage))
        http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        playerHttp = http.newBuilder().addInterceptor(StreamHeaders).build()
        connection = Connection(this)
        // Lists saved by older builds have English titles (see FeedCache.FILE_NAME).
        File(filesDir, "feeds.json").delete()
        source = RetryingSource(NewPipeSource(http, languageLocale(titleLanguage)), connection)
        val db = AppDatabase.create(this)
        history = db.watchHistory()
        library = ChannelLibrary(db.channels())
        searchHistory = SearchHistory(this)
        updates = UpdateChecker(http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build(), BuildConfig.VERSION_CODE)
    }

    private val settings by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    private fun languageLocale(tag: String?): Locale = tag?.let(Locale::forLanguageTag) ?: Locale.getDefault()

    /** The language tag the menus and titles are in (see [TitleLanguages]); null follows the TV's language. */
    val titleLanguage: String? get() = settings.getString(KEY_TITLE_LANGUAGE, null)

    /** Switches the app's language and drops the saved lists, which have titles in the old one. */
    fun setTitleLanguage(tag: String?) {
        settings.edit().putString(KEY_TITLE_LANGUAGE, tag).apply()
        Strings.language = UiLanguage.of(languageLocale(tag))
        source.setLanguage(languageLocale(tag))
        File(filesDir, com.tubetv.app.data.library.FeedCache.FILE_NAME).delete()
    }

    private companion object {
        const val PREFETCH_DELAY_MS = 600L
        const val KEY_TITLE_LANGUAGE = "title_language"
    }
}
