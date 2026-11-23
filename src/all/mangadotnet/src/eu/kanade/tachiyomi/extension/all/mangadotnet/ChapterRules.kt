package eu.kanade.tachiyomi.extension.all.mangadotnet

import eu.kanade.tachiyomi.source.model.SChapter
import keiyoushi.lib.chapterpolicy.ChapterAdapter
import keiyoushi.lib.chapterpolicy.ChapterPolicy
import keiyoushi.lib.chapterpolicy.formatChapterLabels
import keiyoushi.lib.selexpr.Rules
import keiyoushi.utils.intOrNull
import keiyoushi.utils.parseAs
import java.util.Locale
import kotlin.time.Clock
import kotlin.time.Instant

internal val RULE_VARIABLES = setOf(
    "scanlator",
    "group",
    "chapter",
    "slug",
    "source",
    "number",
    "volume",
    "ageDays",
    "title",
    "preferredScanlators",
    "preferredGroups",
    "preferredSources",
    "pages",
    "partial",
    "isAlt",
    "size",
    "width",
    "likes",
    "groupRank",
    "sourceRank",
    "genres",
    "type",
    "year",
    "status",
    "originalLanguage",
    "seriesSlug",
    "isDecimal",
    "parts",
    "fullExists",
    "fullSameGroup",
    "fullExistsAnyVolume",
    "fullPages",
    "decimalPagesSum",
    "isCleanBody",
)

internal const val CHAPTER_PAGE_COUNT_MEMO = "mangadotnet_page_count"

private const val VOLUME_SCOPE = "mangadotnet"

private val OFFICIAL_PRIORITY_PATTERNS = listOf(
    "manga plus", "mangaplus", "viz media", "viz manga", "webtoon",
    "tapas", "mangadex", "k manga", "kmanga", "mangaup", "manga up",
    "seven seas entertainment", "emaqi", "inkr", "kodansha usa", "lezhin",
    "kodansha comics", "kadokawa", "mangaplaza", "comikey", "official",
).map { Regex("""\b${Regex.escape(it)}\b""") }

internal fun selectFinalChapters(
    chapters: List<SChapter>,
    deduplicate: Boolean,
    rules: Rules?,
    title: String,
    preferredScanlators: List<String>,
    labelTemplate: String = "",
    now: Instant = Clock.System.now(),
    seriesConstants: Map<String, Any?> = emptyMap(),
): List<SChapter> {
    val finalChapters = if (deduplicate && chapters.isNotEmpty()) {
        deduplicateChapters(chapters, rules, title, preferredScanlators, labelTemplate, now, seriesConstants)
    } else {
        chapters
    }

    if (finalChapters.any { it.scanlator != null }) {
        finalChapters.forEach { chapter ->
            if (chapter.scanlator == null) chapter.scanlator = "\u200B"
        }
    }
    return finalChapters
}

private fun deduplicateChapters(
    chapters: List<SChapter>,
    rawRules: Rules?,
    title: String,
    preferredScanlators: List<String>,
    labelTemplate: String,
    now: Instant,
    seriesConstants: Map<String, Any?>,
): List<SChapter> {
    val rules = rawRules?.specialize(
        mapOf(
            "title" to title,
            "preferredScanlators" to preferredScanlators,
            // Ported rules expect the toonkotsu-style preferred lists; mangadot
            // only has scanlator preferences, so preferredSources stays unknown.
            "preferredGroups" to preferredScanlators,
            "preferredSources" to null,
        ) + seriesConstants,
    )
    val policy = ChapterPolicy(
        adapter = chapterAdapter(rules?.variables.orEmpty(), preferredScanlators),
    )
    val report = policy.evaluate(items = chapters, rules = rules, nowMillis = now.toEpochMilliseconds())

    val priorityPatterns = scanlatorPriorityPatterns(preferredScanlators)
    val result = mutableListOf<SChapter>()
    for ((chapterNumber, chapterGroup) in report.visible.groupBy { it.chapter_number }) {
        if (chapterNumber <= 0f || chapterGroup.size == 1) {
            result.addAll(chapterGroup)
            continue
        }

        var ruleWinner: SChapter? = null
        var bestScore = 0.0
        var tied = rules == null
        if (rules != null) {
            for (chapter in chapterGroup) {
                val score = report.scores.getValue(chapter)
                if (ruleWinner == null) {
                    ruleWinner = chapter
                    bestScore = score
                } else if (score > bestScore) {
                    ruleWinner = chapter
                    bestScore = score
                    tied = false
                } else if (score == bestScore) {
                    tied = true
                }
            }
        }

        val selected = if (!tied) {
            requireNotNull(ruleWinner)
        } else {
            priorityPatterns.firstNotNullOfOrNull { pattern ->
                chapterGroup.firstOrNull { chapter ->
                    chapter.scanlator?.lowercase(Locale.ROOT)?.let(pattern::containsMatchIn) == true
                }
            } ?: chapterGroup.first()
        }
        result.add(selected)
    }

    if (labelTemplate.isNotBlank()) {
        for (chapter in result) {
            val suffix = formatChapterLabels(labelTemplate, report.labels[chapter].orEmpty())
            if (suffix.isNotEmpty()) chapter.name = "${chapter.name} $suffix"
        }
    }
    return result
}

private fun chapterAdapter(
    variables: Set<String>,
    preferredScanlators: List<String>,
) = ChapterAdapter<SChapter>(
    id = { it.url },
    number = { it.chapter_number.toDouble() },
    volume = { VOLUME_SCOPE },
    group = { it.scanlator },
    pages = { it.memo[CHAPTER_PAGE_COUNT_MEMO]?.intOrNull },
    isPartial = { false },
    uploadedAtMillis = { it.date_upload.takeIf { date -> date > 0L } },
    bindFields = { chapter, bind ->
        bind("scanlator", chapter.scanlator)
        bind("group", chapter.scanlator)
        bind("chapter", chapter.name)
        bind("number", chapter.chapter_number)
        bind("pages", chapter.memo[CHAPTER_PAGE_COUNT_MEMO]?.intOrNull)
        bind("partial", false)
        // Ported rules read toonkotsu-shaped variables the API does not provide;
        // null/neutral bindings keep the rules' own null guards working.
        bind("slug", null)
        bind("volume", null)
        bind("isAlt", false)
        bind("size", null)
        bind("width", null)
        bind("likes", null)
        bind("sourceRank", null)
        bind(
            "groupRank",
            preferredScanlators.indexOfFirst { needle ->
                chapter.scanlator?.contains(needle, ignoreCase = true) == true
            }.takeIf { it >= 0 },
        )
        // The URL is a JSON document; parse it only when a rule actually reads the source
        if ("source" in variables) bind("source", chapter.url.parseAs<ChapterUrl>().source)
    },
)

private fun scanlatorPriorityPatterns(preferredScanlators: List<String>): List<Regex> {
    val preferredPatterns = preferredScanlators
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter { it.isNotBlank() }
        .map { Regex("""\b${Regex.escape(it)}\b""") }
    val preferredPatternSources = preferredPatterns.map { it.pattern }.toSet()
    return preferredPatterns + OFFICIAL_PRIORITY_PATTERNS.filter { it.pattern !in preferredPatternSources }
}
