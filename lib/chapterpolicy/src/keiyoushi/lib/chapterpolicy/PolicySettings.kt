package keiyoushi.lib.chapterpolicy

import android.content.SharedPreferences
import android.text.InputType
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import keiyoushi.lib.selexpr.CompiledRulesCache
import keiyoushi.lib.selexpr.Rules
import keiyoushi.lib.selexpr.SelExprException
import keiyoushi.utils.parseAs
import keiyoushi.utils.sha256
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant

/**
 * Exclusive local/linked policy preferences, with manual validated refresh and a saved working copy.
 * [defaultRules] and [localHelp] describe the consuming source rather than imposing shared defaults.
 */
class PolicySettings(
    private val preferences: SharedPreferences,
    private val rulesCache: CompiledRulesCache,
    private val defaultRules: String,
    private val localHelp: String,
    private val fetch: suspend (String) -> String,
) {
    private val links = PolicyLinks(rulesCache)

    /** Reads only the selected source; linked mode never downloads during chapter evaluation. */
    fun rules(): Rules? {
        val source = if (preferences.getString(MODE, LOCAL) == LINKED) {
            cached()?.source ?: throw IllegalStateException("Open source settings and Validate & refresh your policy links")
        } else {
            preferences.getString(LOCAL_RULES, defaultRules).orEmpty()
        }
        return source.takeIf(String::isNotBlank)?.let(rulesCache::getOrCompile)
    }

    private fun cached(): LinkedPolicy? = preferences.getString(CACHE, null)?.parseAs<LinkedPolicy>()

    /** Adds mode selection, local editor, link drafts, manual refresh, and saved-policy status. */
    fun addTo(screen: PreferenceScreen) {
        val mode = ListPreference(screen.context).apply {
            key = MODE
            title = "Chapter policy mode"
            entries = arrayOf("Custom policy", "Policy links")
            entryValues = arrayOf(LOCAL, LINKED)
            summary = "%s"
            setDefaultValue(LOCAL)
        }
        screen.addPreference(mode)

        val local = localPreference(screen)
        screen.addPreference(local)
        val remote = EditTextPreference(screen.context).apply {
            key = URLS
            title = "Policy links"
            summary = "One HTTPS GitHub file or raw URL per line, combined in order. Save, then Validate & refresh. Only use policies you trust."
            dialogTitle = "Policy links"
            dialogMessage = "Up to 10 files, 256 KiB combined. Files form one policy, not independent policies or last-link-wins overrides. GitHub links with ambiguous branch paths should use the raw URL."
            setDefaultValue("")
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                it.setLines(6)
            }
            setOnPreferenceChangeListener { _, newValue ->
                try {
                    PolicyLinks.parse(newValue as? String ?: "")
                    true
                } catch (e: IllegalArgumentException) {
                    Toast.makeText(screen.context, e.message, Toast.LENGTH_LONG).show()
                    false
                }
            }
        }
        screen.addPreference(remote)
        val status = Preference(screen.context).apply {
            title = "Linked policy status"
            summary = status()
        }
        val refresh = Preference(screen.context).apply {
            title = "Validate & refresh"
            summary = "Download every link and validate the combined policy. Failure keeps the last working copy. Updates are manual."
        }
        screen.addPreference(refresh)
        screen.addPreference(status)

        fun enable(selectedMode: String) {
            val linked = selectedMode == LINKED
            local.setEnabled(!linked)
            remote.setEnabled(linked)
            refresh.setEnabled(linked)
        }
        enable(preferences.getString(MODE, LOCAL).orEmpty())
        mode.setOnPreferenceChangeListener { _, newValue ->
            enable(newValue as String)
            true
        }
        refresh.setOnPreferenceClickListener {
            // This one-shot job is bounded; no settings-screen scope is retained by the source.
            refresh.setEnabled(false)
            mode.setEnabled(false)
            remote.setEnabled(false)
            val input = preferences.getString(URLS, "").orEmpty()
            CoroutineScope(Dispatchers.Main).launch {
                try {
                    val refreshed = withTimeoutOrNull(60_000) {
                        withContext(Dispatchers.IO) {
                            links.refresh(input, fetch) {}
                        }
                    }
                    check(refreshed != null) { "Policy refresh timed out" }
                    preferences.edit().putString(CACHE, refreshed.toJsonString()).apply()
                    status.summary = status()
                    Toast.makeText(screen.context, "Linked policy validated and saved", Toast.LENGTH_LONG).show()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status.summary = "Refresh failed: ${e.message.orEmpty()}\n\n${status()}"
                    Toast.makeText(screen.context, "Refresh failed; previous policy unchanged. See Linked policy status.", Toast.LENGTH_LONG).show()
                } finally {
                    mode.setEnabled(true)
                    enable(preferences.getString(MODE, LOCAL).orEmpty())
                }
            }
            true
        }
    }

    private fun status(): String {
        val policy = cached() ?: return "No validated linked policy. Save links, then Validate & refresh."
        val hash = policy.source.sha256().toHexString()
        return """
            Saved linked policy; last validated ${Instant.ofEpochMilli(policy.updatedAt)}
            SHA-256: $hash
            ${policy.urls.joinToString("\n")}
        """.trimIndent()
    }

    private fun localPreference(screen: PreferenceScreen) = EditTextPreference(screen.context).apply {
        key = LOCAL_RULES
        title = "Custom chapter policy"
        summary = "Edit the complete policy: candidate, score, tier, veto, hide, keep, dedup, labels and let expressions. Used only in Custom policy mode."
        dialogTitle = "Custom chapter policy"
        dialogMessage = localHelp
        setDefaultValue(defaultRules)
        setOnBindEditTextListener {
            it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            it.setLines(8)
        }
        setOnPreferenceChangeListener { _, newValue ->
            val source = newValue as? String ?: ""
            try {
                if (source.isNotBlank()) rulesCache.getOrCompile(source)
                true
            } catch (e: SelExprException) {
                Toast.makeText(screen.context, e.message, Toast.LENGTH_LONG).show()
                false
            }
        }
    }

    companion object {
        private const val MODE = "pref_chapter_policy_mode"
        private const val LOCAL = "local"
        private const val LINKED = "linked"
        private const val LOCAL_RULES = "pref_chapter_rules"
        private const val URLS = "pref_chapter_policy_urls"
        private const val CACHE = "pref_chapter_policy_cache"
    }
}
