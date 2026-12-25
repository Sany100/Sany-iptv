package com.sany.iptv

import android.app.AlertDialog
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

class NativeMoviesScreen(
    private val context: Context,
    private val seriesMode: Boolean,
    private val light: Boolean,
    private val accent: Int,
    private val onPlay: (String, String) -> Unit,
    private val onManageExtensions: () -> Unit = {},
    private val onOpenExtensionProvider: (String) -> Unit = {},
    private val onOpenExtensionTitle: (String, String, String) -> Unit = { _, _, _ -> }
) {
    private class FastMovieScrollView(context: Context) : ScrollView(context) {
        override fun fling(velocityY: Int) { super.fling((velocityY * 2.0f).toInt()) }
    }
    private class FastMovieHorizontalScrollView(context: Context) : HorizontalScrollView(context) {
        override fun fling(velocityX: Int) { super.fling((velocityX * 2.0f).toInt()) }
    }
    private data class Movie(val title: String, val url: String, val category: String, val poster: String)
    private data class MovieShelfCard(val title: String, val poster: String, val onClick: () -> Unit)
    private data class CachedMovieItem(val provider: String, val title: String, val url: String, val poster: String)
    private val useTvFocus = context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    private val prefs = context.getSharedPreferences("sany_iptv", Context.MODE_PRIVATE)
    // Daylight uses the same clean white canvas as Anime Series; dark mode is unchanged.
    private val bg = if (light) Color.WHITE else Color.BLACK
    private val card = if (light) Color.rgb(245, 247, 250) else Color.rgb(25, 25, 28)
    private val fg = if (light) Color.rgb(20, 27, 38) else Color.WHITE
    private val muted = if (light) Color.rgb(90, 101, 118) else Color.rgb(205, 214, 228)
    private val mainHandler = Handler(Looper.getMainLooper())
    // Keep image networking and bitmap decoding off the UI thread with a bounded worker pool.
    private val isLowMemoryContext: Boolean by lazy {
        val manager = context.getSystemService(android.app.ActivityManager::class.java)
        manager?.isLowRamDevice == true || (manager?.memoryClass ?: 256) <= 128
    }
    private val posterExecutor = Executors.newFixedThreadPool(
        if (isLowMemoryContext) 1 else if (Runtime.getRuntime().maxMemory() <= 256L * 1024L * 1024L) 2 else 4
    )
    // Bitmap cache sizes are KiB; keep this small on the app's 256MB Java heap devices.
    private val posterMemoryCache = object : android.util.LruCache<String, android.graphics.Bitmap>(
        maxOf(512, minOf(4 * 1024, (Runtime.getRuntime().maxMemory() / 1024L / 64L).toInt()))
    ) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap): Int = value.byteCount / 1024
    }
    // Keep homepage jobs attached to this screen and cancel stale work on rerender.
    private val homeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val homeJobs = mutableListOf<Job>()
    private var movieSearchJob: Job? = null
    private val searchHandler = Handler(Looper.getMainLooper())
    private var searchGeneration = 0
    private var activeMovieProviders: List<String> = emptyList()
    @Volatile private var movieProviderRecoveryStarted = false
    private var searchResultsHost: LinearLayout? = null
    private lateinit var body: LinearLayout
    // Shared outer scroll container lets numbered category pages always reopen at the top.
    private var catalogueScroll: ScrollView? = null

    fun create(): View {
        body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // Smartphone Movies follows the app's inset Liquid Glass page layout;
            // Android TV keeps its original full-bleed layout and dimensions.
            setPadding(if (useTvFocus) 0 else dp(12), dp(if (useTvFocus) 8 else 12),
                if (useTvFocus) 0 else dp(12), dp(24))
            setBackgroundColor(bg)
        }
        val scroll = FastMovieScrollView(context).apply {
            isFillViewport = true
            isNestedScrollingEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body)
        }
        catalogueScroll = scroll
        renderMovies()
        return scroll
    }

    private fun readMovies(): MutableList<Movie> {
        val result = mutableListOf<Movie>()
        try {
            val array = JSONArray(prefs.getString("owner_added_movies", "[]") ?: "[]")
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val title = item.optString("title").trim()
                val url = item.optString("url").trim()
                if (title.isBlank() || !isHttpUrl(url)) continue
                result += Movie(title, url,
                    item.optString("category", "My Movies").trim().ifBlank { "My Movies" },
                    item.optString("poster").trim())
            }
        } catch (_: Exception) { }
        return result
    }

    private fun saveMovies(items: List<Movie>) {
        val array = JSONArray()
        items.forEach { m ->
            array.put(JSONObject().put("title", m.title).put("url", m.url)
                .put("category", m.category).put("poster", m.poster))
        }
        prefs.edit().putString("owner_added_movies", array.toString()).apply()
    }

    private fun renderMovies() {
        homeJobs.forEach { it.cancel() }
        homeJobs.clear()
        body.removeAllViews()
        val movies = readMovies()
        val searchBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(11), dp(16), dp(11))
            background = if (useTvFocus) {
                GradientDrawable(GradientDrawable.Orientation.TL_BR,
                    intArrayOf(accent, 0xFF172B4D.toInt())).apply { cornerRadius = dp(18).toFloat() }
            } else SanyLiquidGlass.background(context, 22, light, accent)
            if (!useTvFocus) SanyLiquidGlass.elevate(this, context, 8f)
        }
        searchBanner.addView(label("DISCOVER MOVIES", 20, Color.WHITE, true))
        val searchBannerSubtitle = label("Search all selected providers at once", 12, 0xFFE5ECF7.toInt(), false)
        searchBanner.addView(searchBannerSubtitle,
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        val searchField = EditText(context).apply {
            hint = "Movie name লিখুন…"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(Color.WHITE)
            setHintTextColor(0xFFD5DFEF.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = if (useTvFocus) GradientDrawable().apply {
                setColor(0x33202020)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), 0x88FFFFFF.toInt())
            } else SanyLiquidGlass.background(context, 14, light, accent)
        }
        applyTvFocusStyle(searchField)
        // Android TV remote: OK on the search field must open the system/TV IME.
        searchField.isFocusable = true
        searchField.isFocusableInTouchMode = true
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            searchField.showSoftInputOnFocus = true
        }
        searchField.setOnClickListener {
            searchField.requestFocus()
            searchField.post {
                val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as? android.view.inputmethod.InputMethodManager
                imm?.showSoftInput(searchField, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        searchField.imeOptions = EditorInfo.IME_ACTION_SEARCH
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        searchRow.addView(searchField, LinearLayout.LayoutParams(0, dp(42), 1f))
        searchRow.addView(button("SEARCH") {
            val query = searchField.text?.toString().orEmpty().trim()
            if (query.isBlank()) {
                searchField.error = "মুভির নাম লিখুন"
                searchField.requestFocus()
            } else {
                searchField.error = null
                scheduleMovieSearch(query, immediate = true)
            }
        }, LinearLayout.LayoutParams(dp(92), dp(42)).apply { leftMargin = dp(8) })
        searchField.setOnEditorActionListener { _, actionId, event ->
            val enterPressed = event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || enterPressed) {
                val query = searchField.text?.toString().orEmpty().trim()
                if (query.isNotBlank()) scheduleMovieSearch(query, immediate = true)
                true
            } else false
        }
        searchBanner.addView(searchRow, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(8) })
        body.addView(searchBanner, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        val liveResults = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        searchResultsHost = liveResults
        body.addView(liveResults, LinearLayout.LayoutParams(-1, -2))

        // Only manually selected, installed Movie extensions are rendered here.
        val installedExtensions = SanyMovieExtensionManager.installed(context)
        val selectedIds = SanyMovieExtensionManager.selectedIds(context).ifEmpty {
            // MultiMovies is the built-in permanent Movie provider; recover its default
            // selection if older installs lost the selected-provider preference.
            installedExtensions.filter { it.id.equals("multimovies", true) }
                .map { it.id }.toSet().also { defaults ->
                    if (defaults.isNotEmpty()) SanyMovieExtensionManager.setSelectedIds(context, defaults)
                }
        }
        val selectedFiles = installedExtensions.filter { it.id in selectedIds }
            .map { java.io.File(it.packagePath) }
        val selectedPaths = selectedFiles.mapNotNull {
            runCatching { it.canonicalPath }.getOrNull()
        }.toSet()
        val selectedFileNames = selectedFiles.map { it.name }.toSet()
        val extensionProviders = SanyCloudStreamPluginRuntime.providers()
            .filter { provider ->
                val supportsMovies = provider.supportedTypes.any {
                    it == com.lagradost.cloudstream3.TvType.Movie ||
                        it == com.lagradost.cloudstream3.TvType.AnimeMovie
                }
                val sourceFile = runCatching { java.io.File(provider.sourcePlugin) }.getOrNull()
                val belongsToSelectedExtension = sourceFile != null && (
                    runCatching { sourceFile.canonicalPath in selectedPaths }.getOrDefault(false) ||
                        sourceFile.name in selectedFileNames
                    )
                supportsMovies && belongsToSelectedExtension
            }
            .distinctBy { it.name.lowercase() }
            .sortedBy { it.name.lowercase() }

        activeMovieProviders = extensionProviders.map { it.name }
        searchField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty().trim()
                searchBannerSubtitle.text = if (query.isBlank()) {
                    "Search all selected providers at once"
                } else {
                    "LIVE SEARCH • $query"
                }
                scheduleMovieSearch(query)
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        if (extensionProviders.isNotEmpty()) {
            addSectionTitle("MOVIE CATEGORIES")
            val homeHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            body.addView(homeHost, LinearLayout.LayoutParams(-1, -2))
            loadMergedExtensionHome(extensionProviders.map { it.name }, homeHost)
        } else {
            body.addView(label(
                "MultiMovies provider is starting…",
                13, muted, false
            ).apply { setPadding(dp(4), dp(12), dp(4), dp(16)) })
            if (!movieProviderRecoveryStarted) {
                movieProviderRecoveryStarted = true
                homeJobs += homeScope.launch {
                    val recovered = runCatching {
                        SanyMovieExtensionManager.syncBuiltInMovieProviders(context)
                        SanyMovieExtensionManager.loadInstalled(context)
                        SanyCloudStreamPluginRuntime.providers().any { provider ->
                            provider.supportedTypes.any { it == com.lagradost.cloudstream3.TvType.Movie || it == com.lagradost.cloudstream3.TvType.AnimeMovie } &&
                                SanyMovieExtensionManager.selectedIds(context).contains("multimovies")
                        }
                    }.onFailure { error ->
                        android.util.Log.e("SANY-MOVIE", "Automatic MultiMovies recovery failed", error)
                    }.getOrDefault(false)
                    if (recovered) mainHandler.post {
                        if (::body.isInitialized) renderMovies()
                    }
                }
            }
        }

        val lastUrl = prefs.getString("movies_continue_url", null)
        movies.firstOrNull { it.url == lastUrl }?.let { movie ->
            addMovieShelf("Continue Watching", listOf(
                MovieShelfCard(movie.title, movie.poster) { playMovie(movie) }
            ), showMore = false)
        }

        movies.groupBy { it.category }.forEach { (category, categoryMovies) ->
            val cards = categoryMovies.map { movie ->
                MovieShelfCard(movie.title, movie.poster) { playMovie(movie) }
            }
            addMovieShelf(category, cards)
        }
        if (movies.isEmpty() && extensionProviders.isEmpty()) {
            body.addView(label(
                "এখনো কোনো Movie link বা active Movie extension নেই।\nEXTENSIONS চাপ দিয়ে Movie provider install করো।",
                14, muted, false
            ).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(44), dp(12), dp(44))
            })
        }
    }

    private fun readCachedMovieShelves(allowedProviders: Set<String>): List<Map.Entry<String, LinkedHashMap<String, MovieShelfCard>>> {
        val file = java.io.File(context.filesDir, "movie_provider_home_cache_v1.json")
        if (!file.isFile || file.length() !in 1..(8L * 1024L * 1024L)) return emptyList()
        return runCatching {
            val root = JSONObject(file.readText())
            if (root.optInt("schema") != 1) return@runCatching emptyList()
            val categories = root.optJSONArray("categories") ?: JSONArray()
            val result = LinkedHashMap<String, LinkedHashMap<String, MovieShelfCard>>()
            for (i in 0 until categories.length()) {
                val categoryObject = categories.optJSONObject(i) ?: continue
                val category = categoryObject.optString("name").trim()
                if (category.isBlank()) continue
                val items = categoryObject.optJSONArray("items") ?: continue
                val bucket = result.getOrPut(category) { LinkedHashMap() }
                for (j in 0 until items.length()) {
                    val item = items.optJSONObject(j) ?: continue
                    val provider = item.optString("provider").trim()
                    if (allowedProviders.none { it.equals(provider, true) }) continue
                    val title = item.optString("title").trim()
                    val url = item.optString("url").trim()
                    val poster = item.optString("poster")
                    if (provider.isBlank() || title.isBlank() || url.isBlank()) continue
                    val key = title.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
                    if (key.isBlank() || bucket.containsKey(key)) continue
                    bucket[key] = MovieShelfCard(title, poster) {
                        onOpenExtensionTitle(provider, url, title)
                    }
                }
            }
            result.entries.filter { it.value.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    private fun saveCachedMovieShelves(
        shelves: List<Map.Entry<String, LinkedHashMap<String, MovieShelfCard>>>,
        sourceItems: List<Triple<String, com.lagradost.cloudstream3.SearchResponse, String>>
    ) {
        val root = JSONObject().put("schema", 1).put("savedAt", System.currentTimeMillis())
        val categories = JSONArray()
        shelves.forEach { (category, cards) ->
            val items = JSONArray()
            cards.values.forEach { card ->
                val source = sourceItems.firstOrNull {
                    it.third == category && it.second.name == card.title && it.second.posterUrl.orEmpty() == card.poster
                } ?: return@forEach
                items.put(JSONObject()
                    .put("provider", source.first)
                    .put("title", source.second.name)
                    .put("url", source.second.url)
                    .put("poster", source.second.posterUrl.orEmpty()))
            }
            if (items.length() > 0) categories.put(JSONObject().put("name", category).put("items", items))
        }
        root.put("categories", categories)
        val file = java.io.File(context.filesDir, "movie_provider_home_cache_v1.json")
        val temporary = java.io.File(context.filesDir, "movie_provider_home_cache_v1.json.tmp")
        runCatching {
            temporary.writeText(root.toString())
            if (!temporary.renameTo(file)) {
                temporary.copyTo(file, overwrite = true)
                temporary.delete()
            }
        }.onFailure {
            android.util.Log.w("SANY-MOVIE", "Could not save Movie homepage cache", it)
            temporary.delete()
        }
    }

    /** Render saved Movie shelves immediately, then refresh both providers in the background. */
    private fun loadMergedExtensionHome(providerNames: List<String>, host: LinearLayout) {
        host.removeAllViews()
        val cachedShelves = readCachedMovieShelves(providerNames.toSet())
        if (cachedShelves.isNotEmpty()) {
            renderMovieCategoryPage(host, cachedShelves, 1)
            host.addView(label("আপডেট করা হচ্ছে…", 10, muted, false), 0)
        } else {
            host.addView(label("Loading movie categories…", 13, muted, false))
        }
        val job = homeScope.launch {
            val result = runCatching {
                kotlinx.coroutines.withTimeout(90_000L) {
                    kotlinx.coroutines.coroutineScope {
                        providerNames.map { providerName ->
                            async(Dispatchers.IO) {
                                var lastError: Throwable? = null
                                var homepage = runCatching {
                                    SanyCloudStreamPluginRuntime.homePage(providerName, 1, forceRefresh = false)
                                }.onFailure { lastError = it }.getOrDefault(emptyList())
                                // On phones, avoid repeating every homepage request immediately after
                                // a failed first pass. The visible Retry action (or next visit) performs
                                // a fresh attempt. Keep the existing Android TV retry behavior unchanged.
                                if (homepage.isEmpty() && useTvFocus) {
                                    homepage = runCatching {
                                        SanyCloudStreamPluginRuntime.homePage(providerName, 1, forceRefresh = true)
                                    }.onFailure { lastError = it }.getOrDefault(emptyList())
                                } else if (homepage.isEmpty()) {
                                    android.util.Log.i(
                                        "SANY-MOVIE",
                                        "Phone homepage: skipped duplicate forced refresh for $providerName; retry remains available"
                                    )
                                }
                                Triple(
                                    providerName,
                                    homepage.map { shelf -> shelf.name to shelf.list },
                                    lastError?.message ?: if (homepage.isEmpty()) "Provider returned no homepage items." else null
                                )
                            }
                        }.map { it.await() }
                    }
                }
            }
            mainHandler.post {
                if (host.parent == null) return@post
                result.onSuccess { providerResults ->
                    val providerShelves = providerResults.map { Triple(it.first, it.second, it.third) }
                    val categoryItems = LinkedHashMap<String, LinkedHashMap<String, MovieShelfCard>>()
                    val sourceItems = mutableListOf<Triple<String, com.lagradost.cloudstream3.SearchResponse, String>>()
                    providerShelves.forEach { (providerName, shelves, _) ->
                        shelves.forEach shelfLoop@{ (shelfName, items) ->
                            val category = shelfName.trim().ifBlank { "Movies" }
                            val bucket = categoryItems.getOrPut(category) { LinkedHashMap() }
                            items.forEach itemLoop@{ item ->
                                val title = item.name.trim()
                                val url = item.url.trim()
                                if (title.isBlank() || url.isBlank()) return@itemLoop
                                val key = title.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
                                if (key.isBlank() || bucket.containsKey(key)) return@itemLoop
                                bucket[key] = MovieShelfCard(title, item.posterUrl.orEmpty()) {
                                    onOpenExtensionTitle(providerName, url, title)
                                }
                                sourceItems += Triple(providerName, item, category)
                            }
                        }
                    }
                    val mergedShelves = categoryItems.entries.sortedBy { it.key.lowercase() }
                        .filter { it.value.isNotEmpty() }
                    if (mergedShelves.isEmpty()) {
                        if (cachedShelves.isEmpty()) {
                            host.removeAllViews()
                            val detail = providerShelves.mapNotNull { (name, _, error) ->
                                error?.takeIf { it.isNotBlank() }?.let { "$name: $it" }
                            }.joinToString("\n")
                            host.addView(label(
                                if (detail.isBlank()) "MultiMovies homepage returned no categories. Check your internet connection and retry."
                                else "MultiMovies homepage could not load:\n$detail",
                                13, muted, false
                            ))
                            host.addView(button("RETRY MULTIMOVIES HOMEPAGE") {
                                loadMergedExtensionHome(providerNames, host)
                            }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(10) })
                        }
                    } else {
                        saveCachedMovieShelves(mergedShelves, sourceItems)
                        renderMovieCategoryPage(host, mergedShelves, 1)
                    }
                }.onFailure { error ->
                    android.util.Log.w("SANY-MOVIE", "Movie homepage refresh failed; keeping cached shelves: ${error.message}", error)
                    if (cachedShelves.isEmpty()) {
                        host.removeAllViews()
                        host.addView(label("Movie catalogue is updating automatically…", 13, muted, false))
                    }
                }
            }
        }
        homeJobs.add(job)
    }

    /** Add curated popular shelves before provider-native Movie homepage shelves. */
    private fun withPopularMovieCategories(
        shelves: List<Map.Entry<String, LinkedHashMap<String, MovieShelfCard>>>
    ): List<Map.Entry<String, LinkedHashMap<String, MovieShelfCard>>> {
        val allCards = shelves.flatMap { (category, cards) ->
            cards.values.map { card -> Triple(category, card.title, card) }
        }.distinctBy { it.third.title.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "") }
        val definitions = listOf(
            "Global Drama Movie" to { category: String, title: String ->
                val value = "$category $title".lowercase()
                value.contains("drama") && !listOf("series", "season", "episode", "tv show").any(value::contains)
            },
            "Drama Series" to { category: String, title: String ->
                val value = "$category $title".lowercase()
                value.contains("drama") && listOf("series", "season", "episode", "tv show", "serial").any(value::contains)
            },
            "Popular Series" to { category: String, title: String ->
                val value = "$category $title".lowercase()
                listOf("series", "season", "episode", "tv show", "popular series").any(value::contains)
            },
            "K-Drama" to { category: String, title: String ->
                val value = "$category $title".lowercase()
                listOf("k-drama", "kdrama", "korean").any(value::contains)
            }
        )
        val curated = definitions.mapNotNull { (name, matches) ->
            val cards = LinkedHashMap<String, MovieShelfCard>()
            allCards.filter { (category, title, _) -> matches(category, title) }
                .forEach { (_, _, card) ->
                    val key = card.title.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
                    if (key.isNotBlank() && !cards.containsKey(key)) cards[key] = card
                }
            if (cards.isEmpty()) null else java.util.AbstractMap.SimpleEntry(name, cards)
        }
        val curatedNames = curated.map { it.key }.toSet()
        return curated + shelves.filterNot { it.key in curatedNames }
    }

    /** Compact landscape category banners stay at the top of the Movie homepage. */
    private fun addMovieCategoryBanners(
        host: LinearLayout,
        shelves: List<Map.Entry<String, LinkedHashMap<String, MovieShelfCard>>>
    ) {
        val categories = shelves.filter { it.value.isNotEmpty() }
        if (categories.isEmpty()) return
        host.addView(label("BROWSE CATEGORIES", 16, fg, true), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(2)
            bottomMargin = dp(10)
            leftMargin = dp(4)
        })
        val scroller = FastMovieHorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isNestedScrollingEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val rail = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        scroller.addView(rail)
        val screenWidthDp = context.resources.displayMetrics.widthPixels /
            context.resources.displayMetrics.density
        val bannerWidth = (screenWidthDp * 0.36f).toInt().coerceIn(136, 205)
        val bannerHeight = (bannerWidth * 0.58f).toInt().coerceIn(86, 132)
        categories.forEach { (category, cards) ->
            val first = cards.values.firstOrNull() ?: return@forEach
            val banner = FrameLayout(context).apply {
                isFocusable = true
                applyTvFocusStyle(this)
                background = SanyLiquidGlass.background(context, 12, light, accent)
                clipToOutline = true
                setOnClickListener { openMovieShelfPage(category, cards.values.toList()) }
            }
            val poster = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(card)
                contentDescription = "$category movie category"
            }
            banner.addView(poster, FrameLayout.LayoutParams(-1, -1))
            if (first.poster.startsWith("http")) loadPoster(first.poster, poster)
            val caption = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.BOTTOM
                setPadding(dp(9), dp(18), dp(9), dp(8))
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0x00101010, 0xDD080B12.toInt())
                )
            }
            caption.addView(label(category, 13, Color.WHITE, true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            caption.addView(label("${cards.size} MOVIES", 9, 0xFFE1E7F0.toInt(), false).apply {
                setPadding(0, dp(3), 0, 0)
            })
            banner.addView(caption, FrameLayout.LayoutParams(-1, dp(54), Gravity.BOTTOM))
            rail.addView(banner, LinearLayout.LayoutParams(dp(bannerWidth), dp(bannerHeight)).apply {
                rightMargin = dp(8)
            })
        }
        host.addView(scroller, LinearLayout.LayoutParams(-1, dp(bannerHeight)).apply {
            bottomMargin = dp(14)
        })
    }

    /** Show six Movie categories at a time, with numbered navigation below. */
    private fun renderMovieCategoryPage(
        host: LinearLayout,
        shelves: List<Map.Entry<String, LinkedHashMap<String, MovieShelfCard>>>,
        requestedPage: Int
    ) {
        if (host.parent == null) return
        val homepageShelves = withPopularMovieCategories(shelves)
        val pageSize = 6
        val pageCount = ((homepageShelves.size + pageSize - 1) / pageSize).coerceAtLeast(1)
        val page = requestedPage.coerceIn(1, pageCount)
        host.removeAllViews()
        addMovieCategoryBanners(host, homepageShelves)
        homepageShelves.drop((page - 1) * pageSize).take(pageSize).forEach { (category, cards) ->
            addMovieShelf(category, cards.values.toList(), host)
        }
        if (pageCount > 1) {
            val pager = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(10), dp(4), dp(22))
            }
            pager.addView(button("‹") {
                renderMovieCategoryPage(host, shelves, page - 1)
                catalogueScroll?.post { catalogueScroll?.scrollTo(0, 0) }
            }.apply {
                isEnabled = page > 1
                alpha = if (page > 1) 1f else 0.4f
            })
            val first = maxOf(1, minOf(page - 2, pageCount - 4))
            val last = minOf(pageCount, first + 4)
            for (number in first..last) {
                pager.addView(button(number.toString()) {
                    renderMovieCategoryPage(host, shelves, number)
                    catalogueScroll?.post { catalogueScroll?.scrollTo(0, 0) }
                }.apply {
                    alpha = if (number == page) 1f else 0.72f
                }, LinearLayout.LayoutParams(dp(42), dp(40)).apply {
                    leftMargin = dp(3)
                    rightMargin = dp(3)
                })
            }
            pager.addView(button("›") {
                renderMovieCategoryPage(host, shelves, page + 1)
                catalogueScroll?.post { catalogueScroll?.scrollTo(0, 0) }
            }.apply {
                isEnabled = page < pageCount
                alpha = if (page < pageCount) 1f else 0.4f
            })
            host.addView(pager, LinearLayout.LayoutParams(-1, -2))
        }
    }

    /** Debounced live search across every selected Movie provider. */
    private fun scheduleMovieSearch(rawQuery: String, immediate: Boolean = false) {
        searchHandler.removeCallbacksAndMessages("movie-search")
        val query = rawQuery.trim()
        val host = searchResultsHost ?: return
        if (activeMovieProviders.isEmpty()) {
            host.removeAllViews()
            host.addView(label("কোনো active Movie provider পাওয়া যায়নি। EXTENSIONS থেকে provider নির্বাচন করুন।", 13, muted, false))
            return
        }
        searchGeneration += 1
        val generation = searchGeneration
        movieSearchJob?.cancel()
        host.removeAllViews()
        if (query.isBlank()) return
        host.addView(label("Searching all providers…", 13, muted, false))
        val searchTask = Runnable {
            movieSearchJob = homeScope.launch {
                val result = runCatching {
                    kotlinx.coroutines.withTimeout(20_000L) {
                        kotlinx.coroutines.coroutineScope {
                            activeMovieProviders.map { providerName ->
                                this.async(Dispatchers.IO) {
                                    providerName to runCatching {
                                        SanyCloudStreamPluginRuntime.search(providerName, query)
                                    }.getOrDefault(emptyList())
                                }
                            }.map { it.await() }
                        }
                    }
                }
                mainHandler.post {
                    if (generation != searchGeneration || host.parent == null) return@post
                    host.removeAllViews()
                    result.onSuccess { providerResults ->
                        val unique = LinkedHashMap<String, Triple<String, String, MovieShelfCard>>()
                        providerResults.forEach { (providerName, items) ->
                            items.forEach { item ->
                                val title = item.name.trim()
                                val url = item.url.trim()
                                val key = title.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
                                if (title.isNotBlank() && url.isNotBlank() && key.isNotBlank() && !unique.containsKey(key)) {
                                    unique[key] = Triple(
                                        providerName,
                                        url,
                                        MovieShelfCard(title, item.posterUrl.orEmpty()) {
                                            onOpenExtensionTitle(providerName, url, title)
                                        }
                                    )
                                }
                            }
                        }
                        if (unique.isEmpty()) host.addView(label("কোনো Movie পাওয়া যায়নি।", 13, muted, false))
                        else addMovieShelf("SEARCH RESULTS • ${unique.size}", unique.values.map { it.third }, host, showMore = false)
                    }.onFailure { error ->
                        host.addView(label("Search failed: ${error.message ?: error.javaClass.simpleName}", 13, muted, false))
                    }
                }
            }
        }
        searchHandler.postAtTime(searchTask, "movie-search", android.os.SystemClock.uptimeMillis() + if (immediate) 0L else 450L)
    }

    /** Anime-style category rail: three large posters visible, swipe sideways for the rest. */
    private fun addMovieShelf(
        title: String,
        cards: List<MovieShelfCard>,
        parent: LinearLayout = body,
        showMore: Boolean = true
    ) {
        if (cards.isEmpty()) return
        val heading = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heading.addView(label(title, 19, fg, true), LinearLayout.LayoutParams(0, -2, 1f))
        if (showMore) {
            heading.addView(label("SEE MORE  ⌄", 12, accent, true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(8), dp(8))
                isFocusable = true
                applyTvFocusStyle(this)
                contentDescription = "See more $title"
                setOnClickListener { openMovieShelfPage(title, cards) }
            })
        }
        parent.addView(heading, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })

        val scroller = FastMovieHorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            isNestedScrollingEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val rail = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        scroller.addView(rail)
        val screenWidthDp = context.resources.displayMetrics.widthPixels /
            context.resources.displayMetrics.density
        // Show exactly three banners on phones and four on Android TV.
        val visibleCount = if (useTvFocus) 4 else 3
        val horizontalInset = if (useTvFocus) 28f else 4f
        val cardWidth = ((screenWidthDp - horizontalInset) / visibleCount).toInt().coerceAtLeast(96)
        // Slightly taller phone posters make the three visible Movie banners easier to see.
        val posterHeight = (cardWidth * if (useTvFocus) 1.45f else 1.58f).toInt()
        cards.forEach { item ->
            val tile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isFocusable = true
                applyTvFocusStyle(this)
                setOnClickListener { item.onClick() }
            }
            val isNowPlaying = prefs.getString("movies_now_playing_title", "").equals(item.title, ignoreCase = true)
            val frame = FrameLayout(context).apply {
                background = SanyLiquidGlass.background(context, 14, light, accent)
                clipToOutline = true
                SanyLiquidGlass.elevate(this, context, 5f)
                if (isNowPlaying) {
                    foreground = GradientDrawable().apply {
                        cornerRadius = dp(14).toFloat()
                        setStroke(dp(3), 0xFF35B8FF.toInt())
                    }
                    elevation = dp(8).toFloat()
                }
            }
            if (isNowPlaying) frame.addView(label("▶ PLAYING", 9, Color.WHITE, true).apply {
                setPadding(dp(7), dp(4), dp(7), dp(4))
                background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(0xFF36C5FF.toInt(), 0xFF0875F5.toInt())).apply { cornerRadius = dp(16).toFloat() }
            }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(6), dp(6), 0, 0)
            })
            val poster = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(card)
            }
            frame.addView(poster, FrameLayout.LayoutParams(-1, -1))
            if (item.poster.startsWith("http")) loadPoster(item.poster, poster)
            else frame.addView(label("SANY\nMOVIES", 16, muted, true).apply {
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_CENTER
            }, FrameLayout.LayoutParams(-1, -1))
            tile.addView(frame, LinearLayout.LayoutParams(dp(cardWidth), dp(posterHeight)))
            tile.addView(label(item.title, 13, fg, false).apply {
                maxLines = 2
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(3), dp(6), dp(3), 0)
            }, LinearLayout.LayoutParams(dp(cardWidth), dp(44)))
            rail.addView(tile, LinearLayout.LayoutParams(dp(cardWidth), -2).apply {
                rightMargin = dp(2)
            })
        }
        parent.addView(scroller, LinearLayout.LayoutParams(-1, -2).apply {
            // Phone poster rail bleeds to both screen edges, removing the dark side gutters.
            if (!useTvFocus && parent === body) {
                leftMargin = -dp(12)
                rightMargin = -dp(12)
            }
            bottomMargin = dp(18)
        })
    }

    /** Dedicated category dropdown page, matching Anime's three-column poster grid. */
    private fun openMovieShelfPage(title: String, cards: List<MovieShelfCard>) {
        if (cards.isEmpty()) return
        homeJobs.forEach { it.cancel() }
        homeJobs.clear()
        body.removeAllViews()

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(8), dp(2), dp(14))
        }
        header.addView(button("←  BACK") { renderMovies() })
        header.addView(label(title, 20, fg, true), LinearLayout.LayoutParams(0, -2, 1f).apply {
            leftMargin = dp(12)
        })
        header.addView(label("${cards.size} titles", 12, muted, false))
        body.addView(header, LinearLayout.LayoutParams(-1, -2))

        val screenWidthDp = context.resources.displayMetrics.widthPixels /
            context.resources.displayMetrics.density
        val cardWidth = ((screenWidthDp - 12f) / 3f).toInt().coerceAtLeast(96)
        val posterHeight = (cardWidth * 1.42f).toInt()
        var gridRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            clipChildren = false
            clipToPadding = false
        }
        cards.forEachIndexed { index, item ->
            val tile = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isFocusable = true
                applyTvFocusStyle(this)
                setPadding(dp(1), 0, dp(1), dp(8))
                setOnClickListener { item.onClick() }
            }
            val isNowPlaying = prefs.getString("movies_now_playing_title", "").equals(item.title, ignoreCase = true)
            val frame = FrameLayout(context).apply {
                background = SanyLiquidGlass.background(context, 12, light, accent)
                clipToOutline = true
                SanyLiquidGlass.elevate(this, context, 5f)
                if (isNowPlaying) {
                    foreground = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(3), 0xFF35B8FF.toInt())
                    }
                    elevation = dp(8).toFloat()
                }
            }
            if (isNowPlaying) frame.addView(label("▶ PLAYING", 9, Color.WHITE, true).apply {
                setPadding(dp(7), dp(4), dp(7), dp(4))
                background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(0xFF36C5FF.toInt(), 0xFF0875F5.toInt())).apply { cornerRadius = dp(16).toFloat() }
            }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(6), dp(6), 0, 0)
            })
            val poster = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(card)
            }
            frame.addView(poster, FrameLayout.LayoutParams(-1, -1))
            if (item.poster.startsWith("http")) loadPoster(item.poster, poster)
            else frame.addView(label("SANY\nMOVIES", 16, muted, true).apply {
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_CENTER
            }, FrameLayout.LayoutParams(-1, -1))
            tile.addView(frame, LinearLayout.LayoutParams(-1, dp(posterHeight)))
            tile.addView(label(item.title, 12, fg, true).apply {
                maxLines = 2
                gravity = Gravity.CENTER
                textAlignment = View.TEXT_ALIGNMENT_CENTER
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(2), dp(5), dp(2), dp(3))
            }, LinearLayout.LayoutParams(-1, dp(42)))
            gridRow.addView(tile, LinearLayout.LayoutParams(0, -2, 1f))
            if (index % 3 == 2) {
                body.addView(gridRow, LinearLayout.LayoutParams(-1, -2))
                gridRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.TOP
                    clipChildren = false
                    clipToPadding = false
                }
            }
        }
        if (cards.size % 3 != 0) {
            repeat(3 - (cards.size % 3)) {
                gridRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            }
            body.addView(gridRow, LinearLayout.LayoutParams(-1, -2))
        }
        body.addView(View(context), LinearLayout.LayoutParams(1, dp(24)))
    }

    private fun addSectionTitle(title: String) {
        val heading = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heading.addView(label(title, 19, fg, true))
        body.addView(heading, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8)
            bottomMargin = dp(12)
        })
    }

    private fun loadPoster(url: String, target: ImageView) {
        target.tag = url
        posterMemoryCache.get(url)?.let { cached ->
            target.setImageBitmap(cached)
            return
        }
        posterExecutor.execute {
            var connection: HttpURLConnection? = null
            var decoded: android.graphics.Bitmap? = null
            var tempFile: java.io.File? = null
            try {
                val directory = java.io.File(context.cacheDir, "movie_posters").apply { mkdirs() }
                val cachedFile = java.io.File(directory, url.hashCode().toString() + ".img")
                if (!cachedFile.exists() || cachedFile.length() == 0L) {
                    val temp = java.io.File(directory, cachedFile.name + ".tmp")
                    tempFile = temp
                    connection = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 2000
                        readTimeout = 3000
                        instanceFollowRedirects = true
                        useCaches = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 SANY-IPTV")
                        setRequestProperty("Accept", "image/avif,image/webp,image/*,*/*;q=0.8")
                    }
                    connection.inputStream.use { input ->
                        temp.outputStream().use { output ->
                            val buffer = ByteArray(16 * 1024)
                            var total = 0
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > 8 * 1024 * 1024) throw java.io.IOException("Poster image exceeds 8 MB")
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    connection.disconnect()
                    connection = null
                    if (!temp.renameTo(cachedFile)) {
                        temp.copyTo(cachedFile, overwrite = true)
                        temp.delete()
                    }
                }
                if (cachedFile.isFile && cachedFile.length() in 1..(8L * 1024L * 1024L)) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(cachedFile.absolutePath, bounds)
                    var sample = 1
                    val decodeLimit = if (isLowMemoryContext) 240 else 420
                    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= decodeLimit) sample *= 2
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
                    }
                    decoded = BitmapFactory.decodeFile(cachedFile.absolutePath, options)
                }
                decoded?.let { bitmap ->
                    posterMemoryCache.put(url, bitmap)
                    mainHandler.post {
                        if (target.tag == url && !bitmap.isRecycled) target.setImageBitmap(bitmap)
                    }
                }
            } catch (_: Exception) {
                decoded?.takeUnless { it.isRecycled }?.recycle()
                tempFile?.delete()
            } finally {
                connection?.disconnect()
            }
        }
    }
    private fun playMovie(movie: Movie) {
        prefs.edit().putString("movies_continue_url", movie.url).apply()
        onPlay(movie.title, movie.url)
    }

    private fun showAddMovieDialog() {
        val form = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        fun field(hintText: String, uri: Boolean = false) = EditText(context).apply {
            hint = hintText; setSingleLine(true); setTextColor(Color.WHITE)
            if (uri) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val title = field("Movie name")
        val url = field("Movie video URL (HTTP / HTTPS)", true)
        val category = field("Category (e.g. Bollywood, Bangla, Netflix)").apply { setText("My Movies") }
        val poster = field("Poster image URL (optional)", true)
        form.addView(title); form.addView(url); form.addView(category); form.addView(poster)
        AlertDialog.Builder(context).setTitle("Add your movie").setView(form)
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("ADD") { _, _ ->
                val name = title.text.toString().trim()
                val video = url.text.toString().trim()
                val group = category.text.toString().trim().ifBlank { "My Movies" }
                val image = poster.text.toString().trim()
                if (name.isBlank() || !isHttpUrl(video) || (image.isNotBlank() && !isHttpUrl(image))) {
                    AlertDialog.Builder(context).setMessage("Movie name এবং সঠিক HTTP/HTTPS video URL দিন। Poster URL দিলে সেটিও সঠিক হতে হবে।")
                        .setPositiveButton("OK", null).show()
                } else {
                    val items = readMovies()
                    if (items.none { it.url == video }) { items.add(Movie(name, video, group, image)); saveMovies(items) }
                    renderMovies()
                }
            }.show()
    }

    private fun showRemoveDialog(movie: Movie) {
        AlertDialog.Builder(context).setTitle("Remove movie?")
            .setMessage(movie.title + "\n\nRemove করতে মুভির কার্ডে long-press করো।")
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("REMOVE") { _, _ ->
                saveMovies(readMovies().filterNot { it.url == movie.url })
                if (prefs.getString("movies_continue_url", null) == movie.url) prefs.edit().remove("movies_continue_url").apply()
                renderMovies()
            }.show()
    }

    private fun isHttpUrl(value: String): Boolean = runCatching {
        val parsed = URL(value)
        (parsed.protocol == "http" || parsed.protocol == "https") && parsed.host.isNotBlank()
    }.getOrDefault(false)

    private fun label(value: String, size: Int, color: Int, bold: Boolean) = TextView(context).apply {
        text = value; textSize = size.toFloat(); setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun applyTvFocusStyle(view: View) {
        if (!useTvFocus) return
        view.isFocusable = true
        view.isFocusableInTouchMode = false
        val focused = GradientDrawable().apply {
            setColor(Color.argb(if (light) 52 else 72, 55, 145, 255))
            cornerRadius = dp(12).toFloat()
            setStroke(dp(3), accent)
        }
        val idle = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(12).toFloat()
        }
        view.foreground = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), idle)
        }
        if (android.os.Build.VERSION.SDK_INT >= 21) view.stateListAnimator = null
        if (android.os.Build.VERSION.SDK_INT >= 26) view.defaultFocusHighlightEnabled = false
        view.setOnFocusChangeListener { focusedView, hasFocus ->
            focusedView.elevation = 0f
            if (hasFocus) focusedView.requestRectangleOnScreen(
                android.graphics.Rect(0, 0, focusedView.width, focusedView.height), false
            )
        }
    }

    private fun button(value: String, action: () -> Unit) = TextView(context).apply {
        text = value; gravity = Gravity.CENTER; textSize = 12f; typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE); isFocusable = true
                applyTvFocusStyle(this); setPadding(dp(8), dp(8), dp(8), dp(8))
        background = rounded(accent, 12); setOnClickListener { action() }
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        if (color == card) {
            if (light) intArrayOf(0xEFFFFFFF.toInt(), 0xDDE6F1FF.toInt(), 0xF7FFFFFF.toInt())
            else intArrayOf(0xAA49688F.toInt(), 0xB0121D30.toInt(), 0xAA202F49.toInt())
        } else intArrayOf(color, color)
    ).apply {
        cornerRadius = dp(radius).toFloat()
        if (color == card) setStroke(dp(1), if (light) 0xDFFFFFFF.toInt() else 0xBDA9CFFF.toInt())
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
