package eu.kanade.tachiyomi.extension.en.toonkotsu

import keiyoushi.source.model.SManga
import keiyoushi.utils.extractNextJsRsc
import keiyoushi.utils.intOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingletonFactory

class RewriteDtoTest {
    companion object {
        init {
            Injekt.addSingletonFactory {
                Json {
                    ignoreUnknownKeys = true
                    explicitNulls = false
                }
            }
        }
    }

    private fun chapter(
        id: String = "manga~upload",
        volume: Int = 1,
        number: String? = "12.5",
        title: String = "Extra",
    ) = """
        {"id":"$id","volume":$volume,"number":${number?.let { "\"$it\"" } ?: "null"},
         "title":"$title","pages":24,"date":"2026-12-01T12:00:00Z",
         "groups":["Official","TCB Scans"],"also":["manga~alternate"]}
    """.trimIndent().parseAs<ChapterDto>()

    @Test
    fun `new chapter IDs and reader metadata survive policy conversion`() {
        val upload = chapter().policyUploads().first()
        val result = upload.toSChapter(" [Official]")

        assertEquals("manga~upload", upload.id)
        assertEquals("manga~upload", result.url)
        assertEquals("Vol. 1 Ch. 12.5: Extra [Official]", result.name)
        assertEquals(12.5f, result.chapterNumber)
        assertEquals("Official · TCB Scans", result.scanlator)
        assertEquals(24, result.memo["pages"]?.intOrNull)
        assertEquals(1_796_126_400_000L, upload.uploadedAt)
        assertTrue(upload.isFromGroup("TCB"))
        assertNull(upload.sourceCode)
        assertNull(upload.groupSlug)
        assertNull(upload.sizeMb)
        assertNull(upload.pixelWidth)
    }

    @Test
    fun `alternate uploads do not borrow unknown parent metadata`() {
        val alternate = chapter().policyUploads().last()
        val result = alternate.toSChapter("")

        assertEquals("manga~alternate", alternate.id)
        assertEquals("manga~upload", alternate.parentId)
        assertEquals("manga~alternate", result.url)
        assertEquals("Another upload", result.scanlator)
        assertTrue(result.memo.isEmpty())
        assertNull(alternate.groupName)
        assertNull(alternate.pageCount)
        assertNull(alternate.uploadedAt)
        assertFalse(alternate.isFromGroup("Official"))
    }

    @Test
    fun `site numbering reset separates volumes for policy rows`() {
        val first = chapter(volume = 1).policyUploads().first()
        val second = chapter(volume = 2).policyUploads().first()

        assertEquals(first.row(false), second.row(false))
        assertNotEquals(first.row(true), second.row(true))
        assertEquals(chapter(volume = 1).key(false), chapter(volume = 2).key(false))
        assertNotEquals(chapter(volume = 1).key(true), chapter(volume = 2).key(true))
    }

    @Test
    fun `oneshots retain title-based grouping and alternate association`() {
        val uploads = chapter(number = null, title = "Oneshot").policyUploads()
        val other = chapter(id = "manga~other", number = null, title = "Afterword").policyUploads().first()

        assertEquals(uploads.first().row(false, false), uploads.last().row(false, false))
        assertNotEquals(uploads.first().row(false, false), other.row(false, false))
    }

    @Test
    fun `non-numeric chapter numbers retain distinct site row keys`() {
        val first = chapter(number = "Extra A").policyUploads().first()
        val second = chapter(number = "Extra B").policyUploads().first()

        assertNull(first.number)
        assertNotEquals(first.row(false, false), second.row(false, false))
    }

    @Test
    fun `live Blue Lock response supports null volumes dates and missing alternates`() {
        // Captured from /api/chapters/wwzq61b2n on 2026-12-08.
        val response = """
            {"chapters":[
              {"id":"wwzq61b2n~x~y7advbnszeyy~ch0001","volume":null,"number":"1","title":"DREAM",
               "pages":75,"date":"2019-04-30T00:00:00.000Z","groups":["Kodansha Comics (Official)"],
               "external":null,"also":["wwzq61b2n~x~hbmlzbfbiaox~ch0001"],"added":"","feedDate":""},
              {"id":"wwzq61b2n~x~ub6ththpyyzj~ch0370.2","volume":null,"number":"370.2","title":null,
               "pages":12,"date":"2026-12-01T15:21:03Z","groups":["No group"],"external":null}
            ],"numbersReset":false,"groups":[]}
        """.trimIndent().parseAs<ChaptersDto>()

        assertFalse(response.numbersReset)
        val first = response.chapters.first().policyUploads()
        assertEquals(2, first.size)
        assertEquals(75, first.first().pageCount)
        assertTrue(first.first().isFromGroup("Official"))
        assertEquals("Ch. 1: DREAM", first.first().toSChapter("").name)
        val latest = response.chapters.last().policyUploads().single().toSChapter("")
        assertEquals("Ch. 370.2", latest.name)
        assertEquals(12, latest.memo["pages"]?.intOrNull)

        val undated = """
            {"id":"undated","volume":null,"number":null,"title":null,"pages":1,"date":""}
        """.trimIndent().parseAs<ChapterDto>().policyUploads().single()
        assertNull(undated.uploadedAt)
        assertEquals("Oneshot", undated.toSChapter("").name)
    }

    @Test
    fun `group preferences and likes use new string IDs`() {
        val main = chapter().policyUploads().first()
        val alternate = chapter().policyUploads().last()
        val comparator = chapterRuleWinnerComparator({ 0.0 }, listOf("TCB"), mapOf(alternate.id to 999))

        assertEquals(main, listOf(alternate, main).minWith(comparator))
        val byLikes = chapterRuleWinnerComparator({ 0.0 }, emptyList(), mapOf(alternate.id to 999))
        assertEquals(alternate, listOf(main, alternate).minWith(byLikes))
    }

    @Test
    fun `live reader chapter metadata matches the alternate-upload page lookup`() {
        val chapterId = "wwzq61b2n~x~ub6ththpyyzj~ch0370.2"
        val rsc = """
            43:["${'$'}","reader",null,{"chapter":{"id":"$chapterId","label":"Ch. 370.2","title":null,
            "groups":["No group"],"pages":12,"external":null,"date":"2026-12-01T15:21:03Z","lang":"en"}}]
        """.trimIndent().replace("\n", "")
        val chapter = rsc.extractNextJsRsc<ReaderChapterDto> {
            it is JsonObject && it["id"]?.stringOrNull == chapterId && "pages" in it
        }

        assertEquals(12, chapter?.pages)
    }

    @Test
    fun `new catalogue cards preserve covers pagination and policy context`() {
        val browse = """
            {"result":{"page":0,"pages":2,"items":[
              {"id":"new-manga-id","title":"Berserk","altTitle":null,"native":null,"cover":"fallback.webp",
               "status":"ongoing","year":1989,"rating":9.5,"demographic":"seinen",
               "tagNames":["Action"],"editions":{"e":"english","o":"original"}}
            ]}}
        """.trimIndent().parseAs<BrowseDto>().result!!
        val card = browse.items.single()

        assertTrue(browse.hasNextPage)
        assertEquals("https://example.com/api/cover/new-manga-id/ed-e-english.webp", card.toSManga("https://example.com", true).thumbnailUrl)
        assertEquals("https://example.com/api/cover/new-manga-id/ed-o-original.webp", card.toSManga("https://example.com", false).thumbnailUrl)
        assertEquals(SManga.Status.ONGOING, card.toSManga("https://example.com", true).status)
        assertEquals("Berserk", card.scoringContext()["title"])
        assertEquals(1989, card.scoringContext()["year"])
        assertEquals(listOf("Seinen", "Action"), card.scoringContext()["genres"])
        assertNull(card.scoringContext()["originalLanguage"])
    }
}
