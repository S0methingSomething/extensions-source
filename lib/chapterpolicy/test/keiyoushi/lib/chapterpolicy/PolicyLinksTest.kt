package keiyoushi.lib.chapterpolicy

import keiyoushi.lib.selexpr.CompiledRulesCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream

class PolicyLinksTest {
    private val first = "https://example.com/first.sel"
    private val second = "https://example.com/second.sel"

    @Test
    fun `normalizes GitHub links and preserves input order`() {
        assertEquals(
            listOf("https://raw.githubusercontent.com/owner/repo/main/policy.sel", second),
            PolicyLinks.parse(
                """

                https://github.com/owner/repo/blob/main/policy.sel#L1
                $second

                """.trimIndent(),
            ),
        )
    }

    @Test
    fun `rejects insecure credential duplicate and non-file links`() {
        val credentialUrl = listOf("https://", "test-user", ":", "test-password", "@example.com/a").joinToString("")
        listOf("", "http://example.com/a", credentialUrl, "$first\n$first", "https://github.com/owner/repo", (1..11).joinToString("\n") { "$first?file=$it" }).forEach {
            assertThrows(IllegalArgumentException::class.java) { PolicyLinks.parse(it) }
        }
    }

    @Test
    fun `combines files before validation and activates once`() = runTest {
        val requests = mutableListOf<String>()
        val activated = mutableListOf<LinkedPolicy>()
        val policy = PolicyLinks(CompiledRulesCache(STANDARD_CHAPTER_RULE_VARIABLES)).refresh(
            "$first\n$second",
            { url ->
                requests += url
                if (url == first) "\uFEFFlet bonus = 5\r\n" else "score: bonus"
            },
            activated::add,
        )
        assertEquals(listOf(first, second), requests)
        assertEquals("let bonus = 5\n\nscore: bonus", policy.source)
        assertEquals(listOf(policy), activated)
        assertTrue(policy.updatedAt > 0)
    }

    @Test
    fun `invalid combined policy never replaces saved copy`() = runTest {
        val saved = mutableListOf("previous")
        val error = try {
            PolicyLinks(CompiledRulesCache(STANDARD_CHAPTER_RULE_VARIABLES)).refresh(
                "$first\n$second",
                { if (it == first) "score: 1" else "score: (" },
                { saved += it.source },
            )
            error("Expected invalid policy")
        } catch (e: IllegalArgumentException) {
            e
        }
        assertEquals(listOf("previous"), saved)
        assertTrue(error.message.orEmpty().contains(second))
    }

    @Test
    fun `download failure preserves saved copy and identifies URL`() = runTest {
        val activated = mutableListOf<LinkedPolicy>()
        val error = try {
            PolicyLinks(CompiledRulesCache(STANDARD_CHAPTER_RULE_VARIABLES)).refresh(
                "$first\n$second",
                { if (it == first) "score: 1" else throw IllegalStateException("offline") },
                { activated += it },
            )
            error("Expected download failure")
        } catch (e: IllegalArgumentException) {
            e
        }
        assertTrue(activated.isEmpty())
        assertTrue(error.message.orEmpty().contains(second))
    }

    @Test
    fun `cancellation does not activate a policy`() = runTest {
        val activated = mutableListOf<LinkedPolicy>()
        try {
            PolicyLinks(CompiledRulesCache(STANDARD_CHAPTER_RULE_VARIABLES)).refresh(first, { throw CancellationException("cancelled") }, { activated += it })
            error("Expected cancellation")
        } catch (e: CancellationException) {
            assertEquals("cancelled", e.message)
        }
        assertTrue(activated.isEmpty())
    }

    @Test
    fun `rejects empty or oversized combined policies`() = runTest {
        for (text in listOf(" ", "#".repeat(PolicyLinks.MAX_BYTES + 1))) {
            val activated = mutableListOf<LinkedPolicy>()
            try {
                PolicyLinks(CompiledRulesCache(STANDARD_CHAPTER_RULE_VARIABLES)).refresh(first, { text }, { activated += it })
                error("Expected rejection")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().isNotBlank())
            }
            assertTrue(activated.isEmpty())
        }
    }

    @Test
    fun `bounded reader rejects excessive bytes and invalid UTF8`() {
        assertEquals("score: 1", PolicyLinks.readText(ByteArrayInputStream("score: 1".encodeToByteArray())))
        assertThrows(IllegalArgumentException::class.java) {
            PolicyLinks.readText(ByteArrayInputStream(ByteArray(PolicyLinks.MAX_BYTES + 1)))
        }
        assertThrows(CharacterCodingException::class.java) {
            PolicyLinks.readText(ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28)))
        }
    }
}
