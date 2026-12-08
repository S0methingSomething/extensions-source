package eu.kanade.tachiyomi.extension.all.mangadotnet

import keiyoushi.lib.chapterpolicy.ChapterAdapter
import keiyoushi.lib.chapterpolicy.ChapterPolicy
import keiyoushi.lib.chapterpolicy.ChapterSelection
import keiyoushi.lib.chapterpolicy.ClusterStickyConfig
import keiyoushi.lib.chapterpolicy.PolicyResult
import keiyoushi.lib.chapterpolicy.STANDARD_CHAPTER_RULE_VARIABLES
import keiyoushi.lib.chapterpolicy.deduplicateClusters
import keiyoushi.lib.chapterpolicy.formatChapterLabels
import keiyoushi.lib.selexpr.Rules
import keiyoushi.lib.selexpr.VariableType
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.utils.toJsonString
import kotlin.time.Clock
import kotlin.time.Instant

internal const val DEFAULT_PREFERRED_SCANLATORS =
    "VIZ Media, VIZ Manga, MANGA Plus, MangaPlus, Official, WebToon, Tapas, Lezhin, " +
        "MangaDex, K Manga, KManga, Manga UP, MangaUP, Seven Seas Entertainment, Emaqi, " +
        "INKR, Kodansha USA, Kodansha Comics, Kadokawa, MangaPlaza, Comikey"

internal val CHAPTER_RULE_VARIABLES: Map<String, VariableType> = STANDARD_CHAPTER_RULE_VARIABLES

private val DEFAULT_SERIES_CONSTANTS: Map<String, Any?> = mapOf(
    "genres" to emptyList<String>(),
    "type" to null,
    "year" to null,
    "originalLanguage" to null,
    "status" to null,
    "seriesSlug" to null,
)

class MangaDotUpload(
    val id: String,
    val source: String,
    val isVolume: Boolean,
    val number: Float?,
    val volume: Float?,
    val displayName: String,
    val groupNames: List<String>,
    val uploadedAtMillis: Long,
    val pageCount: Int?,
) {
    val scanlatorDisplay: String? = groupNames.takeIf { it.isNotEmpty() }?.joinToString(" • ")

    // Values.COLLABORATION_SEPARATORS splits on '&' (not '•'), so join co-uploaders
    // with '&' for SelExpr's hasGroup() while keeping '•' for UI display.
    val groupExpressionValue: String? = groupNames.takeIf { it.isNotEmpty() }?.joinToString(" & ")

    val volumeKey: String? = volume?.toDouble()?.toString()?.removeSuffix(".0")

    fun matchesGroup(needle: String): Boolean = groupNames.any { it.equals(needle, ignoreCase = true) } ||
        scanlatorDisplay?.equals(needle, ignoreCase = true) == true

    fun toSChapter(
        labelSuffix: String = "",
        chapterFactory: () -> SChapter = { SChapter("", "") },
    ): SChapter = chapterFactory().apply {
        url = ChapterUrl(id, source, isVolume).toJsonString()
        name = if (labelSuffix.isEmpty()) displayName else "$displayName $labelSuffix"
        chapterNumber = if (isVolume) 0f else number ?: 0f
        scanlator = scanlatorDisplay
        dateUpload = uploadedAtMillis
    }
}

internal fun seriesScoringContext(manga: SManga): Map<String, Any?> {
    val genres = manga.genre?.split(',')?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
    val inferredType = genres.firstOrNull { it in SERIES_TYPES }
    val inferredLanguage = when (inferredType) {
        "Manga" -> "ja"
        "Manhwa" -> "ko"
        "Manhua" -> "zh"
        "OEL" -> "en"
        else -> null
    }
    val status = when (manga.status) {
        SManga.Status.ONGOING -> "ongoing"
        SManga.Status.COMPLETED -> "completed"
        SManga.Status.ON_HIATUS -> "hiatus"
        SManga.Status.CANCELLED -> "cancelled"
        else -> null
    }
    return mapOf(
        "title" to manga.title,
        "seriesSlug" to manga.url.takeIf { it.isNotBlank() },
        "genres" to genres,
        "type" to inferredType,
        "year" to null,
        "originalLanguage" to inferredLanguage,
        "status" to status,
    )
}

private val SERIES_TYPES = setOf("Manga", "Manhwa", "Manhua", "OEL")

internal fun selectFinalChapters(
    uploads: List<MangaDotUpload>,
    rules: Rules?,
    title: String,
    preferredScanlators: List<String>,
    labelTemplate: String = "",
    now: Instant = Clock.System.now(),
    seriesConstants: Map<String, Any?> = emptyMap(),
    chapterFactory: () -> SChapter = { SChapter("", "") },
): List<SChapter> {
    if (uploads.isEmpty()) return emptyList()
    val groupRank: (MangaDotUpload) -> Int? = { upload ->
        ChapterSelection.preferredRank(preferredScanlators) { upload.matchesGroup(it) }
    }
    val specializedRules = specializeRules(rules, title, preferredScanlators, seriesConstants)
    val report = ChapterPolicy(CHAPTER_RULE_VARIABLES, chapterAdapter(groupRank)).evaluate(
        items = uploads,
        rules = specializedRules,
        nowMillis = now.toEpochMilliseconds(),
    )
    return finalizeChapters(report, groupRank, labelTemplate, chapterFactory)
}

internal suspend fun selectFinalChaptersAsync(
    uploads: List<MangaDotUpload>,
    rules: Rules?,
    title: String,
    preferredScanlators: List<String>,
    labelTemplate: String = "",
    now: Instant = Clock.System.now(),
    seriesConstants: Map<String, Any?> = emptyMap(),
    chapterFactory: () -> SChapter = { SChapter("", "") },
): List<SChapter> {
    if (uploads.isEmpty()) return emptyList()
    val groupRank: (MangaDotUpload) -> Int? = { upload ->
        ChapterSelection.preferredRank(preferredScanlators) { upload.matchesGroup(it) }
    }
    val specializedRules = specializeRules(rules, title, preferredScanlators, seriesConstants)
    val report = ChapterPolicy(CHAPTER_RULE_VARIABLES, chapterAdapter(groupRank)).evaluateAsync(
        items = uploads,
        rules = specializedRules,
        nowMillis = now.toEpochMilliseconds(),
    )
    return finalizeChapters(report, groupRank, labelTemplate, chapterFactory)
}

private fun specializeRules(
    rules: Rules?,
    title: String,
    preferredScanlators: List<String>,
    seriesConstants: Map<String, Any?>,
): Rules? = rules?.specialize(
    DEFAULT_SERIES_CONSTANTS + seriesConstants + mapOf(
        "title" to title,
        "preferredScanlators" to preferredScanlators,
        // Ported toonkotsu rules expect preferredGroups / preferredSources.
        "preferredGroups" to preferredScanlators,
        "preferredSources" to emptyList<String>(),
    ),
)

private fun finalizeChapters(
    report: PolicyResult<MangaDotUpload>,
    groupRank: (MangaDotUpload) -> Int?,
    labelTemplate: String,
    chapterFactory: () -> SChapter,
): List<SChapter> {
    val policyDedupKeys = report.dedupKeys
    val keptUploads = if (policyDedupKeys != null) {
        val winnerComparator = Comparator<MangaDotUpload> { l, r ->
            ChapterSelection.compareScoresDescending(report.scores.getValue(l), report.scores.getValue(r))
                .takeIf { it != 0 }
                ?: ChapterSelection.compareNullableRanks(groupRank(l), groupRank(r))
        }
        val stickyMargins = report.dedupStickyMargins
        val stickyConfig = if (stickyMargins != null) {
            ClusterStickyConfig<MangaDotUpload>(
                scoreOf = { report.scores.getValue(it) },
                groupOf = { it.groupExpressionValue },
                marginOf = { stickyMargins[it] },
                orderKeyOf = { it.number?.toCleanDouble() },
                volumeOrderKeyOf = { if (report.hasVolumeCollision) it.volume?.toCleanDouble() else null },
                dwellOf = { report.dedupStickyDwell?.get(it) },
            )
        } else {
            null
        }
        deduplicateClusters(
            items = report.visible,
            keyOf = { upload ->
                if (upload in policyDedupKeys) {
                    policyDedupKeys[upload] ?: defaultDedupKey(upload, report.hasVolumeCollision)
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
        report.visible
    }

    val finalChapters = keptUploads.map { upload ->
        val labelSuffix = report.labels[upload]
            ?.let { formatChapterLabels(labelTemplate, it) }
            .orEmpty()
        upload.toSChapter(labelSuffix, chapterFactory)
    }

    if (finalChapters.any { it.scanlator != null }) {
        finalChapters.forEach { chapter ->
            if (chapter.scanlator == null) chapter.scanlator = "\u200B"
        }
    }
    return finalChapters
}

private fun defaultDedupKey(upload: MangaDotUpload, hasVolumeCollision: Boolean): Any? {
    val number = upload.number ?: return null
    if (upload.isVolume || number < 0f) return null
    val num = number.toCleanDouble()
    return if (hasVolumeCollision && upload.volumeKey != null) "${upload.volumeKey}:$num" else num
}

private fun Float.toCleanDouble(): Double = toString().toDouble()

private fun chapterAdapter(
    groupRank: (MangaDotUpload) -> Int?,
): ChapterAdapter<MangaDotUpload> = ChapterAdapter(
    id = { "${it.isVolume}:${it.source}:${it.id}" },
    number = { it.number?.toCleanDouble() },
    volume = { it.volumeKey },
    group = { it.groupExpressionValue },
    pages = { it.pageCount },
    isPartial = { false },
    uploadedAtMillis = { it.uploadedAtMillis.takeIf { date -> date > 0L } },
    bindFields = { upload, bind ->
        bind("scanlator", upload.groupExpressionValue)
        bind("group", upload.groupExpressionValue)
        bind("source", upload.source)
        bind("chapter", upload.displayName)
        bind("number", upload.number?.toCleanDouble())
        bind("volume", upload.volume?.toCleanDouble())
        bind("pages", upload.pageCount)
        bind("partial", false)
        bind("isVolume", upload.isVolume)
        bind("groupRank", groupRank(upload))
        // Ported toonkotsu stubs kept null/neutral so copied rules' own null guards pass.
        bind("slug", null)
        bind("isAlt", false)
        bind("size", null)
        bind("width", null)
        bind("likes", null)
        bind("sourceRank", null)
    },
)
