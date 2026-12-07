package eu.kanade.tachiyomi.extension.en.toonkotsu

import keiyoushi.source.model.SChapter
import java.util.Locale

// Keep policy inputs separate from the site's DTO: the reworked API no longer supplies source, size, width or partial flags.
class ChapterUpload(
    val id: String,
    val number: Double? = null,
    private val volume: String? = null,
    private val label: String,
    private val group: GroupDto? = null,
    val partial: Boolean = false,
    private val src: String? = null,
    private val pages: Int? = null,
    private val width: Int? = null,
    val sizeMb: Double? = null,
    val uploadedAt: Long? = null,
    val parentId: String? = null,
    private val chapter: SChapter = SChapter(id, label),
    private val groupNames: List<String> = emptyList(),
    private val rowKey: String? = null,
) {
    val numericVolume get() = volume?.trim()?.toDoubleOrNull()
    private val chapterKey get() = rowKey ?: number ?: label.ifEmpty { parentId ?: id }
    val groupName get() = group?.name
    val groupSlug get() = group?.slug
    val chapterLabel get() = label
    val sourceCode get() = src
    val pageCount get() = pages
    val pixelWidth get() = width

    fun row(byVolume: Boolean, byGroup: Boolean = true) = listOf(
        (numericVolume ?: volume?.trim()?.lowercase(Locale.ROOT).orEmpty()).takeIf { byVolume },
        chapterKey,
        (group?.slug ?: group?.name).takeIf { byGroup },
    )

    fun isFromSource(source: String) = src.equals(source, ignoreCase = true)

    fun isFromGroup(name: String) = if (groupNames.isNotEmpty()) {
        groupNames.any { it.contains(name, ignoreCase = true) }
    } else {
        group?.name.equals(name, ignoreCase = true) || group?.slug.equals(name, ignoreCase = true)
    }

    fun toSChapter(labelSuffix: String): SChapter = chapter.apply {
        name += labelSuffix
    }
}

class GroupDto(val name: String, val slug: String? = null)
