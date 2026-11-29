package aniyomi.lib.m3u8server

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import org.json.JSONArray
import org.json.JSONObject
import uy.kohesive.injekt.injectLazy
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Privacy-first, 100% on-device behavioral taste, duration, bandit retrieval & MMR diversity engine
 * shared across all +18 extensions (`agy_global_taste_v1`).
 *
 * Algorithm v2 architecture:
 * 1. Dual-timescale memory: Long-term stable profile (0.96/day decay) + Short-term session mood
 *    (0.90/hr decay) fused with Empirical-Bayes confidence shrinkage so 1 noisy click never rivals plays.
 * 2. True signal hierarchy & implicit negatives:
 *    - LIBRARY_FAVORITE (high-trust, dedicated 1500-key store, never blocks detail enrichment)
 *    - DETAIL_OPEN (light provisional weight; delta-enriches stub library records; lazy bounce sweep
 *      if opened >90s without playing; never corrupts duration model or permanently blacklists)
 *    - PLAY (strongest signal + repeat-play bonus + bandit arm reward + persistent meta cache recovery)
 *    - IMPRESSION FATIGUE (72h rolling exposure decay on refresh + micro-negative drift on repeated skips)
 * 3. Smart title pre-parser: extracts JAV series prefixes (`SONE`, `DLDSS`, `CEMD`, `JUQ`), JAV format
 *    prefs (`-RM`/`LTX`), bracketed real studios (`[Blacked]`, `[Dogfart]`), preserves XMoviesForYou
 *    parenthesized scene descriptions, normalizes/stems Arabic, and strips Arabic+English boilerplate.
 * 4. Calibrated scorer: top-4 diminishing concept affinity * watch-conversion rate, learned concept
 *    pair synergy (`mmf|dp`, `creampie|gangbang`), word-bounded entity matching, continuous asymmetric
 *    duration curve + missing-duration source priors, and explainable score breakdowns.
 * 5. Adaptive 60/25/15 bandit portfolio retrieval, UCB1 source exploration, cross-source near-duplicate
 *    collapse, Greedy MMR diversity re-ranking, and bilingual search intent parsing (JAV codes, duration
 *    intent, Arabic normalization/stemming/transliteration).
 */
class SmartTasteEngine(
    private val localPreferences: SharedPreferences,
    private val sourceKey: String = "default",
) {
    private val appContext: Application by injectLazy()

    private val preferences: SharedPreferences by lazy {
        runCatching {
            appContext.getSharedPreferences(GLOBAL_PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrDefault(localPreferences)
    }

    private val storageKey: String = DEFAULT_STORAGE_KEY
    private val metaStorageKey: String = META_STORAGE_KEY
    private val localCategoryStorageKey: String = "smart_taste_cats_$sourceKey"

    data class ProfileSnapshot(
        val topSources: List<String>,
        val topConcepts: List<String>,
        val topPerformers: List<String>,
        val topTags: List<String>,
        val topKeywords: List<String>,
        val topBigrams: List<String>,
        val topStudios: List<String>,
        val topCategories: List<String>,
        val watchedCount: Int,
        val totalInteractions: Int,
        val softAnchors: List<String> = DEFAULT_SOFT_ANCHORS,
        val preferredNonJavMinMinutes: Int = DEFAULT_NON_JAV_MIN_MINUTES,
        val nonJavAvgMinutes: Int = DEFAULT_NON_JAV_AVG_MINUTES,
        val javAvgMinutes: Int = DEFAULT_JAV_AVG_MINUTES,
        val topConceptPairs: List<String> = emptyList(),
        val topJavPrefixes: List<String> = emptyList(),
        val topNegativeConcepts: List<String> = emptyList(),
        val libraryCount: Int = 0,
        val playedCount: Int = 0,
    )

    data class ScoreBreakdown(
        val total: Double,
        val conceptPart: Double,
        val pairPart: Double,
        val compositionPart: Double,
        val negativePart: Double,
        val entityPart: Double,
        val durationPart: Double,
        val sourcePart: Double,
        val freshnessPart: Double,
        val matchedConcepts: List<String>,
        val matchedPairs: List<String>,
        val matchedEntities: List<String>,
    )

    enum class ArmKind {
        CORE_CONCEPT,
        CONCEPT_PAIR,
        PERFORMER,
        STUDIO,
        JAV_PREFIX,
        EXPLORE_CONCEPT,
    }

    data class RetrievalArm(
        val id: String,
        val kind: ArmKind,
        val primary: String,
        val secondary: String? = null,
        val familyHint: String? = null,
    )

    data class SourceMeta(
        val id: String,
        val isJav: Boolean = false,
        val isArabic: Boolean = false,
        val isShortForm: Boolean = false,
    )

    data class SearchIntent(
        val rawQuery: String,
        val cleanQuery: String,
        val javCode: String?,
        val explicitMinDurationMin: Int?,
        val hasArabic: Boolean,
        val concepts: Set<String>,
        val normalizedTokens: List<String>,
        val overrideCompositionPenalty: Boolean,
        val transliteratedEntity: String?,
    )

    private data class CachedVideoMeta(
        val title: String?,
        val description: String?,
        val tags: List<String>,
        val performers: List<String>,
        val studios: List<String>,
        val categories: List<String>,
        val durationMinutes: Int?,
        val sourceId: String? = null,
    )

    private data class ShownEntry(
        var count: Int,
        var lastHour: Long,
    )

    private data class ArmStat(
        var pulls: Double,
        var rewards: Double,
    )

    private data class PendingBrowse(
        val urlKey: String,
        val openedAtMs: Long,
        val concepts: Set<String>,
        val isFfmOnly: Boolean,
        val sourceId: String,
    )

    private data class ParsedTitleInfo(
        val cleanText: String,
        val normalizedText: String,
        val paddedNormalized: String,
        val tokens: List<String>,
        val tokenSet: Set<String>,
        val bigrams: List<String>,
        val javPrefix: String?,
        val extractedStudios: List<String>,
        val formatFlags: Set<String>,
    )

    private val lock = Any()

    // Long-term profile maps (persisted, v1 compatible)
    private val sourceUsage = LinkedHashMap<String, Double>()
    private val concepts = LinkedHashMap<String, Double>()
    private val keywords = LinkedHashMap<String, Double>()
    private val bigrams = LinkedHashMap<String, Double>()
    private val tags = LinkedHashMap<String, Double>()
    private val performers = LinkedHashMap<String, Double>()
    private val studios = LinkedHashMap<String, Double>()
    private val categories = LinkedHashMap<String, Double>()
    private val watchedUrls = LinkedHashSet<String>() // Legacy compat union snapshot
    private val sourceDurAvg = LinkedHashMap<String, Double>()

    // v2 profile maps (persisted as optional keys in same JSON)
    private val shortConcepts = LinkedHashMap<String, Double>()
    private val shortPerformers = LinkedHashMap<String, Double>()
    private val shortStudios = LinkedHashMap<String, Double>()
    private val conceptPairs = LinkedHashMap<String, Double>()
    private val negConcepts = LinkedHashMap<String, Double>()
    private val javPrefixes = LinkedHashMap<String, Double>()
    private val formatPrefs = LinkedHashMap<String, Double>()
    private val sourceBrowses = LinkedHashMap<String, Double>()
    private val sourcePlays = LinkedHashMap<String, Double>()
    private val conceptBrowses = LinkedHashMap<String, Double>()
    private val conceptPlays = LinkedHashMap<String, Double>()
    private val recentlyShown = LinkedHashMap<String, ShownEntry>()
    private val armStats = LinkedHashMap<String, ArmStat>()
    private val entityFamily = LinkedHashMap<String, String>()
    private val libraryKeys = LinkedHashSet<String>()
    private val playedKeys = LinkedHashSet<String>()

    // Runtime caches (persisted meta cache loaded lazily)
    private val recentBrowseAtMs = HashMap<String, Long>()
    private val detailsEnrichedUrls = HashSet<String>()
    private val recentMetaByUrl = LinkedHashMap<String, CachedVideoMeta>(140, 0.75f, true)
    private val episodeToAnimeKey = ConcurrentHashMap<String, String>()
    private val pendingBrowses = ConcurrentHashMap<String, PendingBrowse>()
    private val urlToArmId = ConcurrentHashMap<String, String>()
    private val sessionSkippedConceptCounts = HashMap<String, Int>()
    private var metaCacheLoaded: Boolean = false

    private var schemaVersion: Int = 1
    private var lastDecayDay: Long = currentEpochDay()
    private var lastDecayHour: Long = currentEpochHour()
    private var totalInteractions: Int = 0
    private var lastAppliedSeed: String = ""
    private var loadedVersion: Long = -1L
    private var bootVersion: Int = 0
    private var nonJavDurSum: Double = DEFAULT_NON_JAV_AVG_MINUTES * 3.0
    private var nonJavDurCount: Int = 3
    private var javDurSum: Double = DEFAULT_JAV_AVG_MINUTES * 2.0
    private var javDurCount: Int = 2

    fun isEnabled(): Boolean = localPreferences.getBoolean(PREF_SMART_TASTE_KEY, true)

    fun syncSeedFromPreferences() {
        applySeedText(localPreferences.getString(PREF_TASTE_SEED_KEY, null))
        synchronized(lock) {
            ensureFreshLoadedLocked()
            if (ensureBaselineBootstrapLocked()) {
                persistLocked()
            }
        }
    }

    fun getSoftAnchors(): List<String> {
        val raw = preferences.getString(PREF_SOFT_ANCHORS_KEY, null)
            ?: localPreferences.getString(PREF_SOFT_ANCHORS_KEY, null)
            ?: DEFAULT_SOFT_ANCHORS_TEXT
        if (raw.equals("off", ignoreCase = true) || raw.equals("none", ignoreCase = true)) {
            return emptyList()
        }
        val parsed = raw.split(',', ';', '\n')
            .mapNotNull { token ->
                val clean = token.trim().lowercase(Locale.ROOT)
                if (clean.isBlank()) return@mapNotNull null
                extractConcepts(clean).firstOrNull { it !in FORMAT_ONLY_CONCEPTS } ?: clean
            }
            .distinct()
            .take(8)
        return parsed.ifEmpty { DEFAULT_SOFT_ANCHORS }
    }

    fun setSoftAnchors(rawText: String?) {
        val clean = rawText?.trim().orEmpty()
        preferences.edit().putString(PREF_SOFT_ANCHORS_KEY, clean.ifBlank { DEFAULT_SOFT_ANCHORS_TEXT }).apply()
        localPreferences.edit().putString(PREF_SOFT_ANCHORS_KEY, clean.ifBlank { DEFAULT_SOFT_ANCHORS_TEXT }).apply()
        synchronized(lock) {
            ensureFreshLoadedLocked()
            for (anchor in getSoftAnchors()) {
                if ((concepts[anchor] ?: 0.0) < 6.0) {
                    concepts[anchor] = 6.5
                }
                negConcepts.remove(anchor)
            }
            persistLocked()
        }
    }

    fun preferredNonJavMinMinutes(): Int {
        val pref = preferences.getString(PREF_MIN_NON_JAV_DUR_KEY, null)
            ?: localPreferences.getString(PREF_MIN_NON_JAV_DUR_KEY, null)
            ?: "auto"
        if (pref != "auto") {
            return pref.toIntOrNull()?.coerceIn(0, 120) ?: DEFAULT_NON_JAV_MIN_MINUTES
        }
        return synchronized(lock) {
            ensureFreshLoadedLocked()
            computeAutoNonJavMinMinutesLocked()
        }
    }

    fun setPreferredNonJavMinMinutesPref(value: String) {
        preferences.edit().putString(PREF_MIN_NON_JAV_DUR_KEY, value).apply()
        localPreferences.edit().putString(PREF_MIN_NON_JAV_DUR_KEY, value).apply()
    }

    private fun computeAutoNonJavMinMinutesLocked(): Int {
        if (nonJavDurCount <= 0) return DEFAULT_NON_JAV_MIN_MINUTES
        val avg = nonJavDurSum / nonJavDurCount.coerceAtLeast(1)
        return when {
            avg >= 26.0 -> 25
            avg >= 20.0 -> 20
            avg >= 14.0 -> 15
            else -> 0
        }
    }

    fun isJavSource(sourceId: String? = null): Boolean {
        val id = (sourceId ?: sourceKey).trim().lowercase(Locale.ROOT)
        return id in JAV_SOURCES
    }

    fun isShortFormSource(sourceId: String? = null): Boolean {
        val id = (sourceId ?: sourceKey).trim().lowercase(Locale.ROOT)
        return id in SHORT_FORM_SOURCES
    }

    fun isArabicSource(sourceId: String? = null): Boolean {
        val id = (sourceId ?: sourceKey).trim().lowercase(Locale.ROOT)
        return id in ARABIC_SOURCES
    }

    fun rerankPage(page: AnimesPage): AnimesPage {
        if (!isEnabled() || page.animes.size < 3 || !hasLearnedProfile()) return page
        return AnimesPage(
            rankCandidates(page.animes, excludeWatched = false, blendWithOriginalRank = true),
            page.hasNextPage,
        )
    }

    fun onSearchResult(page: Int, query: String, result: AnimesPage): AnimesPage {
        if (!isEnabled()) return result
        val clean = query.trim()
        if (clean.isBlank()) return rerankPage(result)
        if (page == 1 && !isSyntheticSearchQuery(clean)) {
            recordSearchOrFilter(query = clean)
        }
        return result
    }

    private fun isSyntheticSearchQuery(clean: String): Boolean {
        if (clean.length !in 2..50) return true
        if (clean.startsWith("[")) return true
        val lower = clean.lowercase(Locale.ROOT)
        if (lower.startsWith("label:") ||
            lower.startsWith("studio:") ||
            lower.startsWith("uploader:") ||
            lower.startsWith("duration:") ||
            lower.startsWith("views:") ||
            lower.startsWith("rating:") ||
            lower.startsWith("source:") ||
            lower.startsWith("سكس مترجم -") ||
            lower.startsWith("سكس مترجم-") ||
            lower in KNOWN_SOURCE_NAMES
        ) {
            return true
        }
        return false
    }

    /**
     * Records a video detail page open.
     * Crucially: even if [recordLibraryAnime] already ran 200ms earlier with a stub card,
     * this ALWAYS delta-absorbs the newly parsed tags, performers, studios, and duration!
     * It does NOT corrupt duration averages or permanently mark the item as played (so detail
     * bounces remain reversible and can teach soft negative feedback if never played).
     */
    fun recordDetails(sourceAnime: SAnime, parsedDetails: SAnime) {
        if (!isEnabled()) return
        val title = parsedDetails.title.ifBlank { sourceAnime.title }.takeIf(String::isNotBlank)
        val desc = parsedDetails.description?.ifBlank { null } ?: sourceAnime.description?.ifBlank { null }
        val dur = extractDurationMinutes(sourceAnime.title, parsedDetails.title, desc)
        val tagsList = splitMultiEntities(parsedDetails.genre)
        val perfList = splitMultiEntities(parsedDetails.artist)
        val studioList = splitMultiEntities(parsedDetails.author)
        val url = sourceAnime.url.ifBlank { parsedDetails.url }
        val effSource = resolveEffectiveSourceId(null, title, url)

        rememberMeta(url, title, desc, tagsList, perfList, studioList, emptyList(), dur, effSource)

        val urlKey = normalizeUrlKey(url)
        synchronized(lock) {
            ensureFreshLoadedLocked()
            ensureBaselineBootstrapLocked()
            sweepPendingBouncesLocked()
            applyDecayIfNeededLocked()

            val now = System.currentTimeMillis()
            val alreadyBrowsedRecently = urlKey != null &&
                recentBrowseAtMs[urlKey]?.let { now - it < BROWSE_DEDUP_WINDOW_MS } == true
            val alreadyEnriched = urlKey != null && urlKey in detailsEnrichedUrls
            val hasRichPayload = tagsList.isNotEmpty() || perfList.isNotEmpty() || studioList.isNotEmpty()

            if (alreadyBrowsedRecently && (!hasRichPayload || alreadyEnriched)) {
                return
            }

            if (urlKey != null) {
                if (recentBrowseAtMs.size > 350) recentBrowseAtMs.clear()
                recentBrowseAtMs[urlKey] = now
                if (hasRichPayload) {
                    if (detailsEnrichedUrls.size > 350) detailsEnrichedUrls.clear()
                    detailsEnrichedUrls.add(urlKey)
                }
            }

            val isDeltaEnrich = alreadyBrowsedRecently && hasRichPayload
            val signalWeight = if (isDeltaEnrich) WEIGHT_DETAIL_ENRICH else WEIGHT_DETAIL_OPEN

            absorbSignalsLocked(
                title = if (isDeltaEnrich) null else title,
                tagsList = tagsList,
                performersList = perfList,
                studiosList = studioList,
                categoriesList = emptyList(),
                weight = signalWeight,
                shortWeight = if (isDeltaEnrich) 0.5 else WEIGHT_DETAIL_SHORT,
                effectiveSourceId = effSource,
                recordConversionsAsBrowse = !isDeltaEnrich,
            )

            // Put a soft cooldown in recentlyShown (not permanent playedKeys!) so a detail bounce
            // hides the card for ~48h instead of forever, and track for lazy bounce detection.
            if (!isDeltaEnrich) {
                markShownCooldownLocked(url, title, bumpCount = 2)
                if (urlKey != null && !isKnownLibraryOrPlayedLocked(url, title)) {
                    val cands = extractConcepts(title, tagsList)
                    val normCombined = normalizeArabic((title.orEmpty() + " " + tagsList.joinToString(" ")).lowercase(Locale.ROOT))
                    val isRev = REVERSE_GANGBANG_REGEX.containsMatchIn(normCombined)
                    val isMmf = !isRev && ("mmf" in cands || MMF_PRIORITY_REGEX.containsMatchIn(normCombined))
                    val isHard = !isRev && ("gangbang" in cands || "dp" in cands || "foursome" in cands || "orgy" in cands)
                    val isFfm = isRev || (!isMmf && !isHard && FFM_PENALTY_REGEX.containsMatchIn(normCombined))
                    if (pendingBrowses.size > 120) pendingBrowses.clear()
                    pendingBrowses[urlKey] = PendingBrowse(
                        urlKey = urlKey,
                        openedAtMs = now,
                        concepts = cands.filter { it !in FORMAT_ONLY_CONCEPTS }.toSet(),
                        isFfmOnly = isFfm,
                        sourceId = effSource,
                    )
                }
                totalInteractions++
            }
            persistLocked()
            Log.i(
                TAG,
                "recordDetails[$effSource] delta=$isDeltaEnrich dur=${dur ?: -1}m tags=${tagsList.size} perf=${perfList.size} title='${title?.take(40)}' core=${topConceptsRanked(5)}",
            )
        }
    }

    /**
     * Records a saved Library entry (typically invoked from `getEpisodeList` during Library sync
     * or opening an item). Uses a dedicated high-trust `libraryKeys` set (1500 cap) so:
     * 1. Saved favorites get strong positive weight (+3.2) and train duration averages.
     * 2. Re-running Library Update never double-counts already-ingested favorites.
     * 3. Never blocks a concurrent `recordDetails` call from delta-absorbing full tags/stars/studios!
     */
    fun recordLibraryAnime(anime: SAnime) {
        if (!isEnabled() || anime.title.isBlank()) return
        val dur = extractDurationMinutes(anime.title, anime.description)
        val tagsList = splitMultiEntities(anime.genre)
        val perfList = splitMultiEntities(anime.artist)
        val studioList = splitMultiEntities(anime.author)
        val effSource = resolveEffectiveSourceId(null, anime.title, anime.url)
        rememberMeta(anime.url, anime.title, anime.description, tagsList, perfList, studioList, emptyList(), dur, effSource)

        synchronized(lock) {
            ensureFreshLoadedLocked()
            ensureBaselineBootstrapLocked()
            val keys = extractKnownKeys(anime.url, anime.title)
            val alreadyInLibrary = keys.any { it in libraryKeys }
            markLibraryLocked(anime.url, anime.title)

            if (alreadyInLibrary) {
                // Already learned from library; only persist if new alias keys were added.
                return
            }

            applyDecayIfNeededLocked()
            recordDurationLocked(dur, effSource, weight = 2)
            absorbSignalsLocked(
                title = anime.title,
                tagsList = tagsList,
                performersList = perfList,
                studiosList = studioList,
                categoriesList = emptyList(),
                weight = WEIGHT_LIBRARY,
                shortWeight = 1.0,
                effectiveSourceId = effSource,
                recordConversionsAsBrowse = false,
            )
            // Note: we deliberately do NOT set `detailsEnrichedUrls` here unless rich metadata exists,
            // so a concurrent `recordDetails` call can still delta-absorb full tags/performers/studios!
            val urlKey = normalizeUrlKey(anime.url)
            if (urlKey != null && (tagsList.isNotEmpty() || perfList.isNotEmpty() || studioList.isNotEmpty())) {
                detailsEnrichedUrls.add(urlKey)
            }
            totalInteractions++
            persistLocked()
            Log.i(TAG, "recordLibrary[$effSource] dur=${dur ?: -1}m title='${anime.title.take(40)}' core=${topConceptsRanked(5)}")
        }
    }

    /**
     * Associates a multi-episode / redirect episode URL with its parent anime URL so
     * [recordPlayByUrl] always recovers the full cached metadata even when URLs differ.
     */
    fun recordEpisodeAlias(episodeUrl: String?, animeUrl: String?) {
        val epKey = normalizeUrlKey(episodeUrl) ?: return
        val anKey = normalizeUrlKey(animeUrl) ?: return
        if (epKey == anKey) return
        if (episodeToAnimeKey.size > 400) episodeToAnimeKey.clear()
        episodeToAnimeKey[epKey] = anKey
    }

    fun recordPlayByUrl(url: String?, fallbackTitle: String? = null) {
        if (!isEnabled()) return
        val meta = lookupMeta(url)
        recordPlay(
            url = url,
            title = meta?.title ?: fallbackTitle,
            tagsList = meta?.tags.orEmpty(),
            performersList = meta?.performers.orEmpty(),
            studiosList = meta?.studios.orEmpty(),
            categoriesList = meta?.categories.orEmpty(),
            durationMinutes = meta?.durationMinutes ?: extractDurationMinutes(fallbackTitle),
            sourceOverride = meta?.sourceId,
        )
    }

    fun attachPreferences(screen: PreferenceScreen) {
        syncSeedFromPreferences()
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SMART_TASTE_KEY
            title = "Smart Taste v2 learning & re-rank (shared +18)"
            summary = "Dual-memory taste, concept combos, duration (25m+ non-JAV), JAV series, MMR diversity & implicit skip learning."
            setDefaultValue(true)
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_TASTE_INSIGHTS_KEY
            title = "Learned Taste Profile (Live Analytics)"
            dialogTitle = "Smart Taste v2 — Live Analytics"
            val insights = detailedInsightsText()
            dialogMessage = insights
            summary = summaryText()
            text = insights
            setOnPreferenceChangeListener { _, _ -> false }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_SOFT_ANCHORS_KEY
            title = "Priority soft-mandatory themes"
            dialogTitle = "Soft-mandatory themes (comma-separated)"
            dialogMessage = "Strongly boosted & queried when supported by the source, and relaxed automatically if a source has few results. Type 'off' to disable."
            val currentVal = preferences.getString(PREF_SOFT_ANCHORS_KEY, DEFAULT_SOFT_ANCHORS_TEXT) ?: DEFAULT_SOFT_ANCHORS_TEXT
            setDefaultValue(currentVal)
            text = currentVal
            summary = "Active: ${getSoftAnchors().joinToString(", ").ifBlank { "Off" }}"
            setOnPreferenceChangeListener { pref, newValue ->
                val v = newValue as? String
                setSoftAnchors(v)
                pref.summary = "Active: ${getSoftAnchors().joinToString(", ").ifBlank { "Off" }}"
                true
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_MIN_NON_JAV_DUR_KEY
            title = "Non-JAV preferred video duration"
            entries = arrayOf(
                "Auto (Learned — currently ${preferredNonJavMinMinutes()}m+)",
                "15+ min (soft)",
                "20+ min (soft)",
                "25+ min (soft)",
                "30+ min (soft)",
                "Off (any length)",
            )
            entryValues = arrayOf("auto", "15", "20", "25", "30", "0")
            val currentDur = preferences.getString(PREF_MIN_NON_JAV_DUR_KEY, "auto") ?: "auto"
            setDefaultValue(currentDur)
            value = currentDur
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                (newValue as? String)?.let(::setPreferredNonJavMinMinutesPref)
                true
            }
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_TASTE_SEED_KEY
            title = "Seed taste from favorite titles / categories"
            dialogTitle = "Paste favorite titles, categories, or stars"
            dialogMessage = "Separate by commas or new lines (e.g. mmf, gangbang, dp, foursome, slut, or full video titles). Syncs instantly across all +18 extensions."
            summary = summaryText()
            setOnPreferenceChangeListener { pref, newValue ->
                val text = newValue as? String
                applySeedText(text, force = true)
                pref.summary = summaryText()
                true
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_TASTE_RESET_KEY
            title = "Reset shared Smart Taste profile"
            summary = "Tap to clear all learned themes, combos, stars, negatives, and watched history."
            setDefaultValue(false)
            setOnPreferenceChangeListener { _, newValue ->
                if (newValue == true) {
                    reset()
                    localPreferences.edit().remove(PREF_TASTE_SEED_KEY).apply()
                }
                false
            }
        }.also(screen::addPreference)
    }

    private fun rememberMeta(
        url: String?,
        title: String?,
        description: String?,
        tagsList: List<String>,
        performersList: List<String>,
        studiosList: List<String>,
        categoriesList: List<String>,
        durationMinutes: Int?,
        sourceId: String? = null,
    ) {
        val key = normalizeUrlKey(url) ?: return
        synchronized(lock) {
            ensureMetaCacheLoadedLocked()
            val prev = recentMetaByUrl[key]
            val merged = CachedVideoMeta(
                title = title?.ifBlank { null } ?: prev?.title,
                description = description?.ifBlank { null } ?: prev?.description,
                tags = if (tagsList.isNotEmpty()) tagsList else prev?.tags.orEmpty(),
                performers = if (performersList.isNotEmpty()) performersList else prev?.performers.orEmpty(),
                studios = if (studiosList.isNotEmpty()) studiosList else prev?.studios.orEmpty(),
                categories = if (categoriesList.isNotEmpty()) categoriesList else prev?.categories.orEmpty(),
                durationMinutes = durationMinutes ?: prev?.durationMinutes,
                sourceId = sourceId?.takeIf { it != "default" && it != "smartforyou" } ?: prev?.sourceId,
            )
            recentMetaByUrl[key] = merged
            while (recentMetaByUrl.size > MAX_PERSISTED_META) {
                val oldest = recentMetaByUrl.entries.iterator().next().key
                recentMetaByUrl.remove(oldest)
            }
            persistMetaCacheLocked()
        }
    }

    private fun lookupMeta(url: String?): CachedVideoMeta? {
        val key = normalizeUrlKey(url) ?: return null
        return synchronized(lock) {
            ensureMetaCacheLoadedLocked()
            recentMetaByUrl[key]
                ?: episodeToAnimeKey[key]?.let { recentMetaByUrl[it] }
                ?: run {
                    // Fallback match by canonical ID (e.g. ph:viewkey or jav:code)
                    val targetIds = extractKnownKeys(url, null).filter { it.startsWith("ph:") || it.startsWith("jav:") || it.startsWith("wg:") }
                    if (targetIds.isEmpty()) {
                        null
                    } else {
                        recentMetaByUrl.entries.firstOrNull { (cachedKey, cachedMeta) ->
                            val cachedIds = extractKnownKeys(cachedKey, cachedMeta.title)
                            targetIds.any { it in cachedIds }
                        }?.value
                    }
                }
        }
    }

    fun hasLearnedProfile(): Boolean = synchronized(lock) {
        ensureFreshLoadedLocked()
        if (ensureBaselineBootstrapLocked()) persistLocked()
        concepts.isNotEmpty() || performers.isNotEmpty() || tags.isNotEmpty() || keywords.isNotEmpty() || categories.isNotEmpty()
    }

    fun snapshot(): ProfileSnapshot = synchronized(lock) {
        ensureFreshLoadedLocked()
        if (ensureBaselineBootstrapLocked()) persistLocked()
        val nonJavAvg = if (nonJavDurCount > 0) (nonJavDurSum / nonJavDurCount).roundToInt() else DEFAULT_NON_JAV_AVG_MINUTES
        val javAvg = if (javDurCount > 0) (javDurSum / javDurCount).roundToInt() else DEFAULT_JAV_AVG_MINUTES
        val knownUnionCount = (libraryKeys + playedKeys + watchedUrls).size
        ProfileSnapshot(
            topSources = topKeys(sourceUsage, 15),
            topConcepts = topConceptsRanked(14),
            topPerformers = topKeys(performers, 8),
            topTags = topKeys(tags, 10),
            topKeywords = topKeys(keywords, 12),
            topBigrams = topKeys(bigrams, 8),
            topStudios = topKeys(studios, 6),
            topCategories = topKeys(categories, 6),
            watchedCount = knownUnionCount,
            totalInteractions = totalInteractions,
            softAnchors = getSoftAnchors(),
            preferredNonJavMinMinutes = preferredNonJavMinMinutes(),
            nonJavAvgMinutes = nonJavAvg,
            javAvgMinutes = javAvg,
            topConceptPairs = topKeys(conceptPairs, 6),
            topJavPrefixes = topKeys(javPrefixes, 8),
            topNegativeConcepts = topKeys(negConcepts, 5),
            libraryCount = libraryKeys.size,
            playedCount = playedKeys.size,
        )
    }

    private fun topConceptsRanked(limit: Int): List<String> {
        val anchors = getSoftAnchors().toSet()
        val allKeys = LinkedHashSet<String>(concepts.keys.size + shortConcepts.keys.size)
        allKeys.addAll(concepts.keys)
        allKeys.addAll(shortConcepts.keys)
        return allKeys
            .filter { it !in FORMAT_ONLY_CONCEPTS }
            .sortedByDescending { k ->
                val eff = dualWeight(concepts[k] ?: 0.0, shortConcepts[k] ?: 0.0, K_CONCEPT_LT, K_CONCEPT_ST)
                val spec = CONCEPT_SPECIFICITY[k] ?: 1.0
                val anchorBoost = if (k in anchors) 1.30 else 1.0
                val conv = conceptConversionMultiplierLocked(k)
                eff * spec * anchorBoost * conv
            }
            .take(limit)
    }

    fun recordSourceUsage(sourceId: String, weight: Double = WEIGHT_BROWSE) {
        val clean = sourceId.trim().lowercase(Locale.ROOT)
        if (clean.isBlank() || clean == "default" || clean == "smartforyou") return
        synchronized(lock) {
            ensureFreshLoadedLocked()
            applyDecayIfNeededLocked()
            bump(sourceUsage, clean, weight, MAX_SOURCES)
            persistLocked()
        }
    }

    fun summaryText(): String {
        val snap = snapshot()
        if (snap.totalInteractions == 0 && snap.topConcepts.isEmpty() && snap.topKeywords.isEmpty() && snap.topTags.isEmpty()) {
            return "No taste learned yet. Open/play videos or tap here to enter core themes/titles."
        }
        val parts = buildList {
            if (snap.topConcepts.isNotEmpty()) add("Core: ${snap.topConcepts.take(5).joinToString(", ")}")
            if (snap.topConceptPairs.isNotEmpty()) add("Combos: ${snap.topConceptPairs.take(2).joinToString(", ") { it.replace('|', '+') }}")
            if (snap.preferredNonJavMinMinutes > 0) add("Non-JAV: ${snap.preferredNonJavMinMinutes}m+ (avg ${snap.nonJavAvgMinutes}m)")
            if (snap.topSources.isNotEmpty()) add("Sources: ${snap.topSources.take(4).joinToString(", ")}")
            add("Lib/Play: ${snap.libraryCount}/${snap.playedCount}")
        }
        return parts.joinToString(" | ")
    }

    fun detailedInsightsText(): String = synchronized(lock) {
        ensureFreshLoadedLocked()
        if (ensureBaselineBootstrapLocked()) persistLocked()
        val snap = snapshot()
        val lines = buildList {
            if (snap.topConcepts.isNotEmpty()) add("Core: ${snap.topConcepts.take(6).joinToString(", ")}")
            if (snap.topConceptPairs.isNotEmpty()) {
                add("Top Combos: ${snap.topConceptPairs.take(4).joinToString(", ") { it.replace('|', '+') }}")
            }
            val sessionMood = topKeys(shortConcepts, 4).filter { it !in FORMAT_ONLY_CONCEPTS }
            if (sessionMood.isNotEmpty()) add("Session Mood: ${sessionMood.joinToString(", ")}")
            if (snap.topPerformers.isNotEmpty()) add("Stars: ${snap.topPerformers.take(4).joinToString(", ")}")
            if (snap.topStudios.isNotEmpty()) add("Studios: ${snap.topStudios.take(4).joinToString(", ")}")
            if (snap.topJavPrefixes.isNotEmpty()) add("JAV Series: ${snap.topJavPrefixes.take(5).joinToString(", ") { it.uppercase(Locale.ROOT) }}")
            if (snap.topNegativeConcepts.isNotEmpty()) add("Demoted: ${snap.topNegativeConcepts.take(4).joinToString(", ")}")
            add("Duration: Non-JAV ${snap.preferredNonJavMinMinutes}m+ (avg ${snap.nonJavAvgMinutes}m) • JAV avg ${snap.javAvgMinutes}m")
            add("History: ${snap.libraryCount} library • ${snap.playedCount} played • ${recentlyShown.size} recent cooldown")
        }
        lines.joinToString("\n")
    }

    fun isWatched(url: String?, title: String? = null): Boolean {
        val keys = extractKnownKeys(url, title)
        if (keys.isEmpty()) return false
        return synchronized(lock) {
            ensureFreshLoadedLocked()
            keys.any { it in libraryKeys || it in playedKeys || it in watchedUrls }
        }
    }

    private fun isKnownLibraryOrPlayedLocked(url: String?, title: String?): Boolean {
        val keys = extractKnownKeys(url, title)
        return keys.any { it in libraryKeys || it in playedKeys || it in watchedUrls }
    }

    private fun markLibraryLocked(url: String?, title: String?) {
        for (k in extractKnownKeys(url, title)) {
            libraryKeys.remove(k)
            libraryKeys.add(k)
            while (libraryKeys.size > MAX_LIBRARY_KEYS) {
                libraryKeys.remove(libraryKeys.iterator().next())
            }
        }
    }

    private fun markPlayedLocked(url: String?, title: String?) {
        for (k in extractKnownKeys(url, title)) {
            playedKeys.remove(k)
            playedKeys.add(k)
            while (playedKeys.size > MAX_PLAYED_KEYS) {
                playedKeys.remove(playedKeys.iterator().next())
            }
            // Keep legacy set trimmed too for backwards compatibility with older extensions
            watchedUrls.remove(k)
            watchedUrls.add(k)
            while (watchedUrls.size > MAX_WATCHED_URLS) {
                watchedUrls.remove(watchedUrls.iterator().next())
            }
        }
    }

    private fun markShownCooldownLocked(url: String?, title: String?, bumpCount: Int = 1) {
        val nowHr = currentEpochHour()
        for (k in extractKnownKeys(url, title)) {
            val existing = recentlyShown[k]
            if (existing != null) {
                existing.count = (existing.count + bumpCount).coerceAtMost(8)
                existing.lastHour = nowHr
            } else {
                recentlyShown[k] = ShownEntry(count = bumpCount.coerceAtMost(8), lastHour = nowHr)
            }
        }
        pruneRecentlyShownLocked(nowHr)
    }

    private fun pruneRecentlyShownLocked(nowHr: Long) {
        val it = recentlyShown.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowHr - e.value.lastHour > SHOWN_TTL_HOURS) {
                it.remove()
            }
        }
        while (recentlyShown.size > MAX_RECENTLY_SHOWN) {
            recentlyShown.remove(recentlyShown.entries.iterator().next().key)
        }
    }

    /**
     * Records impressions for the top [topK] cards rendered on page 1 of a feed.
     * Drives freshness decay on pull-to-refresh AND micro-negative drift for non-anchor concepts
     * that keep getting shown without any click in the current session.
     */
    fun recordImpressions(items: List<SAnime>, topK: Int = 12) {
        if (!isEnabled() || items.isEmpty()) return
        val topSlice = items.take(topK)
        synchronized(lock) {
            ensureFreshLoadedLocked()
            val nowHr = currentEpochHour()
            val anchors = getSoftAnchors().toSet()
            val newlySkippedConcepts = HashSet<String>()
            for (item in topSlice) {
                markShownCooldownLocked(item.url, item.title, bumpCount = 1)
                val cands = extractConcepts(item.title, splitMultiEntities(item.genre))
                for (c in cands) {
                    if (c in FORMAT_ONLY_CONCEPTS || c in anchors || c in PROTECTED_CORE_CONCEPTS) continue
                    val cnt = (sessionSkippedConceptCounts[c] ?: 0) + 1
                    sessionSkippedConceptCounts[c] = cnt
                    if (cnt >= 4 && cnt % 3 == 1) {
                        newlySkippedConcepts += c
                    }
                }
            }
            for (c in newlySkippedConcepts) {
                if (conceptConversionRateLocked(c) < 0.30) {
                    bump(negConcepts, c, 0.22, MAX_NEG_CONCEPTS, maxCap = MAX_NEG_WEIGHT)
                }
            }
            pruneRecentlyShownLocked(nowHr)
            persistLocked()
        }
    }

    /**
     * Tags candidates retrieved by a specific bandit [armId] so subsequent plays reward that arm.
     */
    fun tagRetrievedItems(armId: String, items: List<SAnime>) {
        if (armId.isBlank() || items.isEmpty()) return
        if (urlToArmId.size > 400) urlToArmId.clear()
        for (item in items) {
            normalizeUrlKey(item.url)?.let { urlToArmId[it] = armId }
        }
    }

    /**
     * Legacy / direct browse hook (used by standalone extensions like PornHub/SexTB).
     * Applies lighter browse weight, supports delta enrichment, tracks bounce, and avoids
     * corrupting duration averages with unplayed detail bounces.
     */
    fun recordBrowse(
        url: String?,
        title: String?,
        tagsList: Collection<String> = emptyList(),
        performersList: Collection<String> = emptyList(),
        studiosList: Collection<String> = emptyList(),
        categoriesList: Collection<String> = emptyList(),
        durationMinutes: Int? = null,
        sourceOverride: String? = null,
    ) {
        val urlKey = normalizeUrlKey(url)
        val effDuration = durationMinutes ?: extractDurationMinutes(title)
        val effSource = resolveEffectiveSourceId(sourceOverride, title, url)
        rememberMeta(
            url = url,
            title = title,
            description = null,
            tagsList = tagsList.toList(),
            performersList = performersList.toList(),
            studiosList = studiosList.toList(),
            categoriesList = categoriesList.toList(),
            durationMinutes = effDuration,
            sourceId = effSource,
        )
        synchronized(lock) {
            ensureFreshLoadedLocked()
            ensureBaselineBootstrapLocked()
            sweepPendingBouncesLocked()
            val now = System.currentTimeMillis()
            val hasRich = tagsList.isNotEmpty() || performersList.isNotEmpty() || studiosList.isNotEmpty()
            val prev = urlKey?.let { recentBrowseAtMs[it] }
            val alreadyRecent = prev != null && now - prev < BROWSE_DEDUP_WINDOW_MS
            val alreadyEnriched = urlKey != null && urlKey in detailsEnrichedUrls

            if (alreadyRecent && (!hasRich || alreadyEnriched)) {
                return
            }
            if (urlKey != null) {
                if (recentBrowseAtMs.size > 350) recentBrowseAtMs.clear()
                recentBrowseAtMs[urlKey] = now
                if (hasRich) {
                    if (detailsEnrichedUrls.size > 350) detailsEnrichedUrls.clear()
                    detailsEnrichedUrls.add(urlKey)
                }
            }
            applyDecayIfNeededLocked()
            val isDelta = alreadyRecent && hasRich
            absorbSignalsLocked(
                title = if (isDelta) null else title,
                tagsList = tagsList,
                performersList = performersList,
                studiosList = studiosList,
                categoriesList = categoriesList,
                weight = if (isDelta) WEIGHT_DETAIL_ENRICH else WEIGHT_BROWSE,
                shortWeight = if (isDelta) 0.5 else WEIGHT_DETAIL_SHORT,
                effectiveSourceId = effSource,
                recordConversionsAsBrowse = !isDelta,
            )
            if (!isDelta) {
                markShownCooldownLocked(url, title, bumpCount = 2)
                if (urlKey != null && !isKnownLibraryOrPlayedLocked(url, title)) {
                    val cands = extractConcepts(title, tagsList)
                    val normCombined = normalizeArabic((title.orEmpty() + " " + tagsList.joinToString(" ")).lowercase(Locale.ROOT))
                    val isRev = REVERSE_GANGBANG_REGEX.containsMatchIn(normCombined)
                    val isMmf = !isRev && ("mmf" in cands || MMF_PRIORITY_REGEX.containsMatchIn(normCombined))
                    val isHard = !isRev && ("gangbang" in cands || "dp" in cands || "foursome" in cands || "orgy" in cands)
                    val isFfm = isRev || (!isMmf && !isHard && FFM_PENALTY_REGEX.containsMatchIn(normCombined))
                    if (pendingBrowses.size > 120) pendingBrowses.clear()
                    pendingBrowses[urlKey] = PendingBrowse(
                        urlKey = urlKey,
                        openedAtMs = now,
                        concepts = cands.filter { it !in FORMAT_ONLY_CONCEPTS }.toSet(),
                        isFfmOnly = isFfm,
                        sourceId = effSource,
                    )
                }
                totalInteractions++
            }
            persistLocked()
            Log.i(TAG, "recordBrowse[$effSource] delta=$isDelta dur=${effDuration ?: -1}m title='${title?.take(42)}' core=${topConceptsRanked(5)}")
        }
    }

    fun recordPlay(
        url: String?,
        title: String?,
        tagsList: Collection<String> = emptyList(),
        performersList: Collection<String> = emptyList(),
        studiosList: Collection<String> = emptyList(),
        categoriesList: Collection<String> = emptyList(),
        durationMinutes: Int? = null,
        sourceOverride: String? = null,
    ) {
        val urlKey = normalizeUrlKey(url)
        val cached = if (title.isNullOrBlank() || tagsList.isEmpty() || performersList.isEmpty() || durationMinutes == null) {
            lookupMeta(url)
        } else {
            null
        }
        val effTitle = title?.ifBlank { null } ?: cached?.title
        val effTags = if (tagsList.isNotEmpty()) tagsList else cached?.tags.orEmpty()
        val effPerf = if (performersList.isNotEmpty()) performersList else cached?.performers.orEmpty()
        val effStudios = if (studiosList.isNotEmpty()) studiosList else cached?.studios.orEmpty()
        val effCats = if (categoriesList.isNotEmpty()) categoriesList else cached?.categories.orEmpty()
        val effDuration = durationMinutes ?: cached?.durationMinutes ?: extractDurationMinutes(effTitle, cached?.description)
        val effSource = resolveEffectiveSourceId(sourceOverride ?: cached?.sourceId, effTitle, url)

        synchronized(lock) {
            ensureFreshLoadedLocked()
            ensureBaselineBootstrapLocked()
            sweepPendingBouncesLocked(excludeUrlKey = urlKey)
            applyDecayIfNeededLocked()

            if (urlKey != null) {
                pendingBrowses.remove(urlKey)
                urlToArmId.remove(urlKey)?.let { armId ->
                    val st = armStats.getOrPut(armId) { ArmStat(1.0, 0.0) }
                    st.rewards = (st.rewards + 1.0).coerceAtMost(MAX_WEIGHT)
                }
            }

            val isRepeatPlay = extractKnownKeys(url, effTitle).any { it in playedKeys }
            markPlayedLocked(url, effTitle)
            recordDurationLocked(effDuration, effSource, weight = 3)

            // Credit source & concept watch-conversion plays
            if (effSource.isNotBlank() && effSource != "default" && effSource != "smartforyou") {
                bump(sourcePlays, effSource, 1.0, MAX_SOURCES)
                if ((sourceBrowses[effSource] ?: 0.0) < (sourcePlays[effSource] ?: 0.0)) {
                    sourceBrowses[effSource] = sourcePlays[effSource] ?: 1.0
                }
            }

            val extractedForPlay = extractConcepts(effTitle, effTags + effCats)
            for (c in extractedForPlay) {
                if (c in FORMAT_ONLY_CONCEPTS) continue
                bump(conceptPlays, c, 1.0, MAX_CONCEPTS)
                if ((conceptBrowses[c] ?: 0.0) < (conceptPlays[c] ?: 0.0)) {
                    conceptBrowses[c] = conceptPlays[c] ?: 1.0
                }
                // Playing a concept heals any previous negative skip drift on it!
                negConcepts[c]?.let { neg ->
                    val reduced = neg * 0.45
                    if (reduced < MIN_WEIGHT_FLOOR) negConcepts.remove(c) else negConcepts[c] = reduced
                }
                sessionSkippedConceptCounts.remove(c)
            }

            val playWeight = if (isRepeatPlay) WEIGHT_PLAY + WEIGHT_REPEAT_PLAY_BONUS else WEIGHT_PLAY
            absorbSignalsLocked(
                title = effTitle,
                tagsList = effTags,
                performersList = effPerf,
                studiosList = effStudios,
                categoriesList = effCats,
                weight = playWeight,
                shortWeight = WEIGHT_PLAY_SHORT,
                effectiveSourceId = effSource,
                recordConversionsAsBrowse = false,
            )
            totalInteractions++
            persistLocked()
            Log.i(
                TAG,
                "recordPlay[$effSource] repeat=$isRepeatPlay dur=${effDuration ?: -1}m title='${effTitle?.take(42)}' core=${topConceptsRanked(5)} pairs=${topKeys(conceptPairs, 3)}",
            )
        }
    }

    private fun sweepPendingBouncesLocked(excludeUrlKey: String? = null) {
        if (pendingBrowses.isEmpty()) return
        val now = System.currentTimeMillis()
        val anchors = getSoftAnchors().toSet()
        val it = pendingBrowses.entries.iterator()
        while (it.hasNext()) {
            val (k, pb) = it.next()
            if (k == excludeUrlKey) continue
            if (now - pb.openedAtMs < BOUNCE_THRESHOLD_MS) continue
            it.remove()
            if (pb.isFfmOnly) {
                bump(negConcepts, "ffm", 1.2, MAX_NEG_CONCEPTS, maxCap = MAX_NEG_WEIGHT)
            }
            for (c in pb.concepts) {
                if (c in anchors || c in PROTECTED_CORE_CONCEPTS) continue
                if (conceptConversionRateLocked(c) < 0.35) {
                    bump(negConcepts, c, 0.55, MAX_NEG_CONCEPTS, maxCap = MAX_NEG_WEIGHT)
                }
            }
        }
    }

    fun recordSearchOrFilter(
        query: String? = null,
        tagsList: Collection<String> = emptyList(),
        performersList: Collection<String> = emptyList(),
        studiosList: Collection<String> = emptyList(),
        categoriesList: Collection<String> = emptyList(),
    ) {
        synchronized(lock) {
            ensureFreshLoadedLocked()
            ensureBaselineBootstrapLocked()
            applyDecayIfNeededLocked()
            val cleanQ = query?.trim().orEmpty()
            val titleSignal = if (cleanQ.isNotBlank() && !isSyntheticSearchQuery(cleanQ)) cleanQ else null
            if (titleSignal == null && tagsList.isEmpty() && performersList.isEmpty() && studiosList.isEmpty() && categoriesList.isEmpty()) {
                return
            }
            absorbSignalsLocked(
                title = titleSignal,
                tagsList = tagsList,
                performersList = performersList,
                studiosList = studiosList,
                categoriesList = categoriesList,
                weight = WEIGHT_FILTER,
                shortWeight = WEIGHT_SEARCH_SHORT,
                effectiveSourceId = sourceKey,
                recordConversionsAsBrowse = false,
            )
            totalInteractions++
            persistLocked()
        }
    }

    fun applySeedText(rawSeed: String?, force: Boolean = false) {
        val cleaned = rawSeed?.trim().orEmpty()
        synchronized(lock) {
            ensureFreshLoadedLocked()
            ensureBaselineBootstrapLocked()
            if (cleaned.isBlank() || (!force && cleaned == lastAppliedSeed)) return
            applyDecayIfNeededLocked()
            val lines = cleaned.split('\n', ';', ',')
                .map(String::trim)
                .filter { it.length >= 2 }
                .take(100)
            for (line in lines) {
                absorbSignalsLocked(
                    title = line,
                    tagsList = if (line.split(' ').size <= 3) listOf(line) else emptyList(),
                    performersList = emptyList(),
                    studiosList = emptyList(),
                    categoriesList = emptyList(),
                    weight = WEIGHT_SEED,
                    shortWeight = 2.0,
                    effectiveSourceId = sourceKey,
                    recordConversionsAsBrowse = false,
                )
            }
            lastAppliedSeed = cleaned
            totalInteractions += lines.size
            persistLocked()
            Log.i(TAG, "applySeedText[$sourceKey] lines=${lines.size} core=${topConceptsRanked(5)}")
        }
    }

    fun reset() {
        synchronized(lock) {
            sourceUsage.clear()
            concepts.clear()
            keywords.clear()
            bigrams.clear()
            tags.clear()
            performers.clear()
            studios.clear()
            categories.clear()
            watchedUrls.clear()
            sourceDurAvg.clear()
            shortConcepts.clear()
            shortPerformers.clear()
            shortStudios.clear()
            conceptPairs.clear()
            negConcepts.clear()
            javPrefixes.clear()
            formatPrefs.clear()
            sourceBrowses.clear()
            sourcePlays.clear()
            conceptBrowses.clear()
            conceptPlays.clear()
            recentlyShown.clear()
            armStats.clear()
            entityFamily.clear()
            libraryKeys.clear()
            playedKeys.clear()
            recentBrowseAtMs.clear()
            detailsEnrichedUrls.clear()
            recentMetaByUrl.clear()
            episodeToAnimeKey.clear()
            pendingBrowses.clear()
            urlToArmId.clear()
            sessionSkippedConceptCounts.clear()
            totalInteractions = 0
            lastAppliedSeed = ""
            schemaVersion = CURRENT_SCHEMA_VERSION
            bootVersion = CURRENT_BOOT_VERSION
            nonJavDurSum = DEFAULT_NON_JAV_AVG_MINUTES * 3.0
            nonJavDurCount = 3
            javDurSum = DEFAULT_JAV_AVG_MINUTES * 2.0
            javDurCount = 2
            lastDecayDay = currentEpochDay()
            lastDecayHour = currentEpochHour()
            val newVer = preferences.getLong(VERSION_KEY, 0L) + 1L
            loadedVersion = newVer
            preferences.edit()
                .remove(storageKey)
                .remove(metaStorageKey)
                .putLong(VERSION_KEY, newVer)
                .apply()
            localPreferences.edit().remove(localCategoryStorageKey).apply()
        }
    }

    private fun ensureBaselineBootstrapLocked(): Boolean {
        if (bootVersion >= CURRENT_BOOT_VERSION) return false
        bootVersion = CURRENT_BOOT_VERSION
        val priors = linkedMapOf(
            "mmf" to 11.0,
            "gangbang" to 9.5,
            "foursome" to 9.0,
            "threesome" to 8.5,
            "dp" to 8.5,
            "slut" to 6.5,
        )
        for ((concept, minWeight) in priors) {
            if ((concepts[concept] ?: 0.0) < minWeight) {
                concepts[concept] = minWeight
            }
        }
        val pairPriors = linkedMapOf(
            canonicalPair("mmf", "dp") to 5.0,
            canonicalPair("mmf", "gangbang") to 5.0,
            canonicalPair("dp", "gangbang") to 4.5,
            canonicalPair("foursome", "mmf") to 4.0,
        )
        for ((pair, minW) in pairPriors) {
            if ((conceptPairs[pair] ?: 0.0) < minW) {
                conceptPairs[pair] = minW
            }
        }
        if (nonJavDurCount < 3) {
            nonJavDurSum += DEFAULT_NON_JAV_AVG_MINUTES * (3 - nonJavDurCount)
            nonJavDurCount = 3
        }
        return true
    }

    private fun recordDurationLocked(durationMinutes: Int?, srcId: String, weight: Int) {
        if (durationMinutes == null || durationMinutes !in 1..360) return
        val cleanSrc = srcId.trim().lowercase(Locale.ROOT)
        if (cleanSrc.isNotBlank() && cleanSrc != "default" && cleanSrc != "smartforyou") {
            val prev = sourceDurAvg[cleanSrc]
            sourceDurAvg[cleanSrc] = if (prev == null) {
                durationMinutes.toDouble()
            } else {
                prev * 0.78 + durationMinutes * 0.22
            }
        }
        when {
            cleanSrc in JAV_SOURCES -> {
                if (javDurCount > 40) {
                    javDurSum *= 0.6
                    javDurCount = (javDurCount * 0.6).roundToInt().coerceAtLeast(1)
                }
                javDurSum += durationMinutes * weight
                javDurCount += weight
            }

            cleanSrc in SHORT_FORM_SOURCES -> Unit

            else -> {
                if (nonJavDurCount > 50) {
                    nonJavDurSum *= 0.6
                    nonJavDurCount = (nonJavDurCount * 0.6).roundToInt().coerceAtLeast(1)
                }
                nonJavDurSum += durationMinutes * weight
                nonJavDurCount += weight
            }
        }
    }

    // ========================== Scoring Model v2 ==========================

    fun scoreCandidate(
        title: String,
        url: String,
        extraTags: Collection<String> = emptyList(),
        extraPerformers: Collection<String> = emptyList(),
        durationMinutes: Int? = null,
        sourceHint: String? = null,
        overrideCompositionPenalty: Boolean = false,
        includeFreshness: Boolean = true,
    ): Double = explainCandidate(
        title = title,
        url = url,
        extraTags = extraTags,
        extraPerformers = extraPerformers,
        durationMinutes = durationMinutes,
        sourceHint = sourceHint,
        overrideCompositionPenalty = overrideCompositionPenalty,
        includeFreshness = includeFreshness,
    ).total

    fun explainCandidate(
        title: String,
        url: String,
        extraTags: Collection<String> = emptyList(),
        extraPerformers: Collection<String> = emptyList(),
        durationMinutes: Int? = null,
        sourceHint: String? = null,
        overrideCompositionPenalty: Boolean = false,
        includeFreshness: Boolean = true,
    ): ScoreBreakdown = synchronized(lock) {
        ensureFreshLoadedLocked()
        val knownKeys = extractKnownKeys(url, title)
        if (knownKeys.any { it in libraryKeys || it in playedKeys || it in watchedUrls }) {
            return@synchronized ScoreBreakdown(
                total = -1_000.0,
                conceptPart = 0.0,
                pairPart = 0.0,
                compositionPart = 0.0,
                negativePart = 0.0,
                entityPart = 0.0,
                durationPart = 0.0,
                sourcePart = 0.0,
                freshnessPart = 0.0,
                matchedConcepts = emptyList(),
                matchedPairs = emptyList(),
                matchedEntities = listOf("watched"),
            )
        }

        val parsed = parseTitleMetadata(title)
        val normalizedExtraTags = extraTags.map { normalizeArabic(it.lowercase(Locale.ROOT)) }
        val combinedNorm = buildString {
            append(parsed.normalizedText).append(' ')
            for (t in normalizedExtraTags) {
                if (t.isNotBlank()) append(t).append(' ')
            }
        }
        val candidateConcepts = extractConcepts(parsed.cleanText, extraTags)
        val anchors = getSoftAnchors().toSet()
        val effSource = resolveEffectiveSourceId(sourceHint, title, url)

        val isReverseGangbang = REVERSE_GANGBANG_REGEX.containsMatchIn(combinedNorm)
        val isMmf = !isReverseGangbang && ("mmf" in candidateConcepts || MMF_PRIORITY_REGEX.containsMatchIn(combinedNorm))
        val isHardGroup = !isReverseGangbang && (
            "gangbang" in candidateConcepts || "dp" in candidateConcepts ||
                "foursome" in candidateConcepts || "orgy" in candidateConcepts
            )
        val isFfmOnly = isReverseGangbang || (!isMmf && !isHardGroup && FFM_PENALTY_REGEX.containsMatchIn(combinedNorm))

        // 1. Top-4 Diminishing Concept Affinity (kills keyword-stuffed clickbait!)
        val conceptScores = ArrayList<Pair<String, Double>>()
        var matchedAnchorCount = 0
        for (concept in candidateConcepts) {
            if (concept in FORMAT_ONLY_CONCEPTS) continue
            if (isFfmOnly && !overrideCompositionPenalty && concept == "threesome") continue
            val effW = dualWeight(concepts[concept] ?: 0.0, shortConcepts[concept] ?: 0.0, K_CONCEPT_LT, K_CONCEPT_ST)
            val spec = CONCEPT_SPECIFICITY[concept] ?: 1.0
            val convMult = conceptConversionMultiplierLocked(concept)
            if (effW > 0.0) {
                conceptScores += concept to (effW * 5.2 * spec * convMult)
            }
            if (concept in anchors) {
                matchedAnchorCount++
            }
        }
        conceptScores.sortByDescending { it.second }
        var conceptPart = 0.0
        val matchedConceptsOut = ArrayList<String>(4)
        for (i in 0 until min(conceptScores.size, CONCEPT_DIMINISH_WEIGHTS.size)) {
            conceptPart += conceptScores[i].second * CONCEPT_DIMINISH_WEIGHTS[i]
            matchedConceptsOut += conceptScores[i].first
        }

        // 2. Learned Concept Pair Synergy (e.g. mmf+dp, gangbang+creampie, anal+stepfamily)
        val nonFormatList = candidateConcepts.filter { it !in FORMAT_ONLY_CONCEPTS }.take(6)
        val pairScores = ArrayList<Pair<String, Double>>()
        for (i in 0 until nonFormatList.size) {
            for (j in i + 1 until nonFormatList.size) {
                val pKey = canonicalPair(nonFormatList[i], nonFormatList[j])
                val pw = conceptPairs[pKey] ?: continue
                val shrunk = shrunkLog(pw, K_PAIR)
                if (shrunk > 0.0) pairScores += pKey to (shrunk * 3.0)
            }
        }
        pairScores.sortByDescending { it.second }
        var pairPart = 0.0
        val matchedPairsOut = ArrayList<String>(3)
        for (i in 0 until min(pairScores.size, 3)) {
            pairPart += pairScores[i].second
            matchedPairsOut += pairScores[i].first.replace('|', '+')
        }
        pairPart = min(12.0, pairPart)

        // 3. Adaptive Soft-Anchors & Composition Rules (MMF > HardGroup > Threesome >> FFM)
        var compositionPart = 0.0
        if (!overrideCompositionPenalty && anchors.isNotEmpty()) {
            compositionPart += when {
                matchedAnchorCount >= 2 -> 8.0
                matchedAnchorCount == 1 -> 3.5
                else -> 0.0
            }
            if (isMmf) {
                compositionPart += 12.5
            }
            if (!isFfmOnly) {
                when {
                    isHardGroup -> compositionPart += 8.0
                    "threesome" in candidateConcepts -> compositionPart += 5.5
                }
            } else {
                val negFfm = shrunkLog(negConcepts["ffm"] ?: 0.0, 2.0)
                compositionPart -= (11.5 + 2.5 * negFfm)
            }
        }

        // 4. Learned Negative Affinity (from repeated skips & detail bounces)
        var negativePart = 0.0
        if (!overrideCompositionPenalty) {
            for (c in candidateConcepts) {
                if (c in FORMAT_ONLY_CONCEPTS || c in anchors) continue
                val nw = negConcepts[c] ?: continue
                negativePart -= shrunkLog(nw, 2.0) * 3.2
            }
            negativePart = max(-14.0, negativePart)
        }

        // 5. Word-Bounded Entity, JAV Series Prefix, Studio & Format Affinity
        var entityPart = 0.0
        val matchedEntitiesOut = ArrayList<String>(4)

        // 5a. Performers (top 2, capped +18.0)
        val perfMatches = ArrayList<Pair<String, Double>>()
        val seenPerf = HashSet<String>()
        for (p in extraPerformers) {
            val norm = normalizeEntity(p) ?: continue
            if (seenPerf.add(norm)) {
                val eff = dualWeight(performers[norm] ?: 0.0, shortPerformers[norm] ?: 0.0, K_ENTITY_LT, K_ENTITY_ST)
                if (eff > 0.0) perfMatches += norm to (eff * 4.5)
            }
        }
        for ((name, ltW) in performers) {
            if (name.length >= 4 && name !in seenPerf && containsWholePhrase(parsed.paddedNormalized, name)) {
                seenPerf.add(name)
                val eff = dualWeight(ltW, shortPerformers[name] ?: 0.0, K_ENTITY_LT, K_ENTITY_ST)
                if (eff > 0.0) perfMatches += name to (eff * 4.2)
            }
        }
        perfMatches.sortByDescending { it.second }
        var perfTotal = 0.0
        for (i in 0 until min(perfMatches.size, 2)) {
            perfTotal += perfMatches[i].second
            matchedEntitiesOut += "star:${perfMatches[i].first}"
        }
        entityPart += min(18.0, perfTotal)

        // 5b. JAV Series Prefix (e.g. CEMD, DLDSS, SONE, AVSA, JUQ — capped +12.0)
        parsed.javPrefix?.let { jp ->
            val jw = javPrefixes[jp]
            if (jw != null && jw > 0.0) {
                val boost = min(12.0, shrunkLog(jw, 2.0) * 4.2)
                entityPart += boost
                matchedEntitiesOut += "jav:${jp.uppercase(Locale.ROOT)}"
            }
        }

        // 5c. JAV Format preference tie-breaker (-RM / LTX / English Sub, subtle +2.5 cap)
        if (effSource in JAV_SOURCES && parsed.formatFlags.isNotEmpty()) {
            var fmtBoost = 0.0
            for (flag in parsed.formatFlags) {
                formatPrefs[flag]?.let { fmtBoost += shrunkLog(it, 2.5) * 1.1 }
            }
            entityPart += min(2.5, fmtBoost)
        }

        // 5d. Real Studios / Channels (word-bounded or bracket-extracted, top 1, capped +8.0)
        var bestStudio = 0.0
        var bestStudioName: String? = null
        for (st in parsed.extractedStudios) {
            val eff = dualWeight(studios[st] ?: 0.0, shortStudios[st] ?: 0.0, K_ENTITY_LT, K_ENTITY_ST)
            val s = eff * 2.6
            if (s > bestStudio) {
                bestStudio = s
                bestStudioName = st
            }
        }
        for ((st, ltW) in studios) {
            if (st.length >= 3 && st !in KNOWN_SOURCE_NAMES && containsWholePhrase(parsed.paddedNormalized, st)) {
                val eff = dualWeight(ltW, shortStudios[st] ?: 0.0, K_ENTITY_LT, K_ENTITY_ST)
                val s = eff * 2.4
                if (s > bestStudio) {
                    bestStudio = s
                    bestStudioName = st
                }
            }
        }
        if (bestStudio > 0.0) {
            entityPart += min(8.0, bestStudio)
            bestStudioName?.let { matchedEntitiesOut += "studio:$it" }
        }

        // 5e. Secondary Tags / Bigrams / Keywords (word-bounded, combined cap +8.0)
        var tagScore = 0.0
        val seenTags = HashSet<String>()
        for (t in extraTags) {
            val norm = normalizeEntity(t) ?: continue
            if (norm !in candidateConcepts && seenTags.add(norm)) {
                tags[norm]?.let { tagScore += shrunkLog(it, 3.0) * 1.6 }
            }
        }
        for ((tag, w) in tags) {
            if (tag.length >= 3 && tag !in candidateConcepts && tag !in seenTags && containsWholePhrase(parsed.paddedNormalized, tag)) {
                tagScore += shrunkLog(w, 3.0) * 1.4
            }
        }
        var bgScore = 0.0
        for (bg in parsed.bigrams) {
            bigrams[bg]?.let { bgScore += shrunkLog(it, 3.0) * 1.0 }
        }
        var kwScore = 0.0
        for (tok in parsed.tokenSet) {
            if (tok !in candidateConcepts) {
                keywords[tok]?.let { kwScore += shrunkLog(it, 4.0) * 0.5 }
            }
        }
        entityPart += min(4.0, tagScore) + min(2.5, bgScore) + min(2.0, kwScore)

        // 6. Continuous Asymmetric Duration Utility + Missing-Duration Source Prior
        val effDur = durationMinutes ?: extractDurationMinutes(title)
        val durationPart = computeDurationUtilityLocked(effDur, effSource)

        // 7. Source Conversion Affinity (subtle [-1.15, +2.35] tie-breaker)
        val sourcePart = if (effSource.isNotBlank() && effSource != "default" && effSource != "smartforyou") {
            val conv = sourceConversionRateLocked(effSource)
            3.5 * (conv - 0.33)
        } else {
            0.0
        }

        // 8. Freshness / Exposure Fatigue Penalty (persisted across pull-to-refresh!)
        var freshnessPart = 0.0
        if (includeFreshness) {
            val nowHr = currentEpochHour()
            var worstPenalty = 0.0
            for (k in knownKeys) {
                val entry = recentlyShown[k] ?: continue
                val ageHr = (nowHr - entry.lastHour).coerceAtLeast(0L)
                if (ageHr < SHOWN_TTL_HOURS) {
                    val pen = min(18.0, 4.5 * entry.count * 0.96.pow(ageHr.toDouble()))
                    if (pen > worstPenalty) worstPenalty = pen
                }
            }
            freshnessPart = -worstPenalty
        }

        val total = conceptPart + pairPart + compositionPart + negativePart + entityPart + durationPart + sourcePart + freshnessPart
        ScoreBreakdown(
            total = total,
            conceptPart = conceptPart,
            pairPart = pairPart,
            compositionPart = compositionPart,
            negativePart = negativePart,
            entityPart = entityPart,
            durationPart = durationPart,
            sourcePart = sourcePart,
            freshnessPart = freshnessPart,
            matchedConcepts = matchedConceptsOut,
            matchedPairs = matchedPairsOut,
            matchedEntities = matchedEntitiesOut,
        )
    }

    private fun computeDurationUtilityLocked(effDur: Int?, effSource: String): Double {
        return when {
            effSource in SHORT_FORM_SOURCES -> when {
                effDur == null -> 0.0
                effDur >= 5 -> 1.5
                effDur < 1 -> -1.5
                else -> 0.0
            }

            effSource in JAV_SOURCES -> when {
                effDur == null -> 1.0

                // Full-length JAV default when card omits runtime
                effDur >= 60 -> 2.0

                effDur >= 30 -> 0.5

                effDur >= 15 -> -2.0

                else -> -8.0 // Short JAV trailers/samples
            }

            else -> {
                val targetMin = preferredNonJavMinMinutes()
                if (targetMin < 15) return 0.0
                val nonJavMean = if (nonJavDurCount > 0) nonJavDurSum / nonJavDurCount else DEFAULT_NON_JAV_AVG_MINUTES.toDouble()
                val sweetSpot = max(targetMin + 8.0, nonJavMean)
                if (effDur != null && effDur > 0) {
                    nonJavDurationCurve(effDur.toDouble(), targetMin.toDouble(), sweetSpot)
                } else {
                    // Missing-duration source prior (e.g. XMoviesForYou = 38m scenes!)
                    val expected = sourceDurAvg[effSource] ?: DEFAULT_SOURCE_DUR_PRIOR[effSource] ?: 16.0
                    0.45 * nonJavDurationCurve(expected, targetMin.toDouble(), sweetSpot)
                }
            }
        }
    }

    private fun nonJavDurationCurve(d: Double, targetMin: Double, sweetSpot: Double): Double = if (d >= targetMin) {
        val delta = (d - sweetSpot) / 95.0
        max(6.5, 10.5 * exp(-(delta * delta)))
    } else {
        val ratio = ((targetMin - d) / targetMin.coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
        10.5 - 42.0 * ratio.pow(1.4)
    }

    /**
     * Logs a concise diagnostic breakdown of the top-5 ranked and bottom-3 demoted candidates
     * under `SmartTaste` logcat so ADB logs immediately show *why* every card ranked where it did.
     */
    fun logRankingExplanation(
        logTag: String,
        items: List<SAnime>,
        sourceResolver: (SAnime) -> String? = { null },
    ) {
        if (items.isEmpty()) return
        val top5 = items.take(5)
        val bottom3 = if (items.size > 8) items.takeLast(3) else emptyList()
        top5.forEachIndexed { i, anime ->
            val b = explainCandidate(
                title = anime.title,
                url = anime.url,
                extraTags = splitMultiEntities(anime.genre),
                extraPerformers = splitMultiEntities(anime.artist),
                sourceHint = sourceResolver(anime),
            )
            Log.i(
                TAG,
                "[$logTag] TOP#${i + 1} total=${fmt1(b.total)} (cn=${fmt1(b.conceptPart)} pair=${fmt1(b.pairPart)} comp=${fmt1(b.compositionPart)} dur=${fmt1(b.durationPart)} ent=${fmt1(b.entityPart)} neg=${fmt1(b.negativePart)} fresh=${fmt1(b.freshnessPart)}) c=${b.matchedConcepts} p=${b.matchedPairs} title='${anime.title.take(44)}'",
            )
        }
        bottom3.forEachIndexed { i, anime ->
            val b = explainCandidate(
                title = anime.title,
                url = anime.url,
                extraTags = splitMultiEntities(anime.genre),
                extraPerformers = splitMultiEntities(anime.artist),
                sourceHint = sourceResolver(anime),
            )
            Log.i(
                TAG,
                "[$logTag] BOT#${i + 1} total=${fmt1(b.total)} (comp=${fmt1(b.compositionPart)} dur=${fmt1(b.durationPart)} neg=${fmt1(b.negativePart)} fresh=${fmt1(b.freshnessPart)}) title='${anime.title.take(44)}'",
            )
        }
    }

    // ==================== Near-Dedup & MMR Diversity ======================

    /**
     * Collapses cross-source near-duplicates (e.g., identical scene uploaded on PornHub + XVideos +
     * XNXX or SexTB + SupJav + Jable), keeping the highest-scoring copy.
     */
    fun collapseNearDuplicates(
        items: List<SAnime>,
        sourceResolver: (SAnime) -> String? = { null },
        precomputedScores: Map<SAnime, Double>? = null,
    ): List<SAnime> {
        if (items.size < 2) return items
        data class CandSig(
            val anime: SAnime,
            val score: Double,
            val sourceId: String,
            val canonicalIds: Set<String>,
            val tokens: Set<String>,
            val dur: Int?,
        )
        val sigs = items.map { anime ->
            val src = sourceResolver(anime) ?: resolveEffectiveSourceId(null, anime.title, anime.url)
            val s = precomputedScores?.get(anime) ?: scoreCandidate(
                title = anime.title,
                url = anime.url,
                extraTags = splitMultiEntities(anime.genre),
                extraPerformers = splitMultiEntities(anime.artist),
                sourceHint = src,
            )
            val parsed = parseTitleMetadata(anime.title)
            CandSig(
                anime = anime,
                score = s,
                sourceId = src,
                canonicalIds = extractKnownKeys(anime.url, anime.title).toSet(),
                tokens = parsed.tokenSet,
                dur = extractDurationMinutes(anime.title),
            )
        }.sortedByDescending { it.score }

        val kept = ArrayList<CandSig>(sigs.size)
        val seenIds = HashSet<String>(sigs.size * 2)
        for (cand in sigs) {
            if (cand.canonicalIds.any { it in seenIds }) continue
            var isNearDup = false
            if (cand.tokens.size >= 3) {
                for (prev in kept) {
                    if (prev.sourceId == cand.sourceId) continue
                    if (prev.tokens.size < 3) continue
                    if (prev.dur != null && cand.dur != null && abs(prev.dur - cand.dur) > 3) continue
                    if (jaccard(cand.tokens, prev.tokens) >= 0.68) {
                        isNearDup = true
                        break
                    }
                }
            }
            if (!isNearDup) {
                kept += cand
                seenIds.addAll(cand.canonicalIds)
            }
        }
        return kept.map { it.anime }
    }

    /**
     * Re-ranks candidates by taste + duration + anchor score with lightweight MMR diversity.
     */
    fun rankCandidates(
        items: List<SAnime>,
        excludeWatched: Boolean = false,
        blendWithOriginalRank: Boolean = false,
    ): List<SAnime> = rankCandidatesDiversified(
        items = items,
        excludeWatched = excludeWatched,
        blendWithOriginalRank = blendWithOriginalRank,
        lambda = 0.80,
    )

    /**
     * Greedy Maximal Marginal Relevance (MMR) diversity re-ranker across source, concept set,
     * performer, and JAV series prefix, with cross-source near-duplicate collapse and a strict
     * negative-score guardrail so weak off-topic items never leapfrog strong matches!
     */
    fun rankCandidatesDiversified(
        items: List<SAnime>,
        excludeWatched: Boolean = false,
        blendWithOriginalRank: Boolean = false,
        lambda: Double = 0.72,
        sourceResolver: (SAnime) -> String? = { null },
        customScores: Map<SAnime, Double>? = null,
    ): List<SAnime> {
        if (items.isEmpty()) return items
        val filtered = if (excludeWatched) {
            items.filterNot { isWatched(it.url, it.title) }
        } else {
            items
        }
        if (filtered.size <= 1) return filtered
        if (customScores == null && !hasLearnedProfile()) return filtered

        val totalCount = filtered.size.coerceAtLeast(1)
        val rawScoreMap = HashMap<SAnime, Double>(filtered.size)
        filtered.forEachIndexed { idx, anime ->
            val src = sourceResolver(anime) ?: resolveEffectiveSourceId(null, anime.title, anime.url)
            val base = customScores?.get(anime) ?: scoreCandidate(
                title = anime.title,
                url = anime.url,
                extraTags = splitMultiEntities(anime.genre),
                extraPerformers = splitMultiEntities(anime.artist),
                sourceHint = src,
            )
            val blended = if (blendWithOriginalRank && base > -500.0) {
                base + (totalCount - idx).toDouble() / totalCount * 1.8
            } else {
                base
            }
            rawScoreMap[anime] = blended
        }

        val deduped = collapseNearDuplicates(filtered, sourceResolver, rawScoreMap)
        if (deduped.size <= 2) return deduped

        data class MmrItem(
            val anime: SAnime,
            val rawScore: Double,
            val normScore: Double,
            val sourceId: String,
            val concepts: Set<String>,
            val entityKey: String?,
        )

        val positiveScores = deduped.mapNotNull { rawScoreMap[it]?.takeIf { s -> s >= 0.0 } }
        val minPos = positiveScores.minOrNull() ?: 0.0
        val maxPos = positiveScores.maxOrNull() ?: 1.0
        val span = (maxPos - minPos).coerceAtLeast(1e-6)

        val pool = deduped.map { anime ->
            val raw = rawScoreMap[anime] ?: 0.0
            val norm = if (raw >= 0.0) {
                (raw - minPos) / span
            } else {
                -0.5 + (raw / 50.0).coerceAtLeast(-2.0)
            }
            val src = sourceResolver(anime) ?: resolveEffectiveSourceId(null, anime.title, anime.url)
            val parsed = parseTitleMetadata(anime.title)
            val cands = extractConcepts(parsed.cleanText, splitMultiEntities(anime.genre))
                .filter { it !in FORMAT_ONLY_CONCEPTS }
                .toSet()
            val perfKey = splitMultiEntities(anime.artist).firstOrNull()?.let(::normalizeEntity)
                ?: parsed.javPrefix?.let { "jp:$it" }
            MmrItem(anime, raw, norm, src, cands, perfKey)
        }.toMutableList()

        // Greedy MMR over top 80 candidates (tail appended sorted by rawScore)
        val mmrCap = min(pool.size, 80)
        val selected = ArrayList<MmrItem>(pool.size)
        val sourceCounts = HashMap<String, Int>()
        val windowDecay = doubleArrayOf(1.0, 0.72, 0.52, 0.37, 0.27, 0.19)

        while (selected.size < mmrCap && pool.isNotEmpty()) {
            val t = selected.size
            val distinctHealthySources = pool.asSequence().filter { it.rawScore >= 0.0 }.map { it.sourceId }.distinct().count()
            var bestIdx = 0
            var bestVal = Double.NEGATIVE_INFINITY

            for (i in pool.indices) {
                val cand = pool[i]
                var maxSim = 0.0
                var sumSim = 0.0
                val lookback = min(t, windowDecay.size)
                for (d in 0 until lookback) {
                    val prev = selected[t - 1 - d]
                    var sim = 0.0
                    if (cand.sourceId == prev.sourceId) {
                        sim += 0.55
                        if (d == 0 && distinctHealthySources >= 2) sim += 0.35
                    }
                    if (cand.concepts.isNotEmpty() && prev.concepts.isNotEmpty()) {
                        sim += 0.25 * jaccard(cand.concepts, prev.concepts)
                    }
                    if (cand.entityKey != null && cand.entityKey == prev.entityKey) {
                        sim += 0.45
                    }
                    val weighted = windowDecay[d] * sim
                    if (weighted > maxSim) maxSim = weighted
                    sumSim += weighted
                }
                var redundancy = min(1.4, maxSim + 0.25 * sumSim)
                val srcCnt = sourceCounts[cand.sourceId] ?: 0
                if (t >= 3 && distinctHealthySources >= 2 && srcCnt > ceil(t * 0.42).toInt()) {
                    redundancy += 0.30
                }
                val mmr = lambda * cand.normScore - (1.0 - lambda) * redundancy
                if (mmr > bestVal) {
                    bestVal = mmr
                    bestIdx = i
                }
            }
            val chosen = pool.removeAt(bestIdx)
            selected += chosen
            sourceCounts[chosen.sourceId] = (sourceCounts[chosen.sourceId] ?: 0) + 1
        }
        if (pool.isNotEmpty()) {
            pool.sortByDescending { it.rawScore }
            selected.addAll(pool)
        }
        return selected.map { it.anime }
    }

    // ================ Bandit Retrieval & Source Exploration ================

    /**
     * Selects active sources using conversion-weighted affinity for the top `limit - 1` slots
     * plus 1 UCB1 exploration slot (when `limit >= 4`) so sources #6-#15 aren't permanently starved.
     */
    fun selectSourcesWithExploration(
        allowedIds: List<String>,
        limit: Int,
        aliases: Map<String, String> = emptyMap(),
    ): List<String> = synchronized(lock) {
        ensureFreshLoadedLocked()
        if (allowedIds.size <= limit) return@synchronized allowedIds
        val canonicalAllowed = allowedIds.distinct()

        // Aggregate usage across aliases (e.g. supjav2 -> supjav, sexmahali -> sexalarab)
        val mergedUsage = HashMap<String, Double>()
        for ((rawId, w) in sourceUsage) {
            val mapped = aliases[rawId] ?: rawId
            mergedUsage[mapped] = (mergedUsage[mapped] ?: 0.0) + w
        }
        val totalBrowses = sourceBrowses.values.sum().coerceAtLeast(1.0)

        val exploitRank = canonicalAllowed.sortedByDescending { id ->
            val u = mergedUsage[id] ?: 0.0
            val conv = sourceConversionRateLocked(id)
            logWeight(u) * (0.55 + conv)
        }

        if (limit < 4 || exploitRank.size <= limit) {
            return@synchronized exploitRank.take(limit)
        }

        val exploitSlots = exploitRank.take(limit - 1).toMutableList()
        val remaining = canonicalAllowed.filter { it !in exploitSlots }
        val hourBucket = currentEpochHour() / 2L

        val exploreCandidate = remaining.maxByOrNull { id ->
            val b = (sourceBrowses[id] ?: 0.0) + 1.0
            val conv = sourceConversionRateLocked(id)
            val ucb = conv + 0.45 * sqrt(ln(totalBrowses + 2.0) / b)
            // Tiny deterministic rotation so under-sampled sources take turns every ~2h
            val tie = ((id.hashCode().toLong() xor hourBucket) and 0xFFL).toDouble() / 2550.0
            ucb + tie
        }
        if (exploreCandidate != null) {
            exploitSlots += exploreCandidate
        }
        exploitSlots.take(limit)
    }

    /**
     * Adaptive 60 / 25 / 15 Portfolio Retrieval Planner:
     * - 60% Exploit top learned core concepts & learned concept pairs (MMF, Gangbang, DP, Foursome, MMF+DP, etc.)
     * - 25% Exploit family-matched entities (JAV prefixes/performers -> JAV, Western stars/studios -> Western, Arabic -> Arabic)
     * - 15% Explore under-sampled adjacent concepts via UCB1 (paired with a soft anchor on search-friendly tubes)
     */
    fun buildRetrievalPlan(
        sources: List<SourceMeta>,
        page: Int,
        newest: Boolean,
    ): Map<String, RetrievalArm> = synchronized(lock) {
        ensureFreshLoadedLocked()
        if (ensureBaselineBootstrapLocked()) persistLocked()

        val anchors = getSoftAnchors()
        val topCore = topConceptsRanked(10)
        val groupPool = buildList {
            for (g in GROUP_DISCOVERY_ORDER) {
                if (g in topCore || g in anchors || g == "mmf" || g == "gangbang" || g == "dp") add(g)
            }
            for (c in topCore) {
                if (c !in this && c !in negConcepts) add(c)
            }
        }.distinct().ifEmpty { GROUP_DISCOVERY_ORDER }

        val learnedPairs = topKeys(conceptPairs, 6).mapNotNull { p ->
            val parts = p.split('|')
            if (parts.size == 2 && parts[0] !in negConcepts && parts[1] !in negConcepts) {
                parts[0] to parts[1]
            } else {
                null
            }
        }

        val totalPulls = armStats.values.sumOf { it.pulls }.coerceAtLeast(1.0)
        val rotation = ((currentEpochHour() / 2L) + page.toLong() + if (newest) 3L else 0L).toInt().and(0x7FFFFFFF)

        // Build candidate core+pair arms ranked by UCB-adjusted reward
        val coreArms = buildList {
            for (c in groupPool.take(5)) {
                add(RetrievalArm("core:$c", ArmKind.CORE_CONCEPT, primary = c))
            }
            for ((a, b) in learnedPairs.take(4)) {
                add(RetrievalArm("pair:${canonicalPair(a, b)}", ArmKind.CONCEPT_PAIR, primary = a, secondary = b))
            }
        }.sortedByDescending { arm -> armUcbScoreLocked(arm.id, totalPulls) }

        val topJavPrefList = topKeys(javPrefixes, 6)
        val topPerfList = topKeys(performers, 8)
        val topStudioList = topKeys(studios, 6).filter { it !in KNOWN_SOURCE_NAMES }

        val exploreConcepts = (topCore.drop(3) + SECONDARY_EXPLORE_CONCEPTS)
            .distinct()
            .filter { it !in FORMAT_ONLY_CONCEPTS && (negConcepts[it] ?: 0.0) < 2.0 && it !in groupPool.take(3) }

        val plan = LinkedHashMap<String, RetrievalArm>(sources.size)
        val usedArmIds = HashSet<String>()

        // Decide slot roles: for 5 sources -> 3 core/pair (60%), 1 entity (25%), 1 explore (15%)
        val entitySlotIdx = if (sources.size >= 3) (rotation % sources.size) else -1
        val exploreSlotIdx = if (sources.size >= 4) ((entitySlotIdx + 2) % sources.size) else -1

        sources.forEachIndexed { idx, src ->
            val family = when {
                src.isJav -> "jav"
                src.isArabic -> "ar"
                else -> "west"
            }

            var chosen: RetrievalArm? = null

            if (idx == entitySlotIdx) {
                chosen = pickEntityArmForFamily(family, rotation, topJavPrefList, topPerfList, topStudioList, usedArmIds)
            } else if (idx == exploreSlotIdx && exploreConcepts.isNotEmpty()) {
                val expConcept = exploreConcepts[(rotation + idx) % exploreConcepts.size]
                val anchorPartner = anchors.firstOrNull { it != expConcept } ?: "mmf"
                val arm = RetrievalArm(
                    id = "exp:$expConcept",
                    kind = ArmKind.EXPLORE_CONCEPT,
                    primary = expConcept,
                    secondary = if (family == "west") anchorPartner else null,
                    familyHint = family,
                )
                chosen = arm
            }

            if (chosen == null) {
                // Exploit core / concept-pair arm with rotation so pull-to-refresh varies cleanly
                val candidates = coreArms.filter { it.id !in usedArmIds }.ifEmpty { coreArms }
                chosen = candidates[(idx + rotation) % candidates.size]
            }

            usedArmIds += chosen.id
            plan[src.id] = chosen

            val st = armStats.getOrPut(chosen.id) { ArmStat(0.0, 0.0) }
            st.pulls = (st.pulls + 1.0).coerceAtMost(MAX_WEIGHT)
        }

        plan
    }

    private fun pickEntityArmForFamily(
        family: String,
        rotation: Int,
        javPrefList: List<String>,
        perfList: List<String>,
        studioList: List<String>,
        usedArmIds: Set<String>,
    ): RetrievalArm? {
        return when (family) {
            "jav" -> {
                val javPerf = perfList.filter { entityFamily[it] == "jav" }
                val pool = buildList {
                    javPrefList.forEach { add(RetrievalArm("jp:$it", ArmKind.JAV_PREFIX, primary = it.uppercase(Locale.ROOT), familyHint = "jav")) }
                    javPerf.forEach { add(RetrievalArm("pf:$it", ArmKind.PERFORMER, primary = it, familyHint = "jav")) }
                }.filter { it.id !in usedArmIds }
                pool.getOrNull(rotation % pool.size.coerceAtLeast(1))
            }

            "west" -> {
                val westPerf = perfList.filter { entityFamily[it] != "jav" && entityFamily[it] != "ar" }
                val westStudios = studioList.filter { entityFamily[it] != "jav" && entityFamily[it] != "ar" }
                val anchor = getSoftAnchors().firstOrNull() ?: "mmf"
                val pool = buildList {
                    westPerf.forEach { add(RetrievalArm("pf:$it", ArmKind.PERFORMER, primary = it, secondary = anchor, familyHint = "west")) }
                    westStudios.forEach { add(RetrievalArm("st:$it", ArmKind.STUDIO, primary = it, secondary = anchor, familyHint = "west")) }
                }.filter { it.id !in usedArmIds }
                pool.getOrNull(rotation % pool.size.coerceAtLeast(1))
            }

            else -> {
                // Arabic: pair secondary learned Arabic-friendly niche or core concept
                val arConcepts = topConceptsRanked(8).filter { it in ARABIC_FRIENDLY_CONCEPTS }
                val c = arConcepts.getOrNull(rotation % arConcepts.size.coerceAtLeast(1)) ?: return null
                RetrievalArm("core:$c", ArmKind.CORE_CONCEPT, primary = c, familyHint = "ar")
            }
        }
    }

    private fun armUcbScoreLocked(armId: String, totalPulls: Double): Double {
        val st = armStats[armId]
        val pulls = (st?.pulls ?: 0.0) + 1.0
        val mean = ((st?.rewards ?: 0.0) + 0.5) / (pulls + 1.0)
        return mean + 0.35 * sqrt(ln(totalPulls + 2.0) / pulls)
    }

    /**
     * Builds targeted discovery queries prioritized by core concepts, learned concept pairs,
     * and family-compatible entities (JAV prefixes/performers for JAV sources; stars/studios for Western).
     */
    fun buildTitleSearchQueries(maxQueries: Int = 5, sourceId: String? = null): List<String> = synchronized(lock) {
        ensureFreshLoadedLocked()
        if (ensureBaselineBootstrapLocked()) persistLocked()
        val effSrc = (sourceId ?: sourceKey).trim().lowercase(Locale.ROOT)
        val isJav = effSrc in JAV_SOURCES
        val queries = mutableListOf<String>()

        val topCore = topConceptsRanked(8)
        for (c in topCore.take(2)) {
            if (queries.size >= maxQueries) break
            queries += c
        }

        // Include top learned concept pair (e.g. "mmf dp" or "gangbang creampie") on non-JAV tubes
        if (!isJav && queries.size < maxQueries) {
            topKeys(conceptPairs, 2).firstOrNull()?.let { pair ->
                val q = pair.replace('|', ' ')
                if (queries.none { it.equals(q, ignoreCase = true) }) queries += q
            }
        }

        // Include learned JAV series prefix on JAV sources (e.g. "DLDSS", "SONE", "CEMD")
        if (isJav && queries.size < maxQueries) {
            for (jp in topKeys(javPrefixes, 2)) {
                if (queries.size >= maxQueries) break
                val upper = jp.uppercase(Locale.ROOT)
                if (queries.none { it.equals(upper, ignoreCase = true) }) queries += upper
            }
        }

        // Include family-compatible top performers
        if (queries.size < maxQueries) {
            val matchingPerfs = topKeys(performers, 6).filter { p ->
                val fam = entityFamily[p]
                if (isJav) fam == "jav" || fam == null else fam != "jav"
            }
            for (p in matchingPerfs.take(2)) {
                if (queries.size >= maxQueries) break
                if (queries.none { it.equals(p, ignoreCase = true) }) queries += p
            }
        }

        for (anchor in getSoftAnchors()) {
            if (queries.size >= maxQueries) break
            if (queries.none { it.equals(anchor, ignoreCase = true) }) queries += anchor
        }

        if (queries.size < maxQueries) {
            for (t in topKeys(tags, 6)) {
                if (queries.size >= maxQueries) break
                if (queries.none { it.equals(t, ignoreCase = true) }) queries += t
            }
        }

        if (queries.isEmpty()) {
            topKeys(keywords, 4).firstOrNull()?.let(queries::add)
        }

        queries.distinct().take(maxQueries)
    }

    // ===================== Search Intent Understanding ====================

    fun parseSearchIntent(rawQuery: String): SearchIntent {
        val trimmed = rawQuery.trim()
        val hasArabic = trimmed.any { it in '\u0600'..'\u06FF' }
        val normalized = normalizeArabic(trimmed.lowercase(Locale.ROOT))

        // 1. Detect JAV code (e.g. "SSIS-698", "ssis 698", "FC2-PPV-1234567")
        val javCode = detectJavCode(trimmed)

        // 2. Detect explicit duration intent ("30m", "25 min", "long", "طويل", "كامل")
        var explicitMinDur: Int? = null
        var working = trimmed
        SEARCH_DUR_NUM_REGEX.find(normalized)?.let { m ->
            val v = m.groupValues[1].toIntOrNull()
            if (v != null && v in 5..180) {
                explicitMinDur = v
                working = working.replace(SEARCH_DUR_NUM_REGEX, " ").replace(MULTI_SPACE_REGEX, " ").trim()
            }
        }
        if (explicitMinDur == null && SEARCH_LONG_WORD_REGEX.containsMatchIn(normalized)) {
            explicitMinDur = 30
            working = working.replace(SEARCH_LONG_WORD_REGEX, " ").replace(MULTI_SPACE_REGEX, " ").trim()
        }
        val cleanQuery = working.ifBlank { trimmed }

        // 3. Arabic -> English star/entity transliteration lookup
        val normClean = normalizeArabic(cleanQuery.lowercase(Locale.ROOT))
        val transliterated = if (hasArabic) {
            ARABIC_TRANSLITERATIONS.entries.firstOrNull { (ar, _) -> normClean.contains(ar) }?.value
        } else {
            null
        }

        // 4. Extract canonical concepts (using Arabic normalization + stemming)
        val conceptsFound = extractConcepts(cleanQuery)
        val normTokens = WORD_SPLIT_REGEX.split(normClean)
            .asSequence()
            .map { stemArabicToken(it.trim()) }
            .filter { it.length >= 2 }
            .distinct()
            .toList()

        // 5. Respect explicit FFM / lesbian / solo / harem searches (don't penalize what user asked for!)
        val overrideComp = FFM_PENALTY_REGEX.containsMatchIn(normClean) ||
            REVERSE_GANGBANG_REGEX.containsMatchIn(normClean) ||
            "lesbian" in conceptsFound ||
            "masturbation" in conceptsFound

        return SearchIntent(
            rawQuery = trimmed,
            cleanQuery = cleanQuery,
            javCode = javCode,
            explicitMinDurationMin = explicitMinDur,
            hasArabic = hasArabic,
            concepts = conceptsFound,
            normalizedTokens = normTokens,
            overrideCompositionPenalty = overrideComp,
            transliteratedEntity = transliterated,
        )
    }

    private fun detectJavCode(raw: String): String? {
        FC2_CODE_REGEX.find(raw)?.let { m ->
            return "FC2-PPV-${m.groupValues[1]}"
        }
        SEARCH_JAV_CODE_REGEX.find(raw.trim())?.let { m ->
            val prefix = (m.groupValues[1].ifBlank { m.groupValues[3] }).lowercase(Locale.ROOT)
            val num = m.groupValues[2].ifBlank { m.groupValues[4] }
            if (prefix.length in 2..6 && prefix !in JAV_PREFIX_NOISE && num.length in 2..5) {
                return "${prefix.uppercase(Locale.ROOT)}-$num"
            }
        }
        return null
    }

    // ================ Text, Concept & Duration Extraction =================

    fun normalizeArabic(text: String): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when (ch) {
                '\u0640' -> Unit

                // tatweel
                in '\u064B'..'\u065F', '\u0670' -> Unit

                // harakat / diacritics
                '\u0622', '\u0623', '\u0625', '\u0671' -> sb.append('\u0627')

                // أ إ آ ٱ -> ا
                '\u0629' -> sb.append('\u0647')

                // ة -> ه
                '\u0649' -> sb.append('\u064A')

                // ى -> ي
                '\u0624' -> sb.append('\u0648')

                // ؤ -> و
                '\u0626' -> sb.append('\u064A')

                // ئ -> ي
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun stemArabicToken(tok: String): String {
        if (tok.length < 4 || !tok.any { it in '\u0600'..'\u06FF' }) return tok
        val prefixes = arrayOf("وال", "بال", "كال", "فال", "لل", "ال")
        for (p in prefixes) {
            if (tok.startsWith(p) && tok.length - p.length >= 3) {
                return tok.substring(p.length)
            }
        }
        return tok
    }

    fun extractJavSeriesPrefix(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val m = JAV_BASE_CODE_REGEX.find(text.lowercase(Locale.ROOT)) ?: return null
        val prefix = m.groupValues[1]
        return prefix.takeIf { it.length in 2..6 && it !in JAV_PREFIX_NOISE }
    }

    private fun parseTitleMetadata(rawTitle: String): ParsedTitleInfo {
        val javPrefix = extractJavSeriesPrefix(rawTitle)
        val extractedStudios = ArrayList<String>(2)
        val formatFlags = LinkedHashSet<String>(2)

        // Inspect [...] brackets selectively: extract real studios & format flags, strip badges
        val afterBrackets = SQUARE_BRACKET_REGEX.replace(rawTitle) { m ->
            val inside = m.groupValues[1].trim()
            val lower = inside.lowercase(Locale.ROOT)
            when {
                lower.isBlank() -> " "

                lower.contains("reducing mosaic") -> {
                    formatFlags += "reducing_mosaic"
                    " "
                }

                lower.contains("ltx") || lower.contains("decensored") -> {
                    formatFlags += "ltx"
                    " "
                }

                lower.contains("uncensored") -> {
                    formatFlags += "uncensored"
                    " "
                }

                lower.contains("english sub") || lower.contains("eng sub") -> {
                    formatFlags += "english_subtitle"
                    " "
                }

                // Source/duration badge like "[PornHub • 32:15]" or "[33m]" or "[1:38:04]"
                lower.contains("•") ||
                    PURE_DURATION_OR_QUALITY_REGEX.matches(lower) ||
                    BADGE_TO_SOURCE_ID.containsKey(lower) ||
                    JAV_CODE_REGEX.matches(lower) -> " "

                // Real studio name in brackets (e.g. "[Blacked]", "[JulesJordan]", "[Dogfart]", "[FreeuseFantasy]")
                lower.length in 3..32 &&
                    !lower.any { it == ':' } &&
                    lower.split(' ').size <= 3 &&
                    lower !in KNOWN_SOURCE_NAMES &&
                    lower !in GENERIC_TAG_STOPWORDS -> {
                    normalizeEntity(inside)?.let { st ->
                        if (st !in extractedStudios) extractedStudios += st
                    }
                    " $inside "
                }

                else -> " $inside "
            }
        }

        // Preserve (...) scene descriptions (critical for XMoviesForYou!), strip pure year/res/duration parens
        val cleanText = PAREN_REGEX.replace(afterBrackets) { m ->
            val inside = m.groupValues[1].trim()
            val lower = inside.lowercase(Locale.ROOT)
            if (lower.isBlank() || PURE_DURATION_OR_QUALITY_REGEX.matches(lower) || YEAR_ONLY_REGEX.matches(lower)) {
                " "
            } else {
                " $inside "
            }
        }.replace(MULTI_SPACE_REGEX, " ").trim()

        val normalizedText = normalizeArabic(cleanText.lowercase(Locale.ROOT))
        val withoutJavCode = normalizedText.replace(JAV_CODE_REGEX, " ")
        val paddedNormalized = " ${WORD_SPLIT_REGEX.replace(withoutJavCode, " ").replace(MULTI_SPACE_REGEX, " ").trim()} "

        val tokens = WORD_SPLIT_REGEX.split(withoutJavCode)
            .asSequence()
            .map { stemArabicToken(it.trim()) }
            .filter { tok ->
                tok.length in 3..26 &&
                    !tok.all(Char::isDigit) &&
                    tok !in TITLE_STOPWORDS
            }
            .take(28)
            .toList()

        val tokenSet = LinkedHashSet<String>(tokens)
        val bigrams = extractBigrams(tokens)
        return ParsedTitleInfo(
            cleanText = cleanText,
            normalizedText = normalizedText,
            paddedNormalized = paddedNormalized,
            tokens = tokens,
            tokenSet = tokenSet,
            bigrams = bigrams,
            javPrefix = javPrefix,
            extractedStudios = extractedStudios,
            formatFlags = formatFlags,
        )
    }

    /**
     * Extracts canonical adult concepts from title + tags/categories (English & Arabic),
     * applying Arabic normalization first so `أ/إ/آ`, `ة/ه`, `ى/ي`, and harakat all match cleanly.
     */
    fun extractConcepts(title: String?, tagsList: Collection<String> = emptyList()): Set<String> {
        val rawCombined = buildString {
            if (!title.isNullOrBlank()) {
                // Strip leading source/duration badge like "[SexAlArab • 54:46]" before concept matching
                append(title.replace(BADGE_PREFIX_REGEX, " ")).append(' ')
            }
            for (t in tagsList) {
                if (t.isNotBlank()) append(t).append(' ')
            }
        }
        val combined = normalizeArabic(rawCombined.lowercase(Locale.ROOT))
        if (combined.isBlank()) return emptySet()

        val found = LinkedHashSet<String>()
        for ((canonical, regex) in CONCEPT_PATTERNS) {
            if (regex.containsMatchIn(combined)) {
                found += canonical
            }
        }
        return found
    }

    /**
     * Extracts video duration in whole minutes from card titles (`[32:15]`, `[1:38:04]`, `[120 min]`,
     * `[SexTB • 120m]`), ISO-8601 (`PT1H23M45S`, `PT32M15S`), raw `video:duration` seconds (`"1920"`),
     * or detail descriptions (`Duration: 34:12`, `Runtime: 118 min`).
     */
    fun extractDurationMinutes(vararg texts: String?): Int? {
        for (raw in texts) {
            if (raw.isNullOrBlank()) continue
            val trimmed = raw.trim()

            // 0a. ISO-8601 duration (e.g. "PT1H23M45S", "PT32M15S", "PT1920S")
            ISO_DURATION_REGEX.find(trimmed)?.let { m ->
                val h = m.groupValues[1].toIntOrNull() ?: 0
                val min = m.groupValues[2].toIntOrNull() ?: 0
                val sec = m.groupValues[3].toIntOrNull() ?: 0
                val total = h * 60 + min + (sec / 60) + if (sec % 60 >= 30) 1 else 0
                if (total in 1..360) return total
            }

            // 0b. Pure integer seconds (from `meta[property=video:duration]`, e.g. "1920" -> 32m)
            if (PURE_SECONDS_REGEX.matches(trimmed)) {
                val secs = trimmed.toIntOrNull()
                if (secs != null && secs in 60..21_600) {
                    return (secs / 60.0).roundToInt().coerceAtLeast(1)
                }
            }

            // 1. H:MM:SS (e.g. 1:38:04 or 02:05:10)
            HMS_REGEX.find(trimmed)?.let { m ->
                val h = m.groupValues[1].toIntOrNull() ?: return@let
                val min = m.groupValues[2].toIntOrNull() ?: return@let
                val sec = m.groupValues[3].toIntOrNull() ?: return@let
                if (h in 0..8 && min in 0..59 && sec in 0..59) {
                    val total = h * 60 + min + if (sec >= 30) 1 else 0
                    if (total > 0) return total
                }
            }

            // 2. MM:SS (e.g. 44:51 or 28:15)
            MS_REGEX.find(trimmed)?.let { m ->
                val min = m.groupValues[1].toIntOrNull() ?: return@let
                val sec = m.groupValues[2].toIntOrNull() ?: return@let
                if (min in 0..360 && sec in 0..59) {
                    val total = min + if (sec >= 30) 1 else 0
                    if (total > 0) return total
                }
            }

            // 3. Explicit hours + minutes (e.g. "1h 25m", "2 hr 10 min")
            HOUR_MIN_REGEX.find(trimmed)?.let { m ->
                val h = m.groupValues[1].toIntOrNull() ?: return@let
                val min = m.groupValues[2].toIntOrNull() ?: 0
                if (h in 1..8 && min in 0..59) return h * 60 + min
            }

            // 4. Explicit minutes ("120 min", "45 mins", "35m", "45 دقيقة")
            MIN_ONLY_REGEX.find(trimmed)?.let { m ->
                val min = m.groupValues[1].toIntOrNull() ?: return@let
                if (min in 1..360) return min
            }
        }
        return null
    }

    private fun resolveEffectiveSourceId(sourceHint: String?, title: String?, url: String?): String {
        val hint = sourceHint?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (hint.isNotBlank() && hint != "default" && hint != "smartforyou") return hint

        if (!title.isNullOrBlank()) {
            val badge = BADGE_PREFIX_REGEX.find(title)?.groupValues?.getOrNull(1)
                ?.substringBefore('•')
                ?.trim()
                ?.lowercase(Locale.ROOT)
                .orEmpty()
            BADGE_TO_SOURCE_ID[badge]?.let { return it }
        }

        if (!url.isNullOrBlank()) {
            val lower = url.lowercase(Locale.ROOT)
            for ((hostNeedle, id) in HOST_TO_SOURCE_ID) {
                if (hostNeedle in lower) return id
            }
        }
        return sourceKey.trim().lowercase(Locale.ROOT)
    }

    private fun familyForSource(srcId: String): String = when {
        srcId in JAV_SOURCES -> "jav"
        srcId in ARABIC_SOURCES -> "ar"
        else -> "west"
    }

    private fun splitMultiEntities(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',', '/', '|', '&')
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinct()
    }

    private fun absorbSignalsLocked(
        title: String?,
        tagsList: Collection<String>,
        performersList: Collection<String>,
        studiosList: Collection<String>,
        categoriesList: Collection<String>,
        weight: Double,
        shortWeight: Double,
        effectiveSourceId: String,
        recordConversionsAsBrowse: Boolean,
    ) {
        val srcId = effectiveSourceId.trim().lowercase(Locale.ROOT)
        val family = familyForSource(srcId)
        if (srcId.isNotBlank() && srcId != "default" && srcId != "smartforyou") {
            bump(sourceUsage, srcId, weight, MAX_SOURCES)
            if (recordConversionsAsBrowse) {
                bump(sourceBrowses, srcId, 1.0, MAX_SOURCES)
            }
        }

        val parsed = title?.takeIf(String::isNotBlank)?.let(::parseTitleMetadata)
        val expandedTags = tagsList.flatMap { splitMultiEntities(it) }
        val extractedConcepts = extractConcepts(parsed?.cleanText ?: title, expandedTags + categoriesList)
        val nonFormatConcepts = extractedConcepts.filter { it !in FORMAT_ONLY_CONCEPTS }

        for (concept in nonFormatConcepts) {
            val spec = CONCEPT_SPECIFICITY[concept] ?: 1.0
            bump(concepts, concept, weight * 1.40 * spec, MAX_CONCEPTS)
            if (shortWeight > 0.0) {
                bump(shortConcepts, concept, shortWeight * spec, MAX_SHORT_CONCEPTS)
            }
            if (recordConversionsAsBrowse) {
                bump(conceptBrowses, concept, 1.0, MAX_CONCEPTS)
            }
        }

        // Concept co-occurrence pairs (top 5 non-format concepts -> up to 10 pairs)
        val pairSource = nonFormatConcepts.take(5)
        for (i in 0 until pairSource.size) {
            for (j in i + 1 until pairSource.size) {
                val pKey = canonicalPair(pairSource[i], pairSource[j])
                bump(conceptPairs, pKey, weight * 0.85, MAX_CONCEPT_PAIRS)
            }
        }

        if (parsed != null) {
            // JAV series prefix learning (e.g. CEMD, DLDSS, SONE, AVSA, JUQ)
            parsed.javPrefix?.let { jp ->
                bump(javPrefixes, jp, weight * 1.15, MAX_JAV_PREFIXES)
            }

            // JAV format preference learning (-RM / LTX / English Sub)
            for (flag in parsed.formatFlags) {
                bump(formatPrefs, flag, weight * 0.65, MAX_FORMAT_PREFS)
            }

            // Bracket-extracted real studios (e.g. [Blacked], [Dogfart], [JulesJordan])
            for (st in parsed.extractedStudios) {
                if (st !in KNOWN_SOURCE_NAMES) {
                    bump(studios, st, weight * 1.05, MAX_STUDIOS)
                    if (shortWeight > 0.0) bump(shortStudios, st, shortWeight * 0.8, MAX_SHORT_STUDIOS)
                    recordEntityFamilyLocked(st, family)
                }
            }

            for (tok in parsed.tokenSet) {
                bump(keywords, tok, weight * 0.50, MAX_KEYWORDS)
            }
            val seenBg = HashSet<String>()
            for (bg in parsed.bigrams) {
                if (seenBg.add(bg)) {
                    bump(bigrams, bg, weight * 0.65, MAX_BIGRAMS)
                }
            }
        }

        for (rawTag in expandedTags) {
            val norm = normalizeEntity(rawTag) ?: continue
            if (norm in GENERIC_TAG_STOPWORDS || norm in KNOWN_SOURCE_NAMES) continue
            bump(tags, norm, weight, MAX_TAGS)
        }

        for (rawPerf in performersList.flatMap { splitMultiEntities(it) }) {
            val norm = normalizeEntity(rawPerf) ?: continue
            if (norm.length < 3 || norm in GENERIC_TAG_STOPWORDS || norm in KNOWN_SOURCE_NAMES) continue
            bump(performers, norm, weight * 1.25, MAX_PERFORMERS)
            if (shortWeight > 0.0) bump(shortPerformers, norm, shortWeight, MAX_SHORT_PERFORMERS)
            recordEntityFamilyLocked(norm, family)
        }

        for (rawStudio in studiosList.flatMap { splitMultiEntities(it) }) {
            val norm = normalizeEntity(rawStudio) ?: continue
            if (norm.length < 2 || norm in GENERIC_TAG_STOPWORDS || norm in KNOWN_SOURCE_NAMES) continue
            bump(studios, norm, weight, MAX_STUDIOS)
            if (shortWeight > 0.0) bump(shortStudios, norm, shortWeight * 0.8, MAX_SHORT_STUDIOS)
            recordEntityFamilyLocked(norm, family)
        }

        for (rawCat in categoriesList) {
            val clean = rawCat.trim()
            if (clean.isBlank()) continue
            bump(categories, clean, weight, MAX_CATEGORIES)
        }
    }

    private fun recordEntityFamilyLocked(entity: String, family: String) {
        entityFamily[entity] = family
        while (entityFamily.size > MAX_ENTITY_FAMILY) {
            entityFamily.remove(entityFamily.entries.iterator().next().key)
        }
    }

    private fun bump(
        map: LinkedHashMap<String, Double>,
        key: String,
        delta: Double,
        maxSize: Int,
        maxCap: Double = MAX_WEIGHT,
    ) {
        val updated = ((map[key] ?: 0.0) + delta).coerceAtMost(maxCap)
        map[key] = updated
        if (map.size > maxSize + 15) {
            val keep = map.entries.sortedByDescending { it.value }.take(maxSize)
            map.clear()
            for ((k, v) in keep) map[k] = v
        }
    }

    private fun applyDecayIfNeededLocked() {
        val today = currentEpochDay()
        val elapsedDays = (today - lastDecayDay).coerceAtLeast(0L)
        if (elapsedDays > 0L) {
            val d = elapsedDays.coerceAtMost(60L).toDouble()
            val ltFactor = DAILY_DECAY_FACTOR.pow(d)
            val pairFactor = PAIR_DECAY_FACTOR.pow(d)
            val negFactor = NEG_DECAY_FACTOR.pow(d)
            val convFactor = CONV_DECAY_FACTOR.pow(d)
            decayMap(sourceUsage, ltFactor)
            decayMap(concepts, ltFactor)
            decayMap(keywords, ltFactor)
            decayMap(bigrams, ltFactor)
            decayMap(tags, ltFactor)
            decayMap(performers, ltFactor)
            decayMap(studios, ltFactor)
            decayMap(categories, ltFactor)
            decayMap(javPrefixes, ltFactor)
            decayMap(formatPrefs, convFactor)
            decayMap(conceptPairs, pairFactor)
            decayMap(negConcepts, negFactor)
            decayMap(sourceBrowses, convFactor)
            decayMap(sourcePlays, convFactor)
            decayMap(conceptBrowses, convFactor)
            decayMap(conceptPlays, convFactor)
            decayArmStatsLocked(ltFactor)
            lastDecayDay = today
        }

        val nowHr = currentEpochHour()
        val elapsedHours = (nowHr - lastDecayHour).coerceAtLeast(0L)
        if (elapsedHours > 0L) {
            val stFactor = SHORT_TERM_HOURLY_DECAY.pow(elapsedHours.coerceAtMost(72L).toDouble())
            decayMap(shortConcepts, stFactor)
            decayMap(shortPerformers, stFactor)
            decayMap(shortStudios, stFactor)
            pruneRecentlyShownLocked(nowHr)
            lastDecayHour = nowHr
        }
    }

    private fun decayArmStatsLocked(factor: Double) {
        val it = armStats.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            e.value.pulls *= factor
            e.value.rewards *= factor
            if (e.value.pulls < 0.25 && e.value.rewards < 0.1) it.remove()
        }
    }

    private fun decayMap(map: LinkedHashMap<String, Double>, factor: Double) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            val decayed = entry.value * factor
            if (decayed < MIN_WEIGHT_FLOOR) {
                it.remove()
            } else {
                entry.setValue(decayed)
            }
        }
    }

    private fun sourceConversionRateLocked(srcId: String): Double {
        val p = sourcePlays[srcId] ?: 0.0
        val b = sourceBrowses[srcId] ?: 0.0
        return (p + 2.0) / (b + 6.0)
    }

    private fun conceptConversionRateLocked(concept: String): Double {
        val p = conceptPlays[concept] ?: 0.0
        val b = conceptBrowses[concept] ?: 0.0
        return (p + 1.5) / (b + 4.5)
    }

    private fun conceptConversionMultiplierLocked(concept: String): Double = (0.75 + 0.50 * conceptConversionRateLocked(concept)).coerceIn(0.75, 1.25)

    private fun shrunkLog(w: Double, k: Double): Double {
        val x = w.coerceAtLeast(0.0)
        if (x <= 0.0) return 0.0
        return (x / (x + k)) * ln(1.0 + x)
    }

    private fun dualWeight(lt: Double, st: Double, kLt: Double, kSt: Double): Double = 0.65 * shrunkLog(lt, kLt) + 0.35 * shrunkLog(st, kSt)

    private fun topKeys(map: Map<String, Double>, limit: Int): List<String> = map.entries
        .sortedByDescending { it.value }
        .take(limit)
        .map { it.key }

    private fun logWeight(w: Double): Double = ln(1.0 + w.coerceAtLeast(0.0))

    private fun canonicalPair(a: String, b: String): String = if (a <= b) "$a|$b" else "$b|$a"

    private fun containsWholePhrase(paddedText: String, phrase: String): Boolean {
        if (phrase.isBlank()) return false
        val cleanPhrase = normalizeArabic(phrase.lowercase(Locale.ROOT)).replace(MULTI_SPACE_REGEX, " ").trim()
        if (cleanPhrase.isBlank()) return false
        return paddedText.contains(" $cleanPhrase ")
    }

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var inter = 0
        val smaller = if (a.size <= b.size) a else b
        val larger = if (a.size <= b.size) b else a
        for (x in smaller) {
            if (x in larger) inter++
        }
        val union = a.size + b.size - inter
        return if (union > 0) inter.toDouble() / union else 0.0
    }

    private fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)

    // =========================== Persistence ==============================

    private fun ensureFreshLoadedLocked() {
        val diskVersion = preferences.getLong(VERSION_KEY, 0L)
        if (loadedVersion == diskVersion && loadedVersion >= 0L) return

        sourceUsage.clear()
        concepts.clear()
        keywords.clear()
        bigrams.clear()
        tags.clear()
        performers.clear()
        studios.clear()
        categories.clear()
        watchedUrls.clear()
        sourceDurAvg.clear()
        shortConcepts.clear()
        shortPerformers.clear()
        shortStudios.clear()
        conceptPairs.clear()
        negConcepts.clear()
        javPrefixes.clear()
        formatPrefs.clear()
        sourceBrowses.clear()
        sourcePlays.clear()
        conceptBrowses.clear()
        conceptPlays.clear()
        recentlyShown.clear()
        armStats.clear()
        entityFamily.clear()
        libraryKeys.clear()
        playedKeys.clear()

        schemaVersion = 1
        bootVersion = 0
        lastDecayDay = currentEpochDay()
        lastDecayHour = currentEpochHour()
        nonJavDurSum = DEFAULT_NON_JAV_AVG_MINUTES * 3.0
        nonJavDurCount = 3
        javDurSum = DEFAULT_JAV_AVG_MINUTES * 2.0
        javDurCount = 2

        var migratedFromV1 = false

        runCatching {
            val raw = preferences.getString(storageKey, null)?.takeIf(String::isNotBlank) ?: return@runCatching
            val root = JSONObject(raw)
            schemaVersion = root.optInt("v", 1)
            lastDecayDay = root.optLong("day", currentEpochDay())
            lastDecayHour = root.optLong("hr", currentEpochHour())
            totalInteractions = root.optInt("n", 0)
            lastAppliedSeed = root.optString("seed", "")
            bootVersion = root.optInt("boot", 0)
            if (root.has("nj_ds") && root.has("nj_dc")) {
                nonJavDurSum = root.optDouble("nj_ds", DEFAULT_NON_JAV_AVG_MINUTES * 3.0)
                nonJavDurCount = root.optInt("nj_dc", 3).coerceAtLeast(0)
            }
            if (root.has("jv_ds") && root.has("jv_dc")) {
                javDurSum = root.optDouble("jv_ds", DEFAULT_JAV_AVG_MINUTES * 2.0)
                javDurCount = root.optInt("jv_dc", 2).coerceAtLeast(0)
            }
            readWeightMap(root.optJSONObject("sdur"), sourceDurAvg)
            readWeightMap(root.optJSONObject("src"), sourceUsage)
            readWeightMap(root.optJSONObject("cn"), concepts)
            FORMAT_ONLY_CONCEPTS.forEach { concepts.remove(it) }
            readWeightMap(root.optJSONObject("kw"), keywords)
            readWeightMap(root.optJSONObject("bg"), bigrams)
            readWeightMap(root.optJSONObject("tg"), tags)
            readWeightMap(root.optJSONObject("pf"), performers)
            readWeightMap(root.optJSONObject("st"), studios)
            readStringSet(root.optJSONArray("w"), watchedUrls)

            // v2 fields
            readWeightMap(root.optJSONObject("scn"), shortConcepts)
            readWeightMap(root.optJSONObject("spf"), shortPerformers)
            readWeightMap(root.optJSONObject("sst"), shortStudios)
            readWeightMap(root.optJSONObject("cp"), conceptPairs)
            readWeightMap(root.optJSONObject("ncn"), negConcepts)
            readWeightMap(root.optJSONObject("jp"), javPrefixes)
            readWeightMap(root.optJSONObject("fp"), formatPrefs)
            readWeightMap(root.optJSONObject("sb"), sourceBrowses)
            readWeightMap(root.optJSONObject("sp"), sourcePlays)
            readWeightMap(root.optJSONObject("cb"), conceptBrowses)
            readWeightMap(root.optJSONObject("cplay"), conceptPlays)
            readStringSet(root.optJSONArray("lib"), libraryKeys)
            readStringSet(root.optJSONArray("play"), playedKeys)

            root.optJSONObject("shown")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = obj.optJSONArray(k)
                    if (arr != null && arr.length() >= 2) {
                        recentlyShown[k] = ShownEntry(arr.optInt(0, 1), arr.optLong(1, lastDecayHour))
                    }
                }
            }
            root.optJSONObject("arm")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val arr = obj.optJSONArray(k)
                    if (arr != null && arr.length() >= 2) {
                        armStats[k] = ArmStat(arr.optDouble(0, 1.0), arr.optDouble(1, 0.0))
                    }
                }
            }
            root.optJSONObject("et")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = obj.optString(k)
                    if (v.isNotBlank()) entityFamily[k] = v
                }
            }

            // One-time v1 -> v2 hygiene migration: scrub polluted Arabic stopwords & fake site-name studios
            if (schemaVersion < CURRENT_SCHEMA_VERSION) {
                schemaVersion = CURRENT_SCHEMA_VERSION
                migratedFromV1 = true
                TITLE_STOPWORDS.forEach { keywords.remove(it) }
                KNOWN_SOURCE_NAMES.forEach {
                    studios.remove(it)
                    tags.remove(it)
                }
                val bgIt = bigrams.entries.iterator()
                while (bgIt.hasNext()) {
                    val parts = bgIt.next().key.split(' ')
                    if (parts.any { it in TITLE_STOPWORDS }) bgIt.remove()
                }
                // Preserve existing watchedUrls as libraryKeys so favorites aren't forgotten
                if (libraryKeys.isEmpty() && watchedUrls.isNotEmpty()) {
                    libraryKeys.addAll(watchedUrls)
                }
                // Backfill JAV series prefixes from existing jav:xxxx-123 keys in watchedUrls!
                for (k in watchedUrls) {
                    if (k.startsWith("jav:")) {
                        val pref = k.substringAfter("jav:").substringBefore('-')
                        if (pref.length in 2..6 && pref !in JAV_PREFIX_NOISE) {
                            bump(javPrefixes, pref, 1.4, MAX_JAV_PREFIXES)
                        }
                    }
                }
            }

            if (concepts.isEmpty() && (tags.isNotEmpty() || keywords.isNotEmpty())) {
                for ((t, w) in tags) {
                    for (c in extractConcepts(t)) {
                        if (c !in FORMAT_ONLY_CONCEPTS) bump(concepts, c, w * 1.2, MAX_CONCEPTS)
                    }
                }
                for ((k, w) in keywords) {
                    for (c in extractConcepts(k)) {
                        if (c !in FORMAT_ONLY_CONCEPTS) bump(concepts, c, w * 0.9, MAX_CONCEPTS)
                    }
                }
            }
        }
        runCatching {
            val catRaw = localPreferences.getString(localCategoryStorageKey, null)?.takeIf(String::isNotBlank) ?: return@runCatching
            readWeightMap(JSONObject(catRaw), categories)
        }
        loadedVersion = diskVersion
        if (migratedFromV1) {
            persistLocked()
            Log.i(TAG, "Migrated SmartTaste profile v1 -> v2 (scrubbed stopwords/fake studios, extracted ${javPrefixes.size} JAV prefixes)")
        }
    }

    private fun persistLocked() {
        runCatching {
            val newVersion = preferences.getLong(VERSION_KEY, 0L) + 1L
            val root = JSONObject().apply {
                put("v", CURRENT_SCHEMA_VERSION)
                put("day", lastDecayDay)
                put("hr", lastDecayHour)
                put("n", totalInteractions)
                put("seed", lastAppliedSeed)
                put("boot", bootVersion)
                put("nj_ds", Math.round(nonJavDurSum * 10.0) / 10.0)
                put("nj_dc", nonJavDurCount)
                put("jv_ds", Math.round(javDurSum * 10.0) / 10.0)
                put("jv_dc", javDurCount)
                put("sdur", writeWeightMap(sourceDurAvg, MAX_SOURCES))
                put("src", writeWeightMap(sourceUsage, MAX_SOURCES))
                put("cn", writeWeightMap(concepts, MAX_CONCEPTS))
                put("kw", writeWeightMap(keywords, MAX_KEYWORDS))
                put("bg", writeWeightMap(bigrams, MAX_BIGRAMS))
                put("tg", writeWeightMap(tags, MAX_TAGS))
                put("pf", writeWeightMap(performers, MAX_PERFORMERS))
                put("st", writeWeightMap(studios, MAX_STUDIOS))
                put("w", JSONArray(watchedUrls.toList()))
                // v2 fields
                put("scn", writeWeightMap(shortConcepts, MAX_SHORT_CONCEPTS))
                put("spf", writeWeightMap(shortPerformers, MAX_SHORT_PERFORMERS))
                put("sst", writeWeightMap(shortStudios, MAX_SHORT_STUDIOS))
                put("cp", writeWeightMap(conceptPairs, MAX_CONCEPT_PAIRS))
                put("ncn", writeWeightMap(negConcepts, MAX_NEG_CONCEPTS))
                put("jp", writeWeightMap(javPrefixes, MAX_JAV_PREFIXES))
                put("fp", writeWeightMap(formatPrefs, MAX_FORMAT_PREFS))
                put("sb", writeWeightMap(sourceBrowses, MAX_SOURCES))
                put("sp", writeWeightMap(sourcePlays, MAX_SOURCES))
                put("cb", writeWeightMap(conceptBrowses, MAX_CONCEPTS))
                put("cplay", writeWeightMap(conceptPlays, MAX_CONCEPTS))
                put("lib", JSONArray(libraryKeys.toList()))
                put("play", JSONArray(playedKeys.toList()))
                put(
                    "shown",
                    JSONObject().apply {
                        recentlyShown.entries.take(MAX_RECENTLY_SHOWN).forEach { (k, v) ->
                            put(k, JSONArray().put(v.count).put(v.lastHour))
                        }
                    },
                )
                put(
                    "arm",
                    JSONObject().apply {
                        armStats.entries.sortedByDescending { it.value.pulls }.take(MAX_ARM_STATS).forEach { (k, v) ->
                            put(k, JSONArray().put(Math.round(v.pulls * 100.0) / 100.0).put(Math.round(v.rewards * 100.0) / 100.0))
                        }
                    },
                )
                put(
                    "et",
                    JSONObject().apply {
                        entityFamily.entries.take(MAX_ENTITY_FAMILY).forEach { (k, v) -> put(k, v) }
                    },
                )
            }
            preferences.edit()
                .putString(storageKey, root.toString())
                .putLong(VERSION_KEY, newVersion)
                .apply()
            loadedVersion = newVersion
        }
        runCatching {
            localPreferences.edit()
                .putString(localCategoryStorageKey, writeWeightMap(categories, MAX_CATEGORIES).toString())
                .apply()
        }
    }

    private fun ensureMetaCacheLoadedLocked() {
        if (metaCacheLoaded) return
        metaCacheLoaded = true
        runCatching {
            val raw = preferences.getString(metaStorageKey, null)?.takeIf(String::isNotBlank) ?: return@runCatching
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val m = obj.optJSONObject(k) ?: continue
                recentMetaByUrl[k] = CachedVideoMeta(
                    title = m.optString("t").ifBlank { null },
                    description = null,
                    tags = readJsonStringList(m.optJSONArray("tg")),
                    performers = readJsonStringList(m.optJSONArray("pf")),
                    studios = readJsonStringList(m.optJSONArray("st")),
                    categories = emptyList(),
                    durationMinutes = m.optInt("d", -1).takeIf { it > 0 },
                    sourceId = m.optString("s").ifBlank { null },
                )
            }
        }
    }

    private fun persistMetaCacheLocked() {
        runCatching {
            val obj = JSONObject()
            for ((k, v) in recentMetaByUrl) {
                val entry = JSONObject().apply {
                    v.title?.let { put("t", it.take(140)) }
                    if (v.tags.isNotEmpty()) put("tg", JSONArray(v.tags.take(12)))
                    if (v.performers.isNotEmpty()) put("pf", JSONArray(v.performers.take(6)))
                    if (v.studios.isNotEmpty()) put("st", JSONArray(v.studios.take(3)))
                    v.durationMinutes?.let { put("d", it) }
                    v.sourceId?.let { put("s", it) }
                }
                obj.put(k, entry)
            }
            preferences.edit().putString(metaStorageKey, obj.toString()).apply()
        }
    }

    private fun readJsonStringList(arr: JSONArray?): List<String> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i).trim()
            if (s.isNotBlank()) out += s
        }
        return out
    }

    private fun readStringSet(arr: JSONArray?, target: LinkedHashSet<String>) {
        if (arr == null) return
        for (i in 0 until arr.length()) {
            val u = arr.optString(i).trim()
            if (u.isNotBlank()) target.add(u)
        }
    }

    private fun readWeightMap(obj: JSONObject?, target: LinkedHashMap<String, Double>) {
        if (obj == null) return
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optDouble(k, 0.0)
            if (v >= MIN_WEIGHT_FLOOR) target[k] = v
        }
    }

    private fun writeWeightMap(source: Map<String, Double>, limit: Int): JSONObject {
        val out = JSONObject()
        source.entries
            .sortedByDescending { it.value }
            .take(limit)
            .forEach { (k, v) -> out.put(k, Math.round(v * 100.0) / 100.0) }
        return out
    }

    private fun extractBigrams(tokens: List<String>): List<String> {
        if (tokens.size < 2) return emptyList()
        val result = ArrayList<String>(tokens.size - 1)
        for (i in 0 until tokens.size - 1) {
            val a = tokens[i]
            val b = tokens[i + 1]
            if (a != b) result += "$a $b"
        }
        return result
    }

    private fun normalizeEntity(raw: String): String? {
        val clean = normalizeArabic(raw.trim().lowercase(Locale.ROOT))
            .replace(MULTI_SPACE_REGEX, " ")
        return clean.takeIf { it.length in 2..48 }
    }

    fun extractKnownKeys(url: String?, title: String? = null): List<String> {
        val out = LinkedHashSet<String>()
        normalizeUrlKey(url)?.let { norm ->
            out += norm
            VIEWKEY_REGEX.find(norm)?.groupValues?.getOrNull(1)?.let { out += "ph:$it" }
            WGCZ_ID_REGEX.find(norm)?.groupValues?.getOrNull(1)?.let { out += "wg:$it" }
            JAV_BASE_CODE_REGEX.find(norm)?.let { m ->
                out += "jav:${m.groupValues[1]}-${m.groupValues[2]}"
            }
        }
        if (!title.isNullOrBlank()) {
            JAV_BASE_CODE_REGEX.find(title.lowercase(Locale.ROOT))?.let { m ->
                out += "jav:${m.groupValues[1]}-${m.groupValues[2]}"
            }
        }
        return out.toList()
    }

    private fun normalizeUrlKey(url: String?): String? {
        val raw = url?.trim()?.lowercase(Locale.ROOT)?.substringBefore('#') ?: return null
        if (raw.isBlank()) return null
        val stripped = if (raw.startsWith("http://") || raw.startsWith("https://")) {
            val afterScheme = raw.substringAfter("://")
            val slashIdx = afterScheme.indexOf('/')
            if (slashIdx >= 0) afterScheme.substring(slashIdx) else "/"
        } else {
            raw
        }
        val pathPart = stripped.substringBefore('?').trimEnd('/').ifBlank { "/" }
        val queryPart = stripped.substringAfter('?', "")
        return if (queryPart.isNotBlank()) "$pathPart?$queryPart" else pathPart
    }

    private fun currentEpochDay(): Long = System.currentTimeMillis() / MILLIS_PER_DAY
    private fun currentEpochHour(): Long = System.currentTimeMillis() / MILLIS_PER_HOUR

    companion object {
        private const val TAG = "SmartTaste"
        private const val GLOBAL_PREFS_NAME = "agy_global_taste_v1"
        private const val DEFAULT_STORAGE_KEY = "smart_taste_profile_v1"
        private const val META_STORAGE_KEY = "smart_taste_meta_v2"
        private const val VERSION_KEY = "smart_taste_version"
        private const val CURRENT_SCHEMA_VERSION = 2
        private const val CURRENT_BOOT_VERSION = 4

        const val PREF_SMART_TASTE_KEY = "pref_smart_taste_enabled"
        const val PREF_TASTE_SEED_KEY = "pref_smart_taste_seed"
        const val PREF_TASTE_RESET_KEY = "pref_smart_taste_reset"
        const val PREF_SOFT_ANCHORS_KEY = "pref_smart_taste_soft_anchors"
        const val PREF_MIN_NON_JAV_DUR_KEY = "pref_smart_taste_nonjav_min_dur"
        const val PREF_TASTE_INSIGHTS_KEY = "pref_smart_taste_insights"

        private const val DEFAULT_NON_JAV_MIN_MINUTES = 25
        private const val DEFAULT_NON_JAV_AVG_MINUTES = 28
        private const val DEFAULT_JAV_AVG_MINUTES = 120
        private const val DEFAULT_SOFT_ANCHORS_TEXT = "threesome, foursome, dp, gangbang, slut"
        private val DEFAULT_SOFT_ANCHORS = listOf("threesome", "foursome", "dp", "gangbang", "slut")

        private const val MILLIS_PER_HOUR = 3_600_000L
        private const val MILLIS_PER_DAY = 86_400_000L
        private const val BROWSE_DEDUP_WINDOW_MS = 12L * 60L * 60L * 1000L
        private const val BOUNCE_THRESHOLD_MS = 90_000L
        private const val SHOWN_TTL_HOURS = 72L

        private const val DAILY_DECAY_FACTOR = 0.96
        private const val PAIR_DECAY_FACTOR = 0.95
        private const val NEG_DECAY_FACTOR = 0.90
        private const val CONV_DECAY_FACTOR = 0.97
        private const val SHORT_TERM_HOURLY_DECAY = 0.90

        private const val MIN_WEIGHT_FLOOR = 0.25
        private const val MAX_WEIGHT = 160.0
        private const val MAX_NEG_WEIGHT = 25.0

        // Signal hierarchy weights
        private const val WEIGHT_DETAIL_OPEN = 0.75
        private const val WEIGHT_DETAIL_ENRICH = 0.90
        private const val WEIGHT_DETAIL_SHORT = 1.15
        private const val WEIGHT_BROWSE = 0.85
        private const val WEIGHT_LIBRARY = 3.20
        private const val WEIGHT_FILTER = 2.80
        private const val WEIGHT_SEARCH_SHORT = 3.20
        private const val WEIGHT_PLAY = 5.00
        private const val WEIGHT_REPEAT_PLAY_BONUS = 2.50
        private const val WEIGHT_PLAY_SHORT = 5.50
        private const val WEIGHT_SEED = 6.00

        // Empirical-Bayes shrinkage constants
        private const val K_CONCEPT_LT = 3.0
        private const val K_CONCEPT_ST = 1.8
        private const val K_ENTITY_LT = 2.5
        private const val K_ENTITY_ST = 1.5
        private const val K_PAIR = 2.5

        private val CONCEPT_DIMINISH_WEIGHTS = doubleArrayOf(1.00, 0.75, 0.55, 0.40)

        private const val MAX_SOURCES = 25
        private const val MAX_CONCEPTS = 55
        private const val MAX_SHORT_CONCEPTS = 30
        private const val MAX_SHORT_PERFORMERS = 20
        private const val MAX_SHORT_STUDIOS = 15
        private const val MAX_CONCEPT_PAIRS = 45
        private const val MAX_NEG_CONCEPTS = 25
        private const val MAX_JAV_PREFIXES = 35
        private const val MAX_FORMAT_PREFS = 10
        private const val MAX_KEYWORDS = 80
        private const val MAX_BIGRAMS = 60
        private const val MAX_TAGS = 60
        private const val MAX_PERFORMERS = 50
        private const val MAX_STUDIOS = 40
        private const val MAX_CATEGORIES = 20
        private const val MAX_WATCHED_URLS = 600
        private const val MAX_LIBRARY_KEYS = 1500
        private const val MAX_PLAYED_KEYS = 1000
        private const val MAX_RECENTLY_SHOWN = 140
        private const val MAX_ARM_STATS = 40
        private const val MAX_ENTITY_FAMILY = 80
        private const val MAX_PERSISTED_META = 120

        private val GROUP_DISCOVERY_ORDER = listOf("mmf", "gangbang", "dp", "foursome", "orgy")
        private val PROTECTED_CORE_CONCEPTS = setOf("mmf", "gangbang", "dp", "foursome", "orgy", "threesome", "slut")
        private val SECONDARY_EXPLORE_CONCEPTS = listOf("cuckold", "anal", "creampie", "milf", "interracial", "stepfamily", "cosplay", "squirt", "bdsm")
        private val ARABIC_FRIENDLY_CONCEPTS = setOf("mmf", "gangbang", "foursome", "threesome", "dp", "anal", "slut", "milf", "stepfamily", "cuckold", "creampie")

        private val JAV_SOURCES = setOf(
            "sextb",
            "supjav",
            "supjav2",
            "jable",
            "missav",
            "javgg",
            "javguru",
            "javdb",
        )
        private val ARABIC_SOURCES = setOf(
            "aflamk1",
            "sexalarab",
            "arabx",
            "arabxn",
            "sexmahali",
        )
        private val SHORT_FORM_SOURCES = setOf(
            "rule34video", "hanime", "hahomoe", "hentaimama", "hstream", "oppaistream",
            "arabshentai", "hentaiaraby", "nxxhentai",
        )

        // Expected full-scene duration priors for sources that omit card runtime
        private val DEFAULT_SOURCE_DUR_PRIOR = mapOf(
            "xmoviesforyou" to 38.0,
            "arabx" to 28.0,
            "sexalarab" to 32.0,
            "aflamk1" to 34.0,
            "arabxn" to 22.0,
            "pornhub" to 16.0,
            "xvideos" to 16.0,
            "xnxx" to 14.0,
        )

        private val BADGE_TO_SOURCE_ID = mapOf(
            "sextb" to "sextb",
            "pornhub" to "pornhub",
            "xvideos" to "xvideos",
            "xnxx" to "xnxx",
            "xmovies" to "xmoviesforyou",
            "xmoviesforyou" to "xmoviesforyou",
            "supjav" to "supjav",
            "supjav2" to "supjav",
            "jable" to "jable",
            "missav" to "missav",
            "javgg" to "javgg",
            "javguru" to "javguru",
            "aflamk1" to "aflamk1",
            "sexalarab" to "sexalarab",
            "arabx" to "arabx",
            "arabxn" to "arabxn",
            "sexmahali" to "sexmahali",
            "rule34" to "rule34video",
            "rule34video" to "rule34video",
        )

        private val KNOWN_SOURCE_NAMES = BADGE_TO_SOURCE_ID.keys + setOf("smartforyou", "smart for you", "javdb", "rouvideo")

        private val HOST_TO_SOURCE_ID = listOf(
            "sextb.net" to "sextb",
            "pornhub.com" to "pornhub",
            "xvideos.com" to "xvideos",
            "xnxx.com" to "xnxx",
            "xmoviesforyou.com" to "xmoviesforyou",
            "supjav.com" to "supjav",
            "jable.tv" to "jable",
            "missav." to "missav",
            "javgg.net" to "javgg",
            "jav.guru" to "javguru",
            "aflamk1." to "aflamk1",
            "sexalarab." to "sexalarab",
            "arabx." to "arabx",
            "arabxn." to "arabxn",
            "sexmahali." to "sexmahali",
            "rule34video." to "rule34video",
        )

        private val JAV_PREFIX_NOISE = setOf(
            "fc2", "mp4", "mkv", "avi", "hd", "fhd", "uhd", "sd", "fps", "uncen", "part", "vol", "ep", "dvd", "raw",
        )

        private val BADGE_PREFIX_REGEX = Regex("""^\[([^\]]{2,34})\]""")
        private val SQUARE_BRACKET_REGEX = Regex("""\[([^\]]{1,60})\]""")
        private val PAREN_REGEX = Regex("""\(([^)]{1,140})\)""")
        private val PURE_DURATION_OR_QUALITY_REGEX = Regex("""^(?:\d{1,3}m|\d{1,2}:\d{2}(?::\d{2})?|\d{3,4}p|4k|8k|hd|fhd|sd|60fps|vr|raw|sub|dub|eng|jp)$""")
        private val YEAR_ONLY_REGEX = Regex("""^(?:19|20)\d{2}$""")

        private val ISO_DURATION_REGEX = Regex("""(?i)\bPT(?:(\d{1,2})H)?(?:(\d{1,3})M)?(?:(\d{1,5})S)?\b""")
        private val PURE_SECONDS_REGEX = Regex("""^\d{2,5}$""")
        private val HMS_REGEX = Regex("""(?<!\d)(\d{1,2}):([0-5]\d):([0-5]\d)(?!\d)""")
        private val MS_REGEX = Regex("""(?<!\d)(\d{1,3}):([0-5]\d)(?!\d)""")
        private val HOUR_MIN_REGEX = Regex("""(?i)(?<!\d)(\d{1,2})\s*(?:h|hr|hrs|hour|hours)\s*(?:(\d{1,2})\s*(?:m|min|mins|minute|minutes))?""")
        private val MIN_ONLY_REGEX = Regex("""(?i)(?<!\d)(\d{1,3})\s*(?:mins?|minutes?|m\b|دقيقة|دقيقه|دقائق)""")

        private val SEARCH_DUR_NUM_REGEX = Regex("""(?i)(?<!\d)(\d{1,3})\s*(?:mins?|minutes?|m\b|دقيقه|دقائق)\+?""")
        private val SEARCH_LONG_WORD_REGEX = Regex("""(?i)\b(?:long|full\s*length)\b|طويل\w*|كامل\w*""")
        private val FC2_CODE_REGEX = Regex("""(?i)\bfc2[\s_-]?ppv[\s_-]?(\d{5,8})\b""")
        private val SEARCH_JAV_CODE_REGEX = Regex("""(?i)\b([a-z]{2,6})[\s_-](\d{2,5})\b|(?i)^([a-z]{3,5})(\d{3,5})$""")

        private val JAV_CODE_REGEX = Regex("""\b[a-z]{2,6}-\d{2,5}(?:-[a-z]{1,4})?\b""", RegexOption.IGNORE_CASE)
        private val JAV_BASE_CODE_REGEX = Regex("""\b([a-z]{2,6})-(\d{2,5})(?:-[a-z]{1,4})?\b""")
        private val VIEWKEY_REGEX = Regex("""viewkey=([a-z0-9]+)""")
        private val WGCZ_ID_REGEX = Regex("""/video\.([a-z0-9]+)/""")
        private val WORD_SPLIT_REGEX = Regex("""[^\p{L}\p{N}]+""")
        private val MULTI_SPACE_REGEX = Regex("""\s+""")

        // Note: all Arabic patterns below are written in normalized form (`أ إ آ -> ا`, `ة -> ه`, `ى -> ي`)
        // because `extractConcepts` and `explainCandidate` run `normalizeArabic(...)` before matching!
        private val REVERSE_GANGBANG_REGEX = Regex("""\b(?:reverse\s*gang\s*bang\w*|harem|1\s*(?:guy|man|cock|dick)\s+(?:and\s+)?[2-9]\s*(?:girls|women|teens|babes|milfs|sluts))\b""")

        private val MMF_PRIORITY_REGEX = Regex(
            """\b(?:mmf|mfm|fmm|mmmf|mmfm|mfmm|fmmm|2\s*on\s*1|2v1|3\s*on\s*1|4\s*on\s*1|5\s*on\s*1|two\s+on\s+one|(?:two|three|four|five|[2-9]|\d{2,})\s+(?:guys|men|dudes|boys|males|cocks|dicks|bbc|black\s+guys|studs|bulls|brothers|friends|husbands|hot\s+males)|both\s+(?:guys|cocks|dicks|holes)|double\s*(?:team\w*|penetration|penetrat\w*|anal|vaginal|stuffed|pound\w*)|dpdiva|dp\s*fanatics|dogfart|tag\s*team\w*|spit\s*roast\w*|spitroast\w*|sandwiched|airtight|dp|dap|dvp|sharing\s+(?:his|my|a|her|the)\s+(?:wife|girlfriend|gf|slut|bitch|mom|stepmom|sister)|shared\s+by\s+(?:two|[2-9]|three|multiple)|fucked\s+by\s+(?:two|[2-9]|three|multiple|\d{2,})|1\s*girl\s+[2-9]\s*(?:guys|men)|(?:boyfriend|husband|stepdad|father)\s+and\s+(?:his\s+|my\s+)?(?:friend|brother|buddy|son|bull))\b|ولدين\s*وبنت|رجلين\s*وامر|شابين|اتنين\s*عليها|اثنين\s*علي\s*واحد|يتقاسم\w*|زوجها\s*وصديقه|صديقها\s*وابنها|ابني\s*وزوجها|تتناك\s*من\s*(?:اثنين|اتنين|شابين|رجلين|اصدقائه|الجميع)""",
        )

        private val FFM_PENALTY_REGEX = Regex(
            """\b(?:ffm|mff|fmf|fffm|mfff|ffmf|fmff|bgg|firstbgg|boy[\s/-]*girl[\s/-]*girl|girl[\s/-]*girl[\s/-]*guy|2\s*girls\s*1\s*(?:guy|cock|dick|man)|(?:two|three|four|[2-9])\s+(?:girls|women|chicks|sluts|sisters|wives|moms|milfs|teens|babes|bitches|lesbians|beauties|hotties)|lesbian\s*threesome|girl\s+on\s+girl|harem|reverse\s*gang\s*bang\w*)\b|ولد\s*وبنتين|بنتين\s*وولد|شاب\s*وبنتين|اختين\s*مع|اختي\s*وحبيبتي|مع\s*بنتين|سحاق\s*ثلاثي""",
        )

        private val CONCEPT_PATTERNS: List<Pair<String, Regex>> = listOf(
            "mmf" to MMF_PRIORITY_REGEX,
            "threesome" to Regex("""\b(?:threesomes?|3some|3-some|3p|mmf|mfm|fmm|2\s*on\s*1|two\s+on\s+one|double\s*team\w*|sandwiched)\b|ثلاثي"""),
            "foursome" to Regex("""\b(?:foursomes?|4some|4-some|4p|ffmm|mmff|mmmf|fmmm|mfmf|fmfm|couple\s+swap|partner\s+swap|mom\s+swap|wife\s+swap|swingers?)\b|رباعي|نتبادل|تبادل\s*(?:زوجات|امهات|شركاء)"""),
            "dp" to Regex("""\b(?:dp|dap|dvp|double\s*penetration|double\s*penetrat\w*|double\s*anal|double\s*vaginal|double\s*stuffed|two\s+(?:cocks|dicks)\s+(?:in|inside)|both\s+holes|spit\s*roast\w*|spitroast\w*|airtight)\b|اختراق\s*مزدوج|دي\s*بي"""),
            "gangbang" to Regex("""\b(?:gang\s*bang\w*|gang\s*fuck\w*|ran\s+a\s+train|multiple\s+(?:men|guys|cocks|dicks)|3\s*on\s*1|4\s*on\s*1|5\s*on\s*1)\b|نيك\s*جماعي|جماعي"""),
            "slut" to Regex("""\b(?:sluts?|slutty|whores?|bitch(?:es)?|cum\s*slut|cock\s*slut|anal\s*slut|dirty\s+slut|nympho\w*|insatiable|dick\s*hungry|cock\s*hungry)\b|شرموط\w*|عاهر\w*|قحب\w*|لبوه|متناك\w*"""),
            "orgy" to Regex("""\b(?:orgy|orgies|group\s*sex|5some|5p|multi\s*partner|sex\s+party)\b|حفله\s*جنس"""),
            "creampie" to Regex("""\b(?:creampies?|cream\s*pie|nakadashi|cum\s*inside|cumming\s*inside|ejaculat\w*\s+into|internal\s+cumshot|unprotected\s+sex)\b|قذف\s*(?:داخل|بالداخل)|في\s*كسها"""),
            "milf" to Regex("""\b(?:milfs?|mature(?:\s+woman)?|married\s+woman|housewife|step\s*mom|stepmother|young\s+wife|cheating\s+wife)\b|امهات|ام\s*صديقي|زوجه\s*ابي|زوجه|ناضج"""),
            "big tits" to Regex("""\b(?:big\s*tits?|huge\s*tits?|busty|big\s*boobs?|large\s*breasts?|titty\s*fuck|titfuck|paizuri|[g-k]-?cup|plump\s*breasts?)\b|بزاز\s*كبير"""),
            "big ass" to Regex("""\b(?:big\s*ass(?:es)?|huge\s*butt|pawg|beautiful\s*butt|nice\s*ass|bubble\s*butt|phat\s*ass)\b|طيز\s*كبير"""),
            "anal" to Regex("""\b(?:anal|ass\s*fuck\w*|butt\s*fuck\w*)\b|خلفي|طيز|شرجي"""),
            "blowjob" to Regex("""\b(?:blowjobs?|deep\s*throat\w*|fellatio|face\s*fuck\w*)\b|مص"""),
            "squirt" to Regex("""\b(?:squirt(?:ing)?)\b"""),
            "lesbian" to Regex("""\b(?:lesbians?|girl\s+on\s+girl|scissoring|tribbing)\b|سحاق"""),
            "cuckold" to Regex("""\b(?:cuckold\w*|ntr|netorare|cheating|affair|adultery)\b|ديوث|خيانه|امام\s*زوجها"""),
            "stepfamily" to Regex("""\b(?:incest|step\s*family|step\s*sister|step\s*brother|step\s*daughter|step\s*father|older\s+sister|younger\s+sister)\b|محارم|زوجه\s*ابي|اختي|خالتي|عمتي|امي"""),
            "uncensored" to Regex("""\b(?:uncensored|decensored|reducing\s*mosaic|ltx(?:\s+decensored)?|uncensored\s*leaked)\b"""),
            "amateur" to Regex("""\b(?:amateurs?|homemade|fc2ppv)\b"""),
            "pov" to Regex("""\b(?:pov|subjective|first\s*person)\b"""),
            "massage" to Regex("""\b(?:massage|nuru|oil\s*massage|oiled)\b|مساج"""),
            "cosplay" to Regex("""\b(?:cosplay|maid|nurse|school\s*girl|school\s*uniform|secretary|office\s*lady|teacher|stewardess|lingerie|pantyhose|stockings)\b"""),
            "bdsm" to Regex("""\b(?:bdsm|bondage|restraint|confinement|spanking|femdom|submissive|masochist\w*|tied\s+up)\b"""),
            "hardcore" to Regex("""\b(?:hardcore|rough\s*sex|nasty)\b"""),
            "interracial" to Regex("""\b(?:interracial|bbc|black\s+man|blacked)\b"""),
            "latina" to Regex("""\b(?:latinas?)\b"""),
            "asian" to Regex("""\b(?:asians?|japanese|korean|jav)\b"""),
            "arab" to Regex("""\b(?:arab|arabic|hijab)\b|سكس\s*عربي|مصري"""),
            "ebony" to Regex("""\b(?:ebony)\b"""),
            "blonde" to Regex("""\b(?:blondes?)\b"""),
            "brunette" to Regex("""\b(?:brunettes?)\b"""),
            "redhead" to Regex("""\b(?:red\s*heads?)\b"""),
            "teen" to Regex("""\b(?:teens?|college\s*girl|college\s*student)\b"""),
            "bbw" to Regex("""\b(?:bbw|chubby|curvy|thick)\b"""),
            "slender" to Regex("""\b(?:slender|petite|skinny|slim)\b"""),
            "small tits" to Regex("""\b(?:small\s*tits?|flat\s*chest)\b"""),
            "shaved" to Regex("""\b(?:shaved(?:\s+pussy)?)\b"""),
            "feet" to Regex("""\b(?:feet|foot\s*fetish|footjob)\b"""),
            "handjob" to Regex("""\b(?:handjobs?)\b"""),
            "facial" to Regex("""\b(?:facials?|bukkake|cumshot|swallow(?:ing)?)\b"""),
            "cowgirl" to Regex("""\b(?:cowgirl|reverse\s*cowgirl|riding)\b"""),
            "doggy style" to Regex("""\b(?:doggy\s*style|doggystyle)\b"""),
            "69" to Regex("""\b69\b"""),
            "masturbation" to Regex("""\b(?:masturbat\w*|solo\s*female|fingering|sex\s*toys?|vibrator|dildo)\b"""),
            "public" to Regex("""\b(?:public|outdoor|voyeur|flashing)\b"""),
            "hentai" to Regex("""\b(?:hentai|anime\s*porn|3d\s*hentai|rule34)\b"""),
            "english subtitle" to Regex("""\b(?:english\s*sub(?:title)?s?|eng\s*sub)\b"""),
        )

        private val ARABIC_TRANSLITERATIONS = linkedMapOf(
            "ميا خليفه" to "mia khalifa",
            "انجيلا وايت" to "angela white",
            "لانا رودس" to "lana rhodes",
            "ريلي ريد" to "riley reid",
            "الكسيس تكساس" to "alexis texas",
            "ساشا جراي" to "sasha grey",
            "ابيللا دانجر" to "abella danger",
            "ابييلا دانجر" to "abella danger",
            "ليزا ان" to "lisa ann",
            "رومي رين" to "romi rain",
            "بليك بلوسوم" to "blake blossom",
            "لونا لوكس" to "luna luxe",
            "ايدرا فوكس" to "aidra fox",
            "ميا مالوكوفا" to "mia malkova",
            "ميا مالكوفا" to "mia malkova",
            "بلاكيد" to "blacked",
            "برازرز" to "brazzers",
            "دوجفارت" to "dogfart",
            "جولز جوردان" to "jules jordan",
            "دي بي ديفا" to "dpdiva",
            "دي بي" to "dp",
            "جانج بانج" to "gangbang",
            "تريسم" to "threesome",
            "فورسم" to "foursome",
            "كريمباي" to "creampie",
            "هنتاي" to "hentai",
            "انال" to "anal",
            "ميلف" to "milf",
        )

        private val FORMAT_ONLY_CONCEPTS = setOf("uncensored", "english subtitle")

        private val CONCEPT_SPECIFICITY = mapOf(
            "mmf" to 2.15,
            "gangbang" to 2.00,
            "foursome" to 1.95,
            "dp" to 1.95,
            "orgy" to 1.85,
            "threesome" to 1.75,
            "slut" to 1.65,
            "cuckold" to 1.55,
            "anal" to 1.50,
            "lesbian" to 1.50,
            "bdsm" to 1.50,
            "stepfamily" to 1.45,
            "squirt" to 1.45,
            "massage" to 1.45,
            "interracial" to 1.45,
            "cosplay" to 1.35,
            "feet" to 1.45,
            "public" to 1.40,
            "hentai" to 1.45,
            "arab" to 1.45,
            "pov" to 1.25,
            "milf" to 1.15,
            "creampie" to 1.05,
            "big tits" to 0.70,
            "big ass" to 0.70,
            "hardcore" to 0.62,
            "blowjob" to 0.68,
            "masturbation" to 0.68,
            "amateur" to 0.74,
            "asian" to 0.62,
            "facial" to 0.74,
        )

        private val GENERIC_TAG_STOPWORDS = setOf(
            "all", "any", "hd", "sd", "video", "videos", "porn", "sex", "jav", "verified",
            "exclusive", "hd porn", "60fps", "closed captions", "featured", "single work", "solo work",
            "سكس", "مترجم", "مترجمه", "نيك", "افلام", "فيديو", "كامل",
        )

        // Includes normalized Arabic boilerplate stopwords (`سكس`, `مترجم`, `نيك`, `فيلم`, `كامل`, etc.)
        private val TITLE_STOPWORDS = setOf(
            // English
            "the", "and", "for", "with", "that", "this", "from", "your", "you", "her", "his", "she",
            "him", "are", "was", "were", "have", "has", "had", "not", "but", "what", "all", "can",
            "out", "who", "get", "gets", "got", "when", "will", "just", "into", "over", "after",
            "before", "while", "until", "about", "there", "their", "they", "them", "our", "its",
            "one", "two", "three", "first", "time", "part", "full", "video", "videos", "movie", "watch",
            "free", "online", "new", "best", "top", "very", "more", "most", "much", "make", "makes",
            "made", "take", "takes", "want", "wants", "like", "love", "day", "night", "min", "mins",
            "minutes", "seconds", "hours", "hour", "year", "years", "vol", "edition", "special",
            "version", "uncut", "official", "real", "sex", "porn", "fuck", "fucking", "fucked",
            "being", "been", "does", "did", "how", "why", "where", "than", "then", "too", "only",
            "even", "still", "back", "down", "here", "such", "way", "own", "man", "men", "woman",
            "girl", "girls", "guy", "guys", "whom", "whose", "which", "would", "could", "should",
            "because", "through", "during", "without", "again", "every", "never", "always",
            "having", "doing", "going", "come", "comes", "came", "let", "lets", "give", "gives",
            "gave", "keep", "keeps", "kept", "put", "puts", "see", "sees", "saw", "look", "looks",
            "feel", "feels", "felt", "good", "great", "super", "ultra", "mega", "hot", "sexy",
            "cute", "nice", "big", "little", "old", "young", "pornhub", "sextb", "xvideos", "xnxx",
            "arabx", "sexalarab", "aflamk1", "supjav", "jable", "missav", "javgg", "javguru",
            "xmovies", "xmoviesforyou", "com", "www", "http", "https", "mp4", "hls", "1080p",
            "720p", "480p", "4k", "60fps", "hd", "sd", "morning", "fight", "fighting", "secret",
            "room", "body", "really", "turned", "ended", "couldn", "cannot", "finally",
            "completely", "continuously",
            // Normalized Arabic boilerplate stopwords
            "سكس", "مترجم", "مترجمه", "نيك", "فيلم", "افلام", "فيديو", "فيديوهات", "كامل", "كامله",
            "جديد", "جديده", "حصري", "حصريه", "مثير", "مثيره", "ساخن", "ساخنه", "عربي", "عربيه",
            "مشاهده", "اونلاين", "مقطع", "مقاطع", "بدون", "حذف", "بجوده", "عاليه", "علي", "من",
            "مع", "عن", "هذا", "هذه", "التي", "الذي", "الي", "كان", "كانت", "بعد", "قبل", "حتي",
            "جدا", "قوي", "قويه", "حلو", "حلوه", "اجنبي", "اجنبيه", "كبير", "كبيره", "صغير",
        )
    }
}
