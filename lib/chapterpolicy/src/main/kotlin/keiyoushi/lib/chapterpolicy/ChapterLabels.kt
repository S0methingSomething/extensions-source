package keiyoushi.lib.chapterpolicy

/**
 * Renders matched rule labels with the user's template. The `{labels}` placeholder
 * becomes the matched labels joined by spaces; empty labels or a blank template
 * leave the title untouched.
 */
public fun formatChapterLabels(template: String, labels: List<String>): String = when {
    labels.isEmpty() || template.isBlank() -> ""
    else -> template.replace("{labels}", labels.joinToString(" "))
}
