package eu.kanade.tachiyomi.extension.en.toonkotsu

import android.text.InputType
import android.util.Base64
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.lib.chapterpolicy.ChapterAdapter
import keiyoushi.lib.chapterpolicy.ChapterPolicy
import keiyoushi.lib.chapterpolicy.ChapterSelection
import keiyoushi.lib.chapterpolicy.ClusterStickyConfig
import keiyoushi.lib.chapterpolicy.deduplicateClusters
import keiyoushi.lib.chapterpolicy.filterCopies
import keiyoushi.lib.chapterpolicy.filterOnePerChapter
import keiyoushi.lib.chapterpolicy.filterOnePerGroup
import keiyoushi.lib.chapterpolicy.formatChapterLabels
import keiyoushi.lib.chapterpolicy.selectPicks
import keiyoushi.lib.selexpr.CompiledRulesCache
import keiyoushi.lib.selexpr.Rules
import keiyoushi.lib.selexpr.SelExprException
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.aesCtr
import keiyoushi.utils.aesDecrypt
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.getTurnstileToken
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonElement
import keiyoushi.utils.toJsonRequestBody
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.buffer
import kotlin.math.ceil
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Toonkotsu :
    KeiSource(),
    ConfigurableSource {
    private val preferences by getPreferencesLazy {
        if (contains(PREF_DEDUPLICATE_CHAPTERS)) {
            val editor = edit().remove(PREF_DEDUPLICATE_CHAPTERS)
            if (getBoolean(PREF_DEDUPLICATE_CHAPTERS, false)) editor.putString(PREF_CHAPTER_LIST, ONE_PER_CHAPTER)
            editor.apply()
        }
    }

    private val chapterRulesCache = CompiledRulesCache(CHAPTER_RULE_VARIABLES)

    private val showAdult get() = preferences.getBoolean(PREF_ADULT, false)

    private val showSpoilerTags get() = preferences.getBoolean(PREF_SPOILER_TAGS, false)

    override val supportsFilterFetching = true

    override val supportsRelatedMangas = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(::decryptImage)
        .rateLimit(1, 2.seconds) { it.pathSegments.take(3) == listOf("api", "manga", "chapter") }

    override suspend fun getPopularManga(page: Int): MangasPage = browse(page, "popular")

    // The site's "Latest Updates" feed, one item per uploaded chapter
    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val url = "$baseUrl/cdn/v1/latest".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", "70")
            if (!showAdult) addQueryParameter("sfw", "1")
            applyContentPreferences()
        }.build()
        val data = client.get(url, Fetch.XHR).parseAs<LatestDto>()
        val mangas = data.items.map { it.series }.distinctBy { it.hid }.map { it.toSManga(baseUrl, showSpoilerTags) }
        return MangasPage(mangas, data.hasNextPage)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage = browse(page, "relevance") {
        if (query.isNotBlank()) addQueryParameter("q", query.trim())
        val included = mutableListOf<String>()
        val excluded = mutableListOf<String>()
        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> {
                    setQueryParameter("sort", filter.value)
                    setQueryParameter("order", filter.order)
                }
                is SelectFilter -> if (filter.value.isNotEmpty()) setQueryParameter(filter.param, filter.value)
                is CheckBoxGroup -> filter.values.takeIf { it.isNotEmpty() }?.let { addQueryParameter(filter.param, it.joinToString(",")) }
                is TagGroup -> filter.state.forEach {
                    if (it.isIncluded()) included += it.name
                    if (it.isExcluded()) excluded += it.name
                }
                is NumberFilter -> filter.state.trim().toIntOrNull()?.let { addQueryParameter(filter.param, it.toString()) }
                else -> {}
            }
        }
        if (included.isNotEmpty()) addQueryParameter("genres", included.joinToString(","))
        if (excluded.isNotEmpty()) addQueryParameter("exclude", excluded.joinToString(","))
    }

    private suspend fun browse(page: Int, sort: String, params: HttpUrl.Builder.() -> Unit = {}): MangasPage {
        val url = "$baseUrl/cdn/v1/browse".toHttpUrl().newBuilder().apply {
            addQueryParameter("sort", sort)
            addQueryParameter("order", "desc")
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", "42")
            if (!showAdult) addQueryParameter("sfw", "1")
            params()
            applyContentPreferences()
        }.build()
        val data = client.get(url, Fetch.XHR).parseAs<BrowseDto>()
        return MangasPage(data.items.map { it.toSManga(baseUrl, showSpoilerTags) }, data.hasNextPage)
    }

    // Like the site's own language and tag settings: a search's own language wins, excluded tags add up and match any
    private fun HttpUrl.Builder.applyContentPreferences() {
        val current = build()
        val languages = preferences.getStringSet(PREF_LANGUAGES, emptySet())!!
        if (current.queryParameter("originalLanguage") == null && languages.isNotEmpty()) {
            addQueryParameter("originalLanguage", languages.sorted().joinToString(","))
        }
        val excludedTags = commaList(PREF_EXCLUDED_TAGS, "")
        if (excludedTags.isNotEmpty()) {
            val excluded = current.queryParameter("exclude")?.split(',').orEmpty() + excludedTags
            setQueryParameter("exclude", excluded.distinct().joinToString(","))
            setQueryParameter("excludeMode", "any")
        }
    }

    override suspend fun getMangasByUrl(url: HttpUrl, page: Int): MangasPage {
        if (!url.isSiteUrl()) return MangasPage(emptyList(), false)
        val name = url.pathSegments.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return super.getMangasByUrl(url, page)
        return when (url.pathSegments.first()) {
            "author" -> browse(page, "year") { addQueryParameter("author", name) }
            "tag" -> browse(page, "score") { addQueryParameter("genres", name) }
            "year" -> browse(page, "score") { addQueryParameter("year", name) }
            "group" -> {
                val groupUrl = "$baseUrl/cdn/v1/groups".toHttpUrl().newBuilder().apply {
                    addPathSegment(name)
                    addQueryParameter("page", page.toString())
                    addQueryParameter("limit", "42")
                    if (!showAdult) addQueryParameter("sfw", "1")
                }.build()
                val data = client.get(groupUrl, Fetch.XHR).parseAs<GroupPageDto>()
                MangasPage(data.items.map { it.toSManga(baseUrl, showSpoilerTags) }, data.hasNextPage)
            }
            else -> super.getMangasByUrl(url, page)
        }
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (!url.isSiteUrl() || url.pathSegments.firstOrNull() != "title") return null
        val hid = url.pathSegments.getOrNull(1)?.let { HID_REGEX.find(it) }?.value ?: return null
        val manga = SManga.create().apply { this.url = "/title/$hid" }
        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga
    }

    private fun HttpUrl.isSiteUrl() = host.removePrefix("www.") == baseUrl.toHttpUrl().host.removePrefix("www.")

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = coroutineScope {
        val hid = getMangaUrl(manga).toHttpUrl().pathSegments[1]
        val mangabaka = if (fetchDetails) async { fetchMangabaka(hid) } else null
        val englishCovers = preferences.getBoolean(PREF_ENGLISH_COVERS, false)
        val covers = if (fetchDetails && englishCovers) async { fetchCovers(hid) } else null
        val data = client.get("$baseUrl/cdn/v1/series/$hid", Fetch.XHR).parseAs<SeriesResponse>()
        // Without details the description stays null, which the app keeps as stored
        val details = mangabaka?.let { data.series.toSMangaDetails(baseUrl, showSpoilerTags, showAdult, it.await()) }
            ?: data.series.toSManga(baseUrl, showSpoilerTags)
        // Null keeps the stored cover on a chapters-only refresh
        if (englishCovers && !data.series.isEnglishOriginal) {
            details.thumbnail_url = covers?.await()?.earliestEnglishUrl(baseUrl) ?: details.thumbnail_url.takeIf { fetchDetails }
        }
        val mode = preferences.getString(PREF_CHAPTER_LIST, ONE_PER_GROUP)!!
        val preferredSources = commaList(PREF_PREFERRED_SOURCES, "")
        val preferredGroups = commaList(PREF_PREFERRED_GROUPS, DEFAULT_PREFERRED_GROUPS)
        val rules = chapterRules()?.specialize(
            ruleConstants(data.series, preferredSources, preferredGroups),
        )
        // One per chapter ranks by likes, and so may scoring rules; either may need the extra request
        val mayNeedLikes = mode == ONE_PER_CHAPTER || rules?.policyDependsOn("likes") == true
        val updatedChapters = if (fetchChapters || !mayNeedLikes) {
            chapterList(data, manga.url, rules, preferredSources, preferredGroups)
        } else {
            chapters
        }
        SMangaUpdate(details, updatedChapters)
    }

    // The site's Covers tab
    private suspend fun fetchCovers(hid: String): CoversDto = client.get("$baseUrl/cdn/v1/series/$hid/covers", Fetch.XHR).parseAs()

    // The site's Details tab and External Links; `{"available":false}` when it has none
    private suspend fun fetchMangabaka(hid: String): MangabakaDto = client.get("$baseUrl/api/v1/series/$hid/mangabaka", Fetch.XHR).parseAs()

    private suspend fun chapterList(
        data: SeriesResponse,
        mangaUrl: String,
        rules: Rules?,
        preferredSources: List<String>,
        preferredGroups: List<String>,
    ): List<SChapter> {
        val allUploads = data.chapters.flatMap { it.withAlts() }
        // The site splits rows by volume when 3+ chapter numbers span several volumes
        val byVolume = allUploads.filter { it.number != null && it.numericVolume != null }
            .groupBy({ it.number }, { it.numericVolume })
            .count { (_, volumes) -> volumes.distinct().size > 1 } >= 3
        val mode = preferences.getString(PREF_CHAPTER_LIST, ONE_PER_GROUP)!!
        val sourceRank: (ChapterDto) -> Int? = { upload ->
            ChapterSelection.preferredRank(preferredSources) { upload.isFromSource(it) }
        }
        val groupRank: (ChapterDto) -> Int? = { upload ->
            ChapterSelection.preferredRank(preferredGroups) { upload.isFromGroup(it) }
        }
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val eligibleUploads = allUploads
        // Rules reading likes always need the extra request; exact results beat interval approximations
        val policy = chapterPolicy(sourceRank, groupRank)
        val forceLikes = rules == null && mode == ONE_PER_CHAPTER
        val report = policy.evaluateAsync(
            items = eligibleUploads,
            rules = rules,
            nowMillis = nowMs,
            fetchLikes = { fetchLikes(data.series.id) },
            forceLikes = forceLikes,
        )
        val visibleUploads = report.visible
        // One upload per row, in the site's order; preferred sources sit where the site's own preferred source does
        val picks = selectPicks(
            uploads = visibleUploads,
            scores = if (rules == null) null else report.scores,
            partial = { it.partial },
            isAlt = { it.parentId != null },
            rowKey = { it.row(byVolume) },
            sourceRank = sourceRank,
        )
        val policyDedupKeys = report.dedupKeys
        val winnerComparator by lazy(LazyThreadSafetyMode.NONE) {
            chapterRuleWinnerComparator(
                score = if (rules == null) {
                    { 0.0 }
                } else {
                    { upload -> report.scores.getValue(upload) }
                },
                preferredGroups = preferredGroups,
                likes = report.likes.orEmpty(),
            )
        }
        val chapterList = if (policyDedupKeys != null) {
            val stickyMargins = report.dedupStickyMargins
            val stickyConfig = if (stickyMargins != null) {
                ClusterStickyConfig<ChapterDto>(
                    scoreOf = { if (rules == null) 0.0 else report.scores.getValue(it) },
                    groupOf = { it.groupName },
                    marginOf = { stickyMargins[it] },
                    orderKeyOf = { it.number },
                    volumeOrderKeyOf = { if (report.hasVolumeCollision) it.numericVolume else null },
                    dwellOf = { report.dedupStickyDwell?.get(it) },
                )
            } else {
                null
            }
            deduplicateClusters(
                items = visibleUploads,
                keyOf = { upload ->
                    if (upload in policyDedupKeys) {
                        policyDedupKeys[upload] ?: upload.row(report.hasVolumeCollision, byGroup = false)
                    } else {
                        null
                    }
                },
                winnerComparator = winnerComparator,
                unitOf = { upload -> report.dedupUnits?.get(upload) },
                sticky = stickyConfig,
                unitScoreOf = report.unitScoreEvaluator,
            )
        } else {
            when (mode) {
                ONE_PER_GROUP -> {
                    // The site hides a partial-only row when another group has the full chapter
                    filterOnePerGroup(visibleUploads, picks, { it.row(byVolume, byGroup = false) }, { it.partial })
                }
                ONE_PER_CHAPTER -> {
                    filterOnePerChapter(visibleUploads, picks, { it.row(byVolume, byGroup = false) }, winnerComparator)
                }
                else -> {
                    filterCopies(visibleUploads, picks, { it.row(byVolume, byGroup = false) }, { it.sizeMb }, { upload, kept -> upload.isCopyOf(kept) })
                }
            }
        }
        val nameFormat = preferences.getString(PREF_CHAPTER_NAMES, NAME_LABEL)!!
        val labelTemplate = preferences.getString(PREF_TITLE_LABELS, DEFAULT_TITLE_LABELS).orEmpty()
        return chapterList.map { upload ->
            val labelSuffix = report.labels[upload]
                ?.let { formatChapterLabels(labelTemplate, it) }
                .orEmpty()
            upload.toSChapter(mangaUrl, withSourceCode = upload !in picks, nameFormat, labelSuffix)
        }
    }

    private fun chapterPolicy(
        sourceRank: (ChapterDto) -> Int?,
        groupRank: (ChapterDto) -> Int?,
    ): ChapterPolicy<ChapterDto> = ChapterPolicy(CHAPTER_RULE_VARIABLES, chapterAdapter(sourceRank, groupRank))

    private fun chapterAdapter(
        sourceRank: (ChapterDto) -> Int?,
        groupRank: (ChapterDto) -> Int?,
    ): ChapterAdapter<ChapterDto> = ChapterAdapter(
        id = { it.id.toString() },
        number = { it.number },
        volume = { it.numericVolume?.toString() },
        group = { it.groupName },
        pages = { it.pageCount },
        isPartial = { it.partial },
        uploadedAtMillis = { it.uploadedAt },
        bindFields = { upload, bind ->
            bind("group", upload.groupName)
            bind("scanlator", upload.groupName)
            bind("slug", upload.groupSlug)
            bind("source", upload.sourceCode)
            bind("partial", upload.partial)
            bind("isAlt", upload.parentId != null)
            bind("isVolume", false)
            bind("size", upload.sizeMb)
            bind("pages", upload.pageCount)
            bind("width", upload.pixelWidth)
            bind("number", upload.number)
            bind("volume", upload.numericVolume)
            bind("chapter", upload.chapterLabel)
            bind("sourceRank", sourceRank(upload))
            bind("groupRank", groupRank(upload))
        },
        sizeMb = { it.sizeMb },
        widthPx = { it.pixelWidth },
    )

    private fun chapterRules(): Rules? = preferences.getString(PREF_CHAPTER_RULES, DEFAULT_CHAPTER_RULES)
        ?.takeIf { it.isNotBlank() }
        ?.let(chapterRulesCache::getOrCompile)

    private fun ruleConstants(
        series: SeriesDto,
        preferredSources: List<String>,
        preferredGroups: List<String>,
    ): Map<String, Any?> = buildMap {
        putAll(series.scoringContext(showSpoilerTags))
        put("preferredSources", preferredSources)
        put("preferredGroups", preferredGroups)
        put("preferredScanlators", preferredGroups)
    }

    private suspend fun fetchLikes(seriesId: Long): Map<String, Int> {
        val url = "$baseUrl/api/manga/chapter-likes".toHttpUrl().newBuilder()
            .addQueryParameter("seriesId", seriesId.toString())
            .build()
        return client.get(url, Fetch.XHR).parseAs<LikesDto>().counts
    }

    private fun commaList(key: String, default: String) = preferences.getString(key, default).orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)

    override suspend fun fetchRelatedMangaList(manga: SManga): List<SManga> {
        val hid = getMangaUrl(manga).toHttpUrl().pathSegments[1]
        return client.get("$baseUrl/cdn/v1/series/$hid", Fetch.XHR).parseAs<SeriesResponse>().recs.map { it.toSManga(baseUrl, showSpoilerTags) }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = getChapterUrl(chapter)
        val id = chapterUrl.toHttpUrl().pathSegments.last()
        return fetchChapter(id, chapterUrl).chapter.pages.mapIndexed { index, page ->
            Page(index, imageUrl = "$baseUrl${page.src}#${page.key}.${page.nonce}")
        }
    }

    private val unlockMutex = Mutex()

    @Volatile
    private var unlocks = 0

    private suspend fun fetchChapter(id: String, chapterUrl: String, unlocked: Boolean = false): ChapterResponse {
        val unlocksBefore = unlocks
        val response = client.get("$baseUrl/api/manga/chapter/$id", Fetch.XHR.from(chapterUrl), ensureSuccess = false)
        if (response.isSuccessful) return response.parseAs()
        if (response.code != 429 || response.body.contentType()?.subtype != "json") {
            response.close()
            throw HttpException(response.code)
        }
        val limit = response.parseAs<LimitDto>()
        if (unlocked || limit.code != "manga-limit" || limit.reason != "verify") {
            val wait = limit.retryAfterSec?.takeIf { it > 0 }?.seconds
            throw Exception(listOfNotNull(limit.error ?: "HTTP 429", wait?.let(::backIn)).joinToString(" "))
        }
        unlock(chapterUrl, unlocksBefore)
        return fetchChapter(id, chapterUrl, unlocked = true)
    }

    // Site reader's "Reading Paused" countdown
    private fun backIn(wait: Duration) = if (wait >= 1.hours) "Back in ${ceil(wait / 1.hours).toInt()} h." else "Back in ${ceil(wait / 1.minutes).toInt()} min."

    // Site's "Confirm you're human" reader check
    private suspend fun unlock(chapterUrl: String, unlocksBefore: Int) = unlockMutex.withLock {
        if (unlocks == unlocksBefore) {
            val token = getTurnstileToken(url = chapterUrl, siteKey = TURNSTILE_SITE_KEY)
            client.post("$baseUrl/api/manga/unlock", fetch = Fetch.XHR, body = UnlockBody(token).toJsonRequestBody()).close()
            unlocks++
        }
    }

    private fun decryptImage(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val fragment = request.url.fragment
        if (fragment == null || !request.url.encodedPath.startsWith("/cdn/e/")) return chain.proceed(request)

        val response = chain.proceed(request)
        if (!response.isSuccessful) return response

        val key = Base64.decode(fragment.substringBefore("."), Base64.URL_SAFE)
        val nonce = Base64.decode(fragment.substringAfter("."), Base64.URL_SAFE)
        val body = response.body.source().aesDecrypt(aesCtr(key, nonce.copyOf(16))).buffer()
            .asResponseBody(response.body.contentType(), response.body.contentLength())
        return response.newBuilder().body(body).build()
    }

    override suspend fun fetchFilterData(): JsonElement = client.get("$baseUrl/cdn/v1/facets?sfw=0", Fetch.XHR).parseAs<FacetsDto>().toJsonElement()

    override fun getFilterList(data: JsonElement?): FilterList {
        val facets = data?.parseAs<FacetsDto>()
        val tags = facets?.genres.orEmpty()
            .filterNot { tag ->
                when {
                    tag.name in HIDDEN_TAGS -> true
                    showAdult -> false
                    else -> tag.isAdult || tag.name in ADULT_TAGS
                }
            }
        val (themes, genres) = tags.partition { it.category != null }
        return FilterList(
            listOfNotNull(
                SortFilter(),
                facets?.let { TypeFilter(it.types.map(FacetDto::name)) },
                StatusFilter(),
                DemographicFilter(),
                CountryFilter(),
                facets?.let { GenreFilter(genres.map(FacetDto::name)) },
                facets?.let { ThemeFilter(themes.map(FacetDto::name)) },
                facets?.let { GenreModeFilter() },
                facets?.let { ExcludeModeFilter() },
                NumberFilter("Year from", "yearFrom"),
                NumberFilter("Year to", "yearTo"),
                NumberFilter("Chapters from", "chaptersMin"),
                NumberFilter("Chapters to", "chaptersMax"),
            ),
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        // Chapter policy
        ListPreference(screen.context).apply {
            key = PREF_CHAPTER_LIST
            title = "Chapter list"
            entries = arrayOf("All versions, like the site's version picker", "One per group, like the site's list", "One per chapter")
            entryValues = arrayOf(ALL_UPLOADS, ONE_PER_GROUP, ONE_PER_CHAPTER)
            summary = "%s"
            setDefaultValue(ONE_PER_GROUP)
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_CHAPTER_RULES
            title = "Chapter scoring rules"
            summary = "The whole chapter policy, one rule per line: `score:`, `unitScore:`, `hide:`, `keep:`, `dedup:`, `dedupKey:`, `dedupUnit:`, `dedupSticky:`, " +
                "`candidate:`, `label '<Text>':`, `tier(<points>):`, `veto(<points>):`, `<points>:` or `let <name> =` followed by an expression. " +
                "Supports `when (...) { ... } else { ... }`, views (`series`, `bucket`, `sameNumber`, `sameGroup`, `sameBucketGroup`, `bucketAt`, `window`, `unit`, `slot`) with aggregates (`count`, `any`, `all`, `sum`, `avg`, `median`, `minOf`, `maxOf`, `distinctCount`), `extract`, `extractNum`, `toNum`."
            dialogTitle = "Chapter scoring rules"
            dialogMessage = """
                Available values:
                Uploads: group, scanlator, slug, source, partial, isAlt, isVolume, size, pages, width, number, volume, ageDays, likes, chapter
                Series: title, seriesSlug, genres, year, type, originalLanguage, status
                Series baselines: seriesChapterCount, seriesMedianPages, seriesMedianWidth, seriesMedianMbPerPage, groupChapters
                Preferences: preferredSources, preferredGroups, preferredScanlators
                Ranks: sourceRank, groupRank (0-based when matched, null otherwise)
                Bucket facts: isDecimal, parts, bucketParts, fullExists, fullSameGroup, fullExistsAnyVolume, fullPages, fullSameGroupPages, sameGroupIntegerPages, decimalPagesSum, bucketDecimalPagesSum, isCleanBody, isBucketCleanBody, hasVolumeCollision, sameNumberCount, sameNumberGroups, hasPrevChapter, hasNextChapter
            """.trimIndent()
            setDefaultValue(DEFAULT_CHAPTER_RULES)
            setOnBindEditTextListener { editText ->
                editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                editText.setLines(8)
            }
            setOnPreferenceChangeListener { _, newValue ->
                val source = newValue as? String ?: ""
                try {
                    chapterRulesCache.clear()
                    if (source.isNotBlank()) chapterRulesCache.getOrCompile(source)
                    true
                } catch (e: SelExprException) {
                    Toast.makeText(screen.context, e.message, Toast.LENGTH_LONG).show()
                    false
                }
            }
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_TITLE_LABELS
            title = "Chapter title labels"
            summary = "Adds text to chapter titles from matching `label '<Text>': <expression>` lines in the scoring rules. " +
                "The template may use {labels} for the matched label texts (space-separated), e.g. '[{labels}]'. " +
                "Leave the template empty to keep titles untouched"
            dialogTitle = "Chapter title labels"
            setDefaultValue(DEFAULT_TITLE_LABELS)
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_PREFERRED_GROUPS
            title = "Preferred groups"
            summary = "Group names, comma-separated. Feeds the groupRank and preferredGroups values in the rules; " +
                "One per chapter shows the first listed group that has a complete upload. " +
                "Default: $DEFAULT_PREFERRED_GROUPS, the site's official releases"
            dialogTitle = "Preferred groups"
            setDefaultValue(DEFAULT_PREFERRED_GROUPS)
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_PREFERRED_SOURCES
            title = "Preferred sources"
            summary = "Source codes, comma-separated, as shown in parentheses in All versions. " +
                "Feeds the sourceRank and preferredSources values in the rules"
            dialogTitle = "Preferred sources"
            setDefaultValue("")
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_CHAPTER_NAMES
            title = "Chapter names"
            entries = arrayOf(
                "As on the site (e.g. 'Chapter 25', 'Finale')",
                "With volume (e.g. 'Vol.3 Chapter 25', 'Vol.3 Finale')",
                "With volume and number (e.g. 'Vol.3 Chapter 25', 'Vol.3 Ch.26 Finale')",
            )
            entryValues = arrayOf(NAME_LABEL, NAME_VOLUME, NAME_VOLUME_NUMBER)
            summary = "%s"
            setDefaultValue(NAME_LABEL)
        }.let(screen::addPreference)

        // Browsing
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ADULT
            title = "Show 18+ content"
            summary = "Same as the 18+ option in the site's content rating menu"
            setDefaultValue(false)
        }.let(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_LANGUAGES
            title = "Original languages"
            summary = "Only show titles from these countries in Popular, Latest and search, like the site's language setting. None selected shows all"
            entries = arrayOf("Japan", "Korea", "China", "Western")
            entryValues = arrayOf("ja", "ko", "zh", "en")
            setDefaultValue(emptySet<String>())
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_EXCLUDED_TAGS
            title = "Excluded tags"
            summary = "Tag names, comma-separated, as in the genre filter. Titles with any of them are left out of Popular, Latest and search, like the site's tag setting"
            dialogTitle = "Excluded tags"
            setDefaultValue("")
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SPOILER_TAGS
            title = "Show spoiler tags"
            summary = "Include tags the site marks as spoilers in the genres"
            setDefaultValue(false)
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ENGLISH_COVERS
            title = "Prefer English covers"
            summary = "From the site's Covers tab"
            setDefaultValue(false)
        }.let(screen::addPreference)
    }

    companion object {
        private const val PREF_ADULT = "show_hentai"
        private const val PREF_DEDUPLICATE_CHAPTERS = "pref_deduplicate_chapters"
        private const val PREF_SPOILER_TAGS = "pref_spoiler_tags"
        private const val PREF_CHAPTER_NAMES = "pref_chapter_names"
        private const val PREF_LANGUAGES = "pref_original_languages"
        private const val PREF_EXCLUDED_TAGS = "pref_excluded_tags"
        private const val PREF_CHAPTER_LIST = "pref_chapter_list"
        private const val PREF_PREFERRED_SOURCES = "pref_preferred_sources"
        private const val PREF_PREFERRED_GROUPS = "pref_preferred_groups"
        private const val PREF_ENGLISH_COVERS = "pref_english_covers"
        private const val PREF_CHAPTER_RULES = "pref_chapter_rules"
        private const val PREF_TITLE_LABELS = "pref_chapter_title_labels"
        private const val DEFAULT_TITLE_LABELS = "[{labels}]"
        private const val DEFAULT_PREFERRED_GROUPS = "Official"
        private const val ALL_UPLOADS = "all"
        private const val ONE_PER_GROUP = "group"
        private const val ONE_PER_CHAPTER = "chapter"
        private const val TURNSTILE_SITE_KEY = "0x4AAAAAAFQpQeG5qpmLQtf9"
        private val HID_REGEX = Regex("""^[a-z][0-9a-z]{4}(?=-|$)""")
    }
}
