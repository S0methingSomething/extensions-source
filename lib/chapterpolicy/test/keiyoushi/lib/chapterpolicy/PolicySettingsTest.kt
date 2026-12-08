package keiyoushi.lib.chapterpolicy

import android.content.SharedPreferences
import keiyoushi.lib.selexpr.CompiledRulesCache
import keiyoushi.utils.toJsonString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingletonFactory
import java.lang.reflect.Proxy

class PolicySettingsTest {
    companion object {
        init {
            Injekt.addSingletonFactory { Json { ignoreUnknownKeys = true } }
        }
    }

    private fun settings(values: Map<String, String>, cache: CompiledRulesCache, defaultRules: String = ""): PolicySettings {
        val preferences = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            check(method.name == "getString") { "Unexpected preference access: ${method.name}" }
            values[args[0]] ?: args[1]
        } as SharedPreferences
        return PolicySettings(preferences, cache, defaultRules, "Source-specific help") { error("Chapter refresh must not fetch policy links") }
    }

    @Test
    fun `existing installations retain source-specific local defaults`() {
        val cache = CompiledRulesCache(STANDARD_CHAPTER_RULE_VARIABLES)
        assertNull(settings(emptyMap(), cache).rules())
        assertNotNull(settings(emptyMap(), cache, "score: 1").rules())
    }

    @Test
    fun `local mode ignores cached linked policy and preserves blank rules`() {
        val values = mapOf("pref_chapter_rules" to "", "pref_chapter_policy_cache" to "invalid json")
        assertNull(settings(values, CompiledRulesCache(STANDARD_CHAPTER_RULE_VARIABLES)).rules())
    }

    @Test
    fun `linked mode requires a validated copy instead of local fallback`() {
        val values = mapOf("pref_chapter_policy_mode" to "linked", "pref_chapter_rules" to "score: 1")
        assertThrows(IllegalStateException::class.java) {
            settings(values, CompiledRulesCache(STANDARD_CHAPTER_RULE_VARIABLES)).rules()
        }
    }

    @Test
    fun `linked mode uses saved text regardless of changed draft URLs or local rules`() {
        val source = "score: 5"
        val cache = CompiledRulesCache(STANDARD_CHAPTER_RULE_VARIABLES)
        val expected = cache.getOrCompile(source)
        val values = mutableMapOf(
            "pref_chapter_policy_mode" to "linked",
            "pref_chapter_rules" to "not a policy",
            "pref_chapter_policy_urls" to "https://example.com/new-draft",
            "pref_chapter_policy_cache" to LinkedPolicy(listOf("https://example.com/active"), source, 1).toJsonString(),
        )
        val settings = settings(values, cache)
        assertSame(expected, settings.rules())
        values["pref_chapter_policy_mode"] = "local"
        values["pref_chapter_rules"] = ""
        assertNull(settings.rules())
        values["pref_chapter_policy_mode"] = "linked"
        assertSame(expected, settings.rules())
    }
}
