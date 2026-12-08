package keiyoushi.lib.chapterpolicy

import keiyoushi.lib.selexpr.CompiledRulesCache
import keiyoushi.lib.selexpr.SelExprException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.time.Clock

/** Downloads ordered policy fragments and compiles the complete program before activation. */
class PolicyLinks(private val rulesCache: CompiledRulesCache) {
    private val refreshMutex = Mutex()

    /** Fetches every normalized URL and invokes [activate] only after combined compilation succeeds. */
    suspend fun refresh(
        input: String,
        fetch: suspend (String) -> String,
        activate: (LinkedPolicy) -> Unit,
    ): LinkedPolicy = refreshMutex.withLock {
        val urls = parse(input)
        val documents = urls.map { url ->
            try {
                fetch(url).replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF").also {
                    require(it.isNotBlank()) { "Empty policy file" }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IllegalArgumentException("$url: ${e.message.orEmpty()}", e)
            }
        }
        val source = documents.joinToString("\n")
        require(source.encodeToByteArray().size <= MAX_BYTES) { "Combined policy exceeds 256 KiB" }
        try {
            rulesCache.getOrCompile(source)
        } catch (e: SelExprException) {
            throw IllegalArgumentException(describeError(e, urls, documents), e)
        }
        LinkedPolicy(urls, source, Clock.System.now().toEpochMilliseconds()).also(activate)
    }

    private fun describeError(error: SelExprException, urls: List<String>, documents: List<String>): String {
        val line = ERROR_LINE.find(error.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        var firstLine = 1
        documents.forEachIndexed { index, document ->
            val lineCount = document.count { it == '\n' } + 1
            if (line != null && line < firstLine + lineCount) {
                return "${urls[index]} (file line ${line - firstLine + 1}; combined ${error.message.orEmpty()})"
            }
            firstLine += lineCount
        }
        return "Combined policy (${urls.joinToString()}): ${error.message.orEmpty()}"
    }

    companion object {
        const val MAX_BYTES = 256 * 1024
        private val ERROR_LINE = Regex("""\bline (\d+):""")

        /** Validates ordered HTTPS links and converts GitHub file links to raw URLs. */
        fun parse(input: String): List<String> {
            val lines = input.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            require(lines.isNotEmpty()) { "Enter at least one policy URL" }
            require(lines.size <= 10) { "Use at most 10 policy URLs" }
            return lines.mapIndexed { index, line ->
                val url = line.toHttpUrlOrNull()
                require(url != null && url.scheme == "https") { "Line ${index + 1}: use an HTTPS policy URL" }
                require(url.username.isEmpty() && url.password.isEmpty()) { "Line ${index + 1}: URLs must not contain credentials" }
                if (url.host == "github.com" || url.host == "www.github.com") {
                    val parts = url.encodedPath.trim('/').split('/')
                    require(parts.size >= 5 && parts[2] == "blob") {
                        "Line ${index + 1}: use a GitHub file link (/blob/...) or a raw URL"
                    }
                    "https://raw.githubusercontent.com/${(parts.take(2) + parts.drop(3)).joinToString("/")}"
                } else {
                    url.newBuilder().fragment(null).build().toString()
                }
            }.also { urls ->
                require(urls.distinct().size == urls.size) { "Duplicate policy URLs are not allowed" }
            }
        }

        /** Reads bounded, strict UTF-8 policy text; the caller owns [input]. */
        fun readText(input: InputStream): String {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_BYTES) { "Policy file exceeds 256 KiB" }
                output.write(buffer, 0, count)
            }
            return output.toByteArray().decodeToString(throwOnInvalidSequence = true)
        }
    }
}

/** Persisted validated program and its provenance; draft URLs are stored separately. */
@Serializable
class LinkedPolicy(
    val urls: List<String>,
    val source: String,
    val updatedAt: Long,
)
