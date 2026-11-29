package eu.kanade.tachiyomi.extension.all.mangadotnet

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.lib.chapterpolicy.ChapterAdapter
import keiyoushi.lib.chapterpolicy.ChapterPolicy
import keiyoushi.lib.chapterpolicy.ChapterSelection
import keiyoushi.lib.chapterpolicy.formatChapterLabels
import keiyoushi.lib.selexpr.Rules
import keiyoushi.lib.selexpr.VariableType
import keiyoushi.utils.toJsonString
import kotlin.time.Clock
import kotlin.time.Instant

internal const val DEFAULT_PREFERRED_SCANLATORS =
    "VIZ Media, VIZ Manga, MANGA Plus, MangaPlus, Official, WebToon, Tapas, Lezhin, " +
        "MangaDex, K Manga, KManga, Manga UP, MangaUP, Seven Seas Entertainment, Emaqi, " +
        "INKR, Kodansha USA, Kodansha Comics, Kadokawa, MangaPlaza, Comikey"

internal val CHAPTER_RULE_VARIABLES: Map<String, VariableType> = mapOf(
    "scanlator" to VariableType.STRING,
    "group" to VariableType.STRING,
    "slug" to VariableType.STRING,
    "source" to VariableType.STRING,
    "partial" to VariableType.BOOLEAN,
    "isAlt" to VariableType.BOOLEAN,
    "size" to VariableType.NUMBER,
    "pages" to VariableType.NUMBER,
    "width" to VariableType.NUMBER,
    "number" to VariableType.NUMBER,
    "volume" to VariableType.NUMBER,
    "ageDays" to VariableType.NUMBER,
    "likes" to VariableType.NUMBER,
    "chapter" to VariableType.STRING,
    "title" to VariableType.STRING,
    "seriesSlug" to VariableType.STRING,
    "genres" to VariableType.LIST,
    "year" to VariableType.NUMBER,
    "type" to VariableType.STRING,
    "originalLanguage" to VariableType.STRING,
    "status" to VariableType.STRING,
    "preferredSources" to VariableType.LIST,
    "preferredGroups" to VariableType.LIST,
    "preferredScanlators" to VariableType.LIST,
    "sourceRank" to VariableType.NUMBER,
    "groupRank" to VariableType.NUMBER,
    "isDecimal" to VariableType.BOOLEAN,
    "parts" to VariableType.NUMBER,
    "fullExists" to VariableType.BOOLEAN,
    "fullSameGroup" to VariableType.BOOLEAN,
    "fullExistsAnyVolume" to VariableType.BOOLEAN,
    "fullPages" to VariableType.NUMBER,
    "decimalPagesSum" to VariableType.NUMBER,
    "isCleanBody" to VariableType.BOOLEAN,
)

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
        chapterFactory: () -> SChapter = SChapter::create,
    ): SChapter = chapterFactory().apply {
        url = ChapterUrl(id, source, isVolume).toJsonString()
        name = if (labelSuffix.isEmpty()) displayName else "$displayName $labelSuffix"
        chapter_number = if (isVolume) 0f else number ?: 0f
        scanlator = scanlatorDisplay
        date_upload = uploadedAtMillis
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
        SManga.ONGOING -> "ongoing"
        SManga.COMPLETED -> "completed"
        SManga.ON_HIATUS -> "hiatus"
        SManga.CANCELLED -> "cancelled"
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
    deduplicate: Boolean,
    rules: Rules?,
    title: String,
    preferredScanlators: List<String>,
    labelTemplate: String = "",
    now: Instant = Clock.System.now(),
    seriesConstants: Map<String, Any?> = emptyMap(),
    chapterFactory: () -> SChapter = SChapter::create,
): List<SChapter> {
    if (uploads.isEmpty()) return emptyList()

    val specializedRules = rules?.specialize(
        DEFAULT_SERIES_CONSTANTS + seriesConstants + mapOf(
            "title" to title,
            "preferredScanlators" to preferredScanlators,
            // Ported toonkotsu rules expect preferredGroups / preferredSources.
            "preferredGroups" to preferredScanlators,
            "preferredSources" to emptyList<String>(),
        ),
    )

    val groupRank: (MangaDotUpload) -> Int? = { upload ->
        ChapterSelection.preferredRank(preferredScanlators) { upload.matchesGroup(it) }
    }
    val policy = ChapterPolicy(
        variables = CHAPTER_RULE_VARIABLES,
        adapter = chapterAdapter(groupRank),
    )
    val report = policy.evaluate(
        items = uploads,
        rules = specializedRules,
        nowMillis = now.toEpochMilliseconds(),
    )

    val keptUploads = if (deduplicate) {
        deduplicateUploads(
            visible = report.visible,
            scores = if (specializedRules == null) null else report.scores,
            groupRank = groupRank,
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

private fun deduplicateUploads(
    visible: List<MangaDotUpload>,
    scores: Map<MangaDotUpload, Double>?,
    groupRank: (MangaDotUpload) -> Int?,
): List<MangaDotUpload> {
    val winnerComparator = Comparator<MangaDotUpload> { l, r ->
        val scoreCmp = if (scores != null) {
            ChapterSelection.compareScoresDescending(scores.getValue(l), scores.getValue(r))
        } else {
            0
        }
        scoreCmp.takeIf { it != 0 }
            ?: ChapterSelection.compareNullableRanks(groupRank(l), groupRank(r))
    }

    return visible.groupBy { upload ->
        val number = upload.number
        if (!upload.isVolume && number != null && number > 0f) {
            number
        } else {
            // Keep volumes and non-positive chapters unmerged by assigning a unique key.
            upload
        }
    }.mapNotNull { (_, group) ->
        if (group.size == 1) group.first() else group.minWithOrNull(winnerComparator)
    }
}

private fun chapterAdapter(
    groupRank: (MangaDotUpload) -> Int?,
): ChapterAdapter<MangaDotUpload> = ChapterAdapter(
    id = { "${it.isVolume}:${it.source}:${it.id}" },
    number = { it.number?.toDouble() },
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
        bind("number", upload.number?.toDouble())
        bind("volume", upload.volume?.toDouble())
        bind("pages", upload.pageCount)
        bind("partial", false)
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
