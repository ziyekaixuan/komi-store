package zed.rainxch.core.data.repository

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.network.TranslationClientProvider
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.data.translation.DeeplTranslator
import zed.rainxch.core.data.translation.EdgeTranslator
import zed.rainxch.core.data.translation.GoogleTranslator
import zed.rainxch.core.data.translation.LibreTranslator
import zed.rainxch.core.data.translation.MicrosoftTranslator
import zed.rainxch.core.data.translation.Translator
import zed.rainxch.core.data.translation.YoudaoTranslator
import zed.rainxch.core.domain.model.TranslationResult
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.domain.repository.TranslationRepository
import zed.rainxch.core.domain.repository.TweaksRepository
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

class TranslationRepositoryImpl(
    private val localizationManager: LocalizationManager,
    private val clientProvider: TranslationClientProvider,
    private val tweaksRepository: TweaksRepository,
) : TranslationRepository {
    private val httpClient: HttpClient get() = clientProvider.client

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val googleTranslator: GoogleTranslator =
        GoogleTranslator(httpClient = { httpClient }, json = json)

    private val edgeTranslator: EdgeTranslator =
        EdgeTranslator(httpClient = { httpClient }, json = json)

    private val cacheMutex = Mutex()
    private val cache = LinkedHashMap<CacheKey, CachedTranslation>(MAX_CACHE_SIZE, 0.75f, true)

    @OptIn(ExperimentalTime::class)
    override suspend fun translate(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
    ): TranslationResult {
        val cacheKey = CacheKey(text, targetLanguage, sourceLanguage)

        cacheMutex.withLock {
            cache[cacheKey]?.let { cached ->
                if (!cached.isExpired()) return cached.result
                cache.remove(cacheKey)
            }
        }

        val protection = protectFromTranslation(text)

        val provider = tweaksRepository.getTranslationProvider().first()
        val translator = resolveTranslator(provider)
        val chunks = chunkText(protection.maskedText, translator.maxChunkSize)
        val translatedParts = mutableListOf<Pair<String, String>>()
        var detectedLang: String? = null
        var translatedChunks = 0
        var lastFailure: Exception? = null

        for ((index, chunk) in chunks.withIndex()) {
            val (chunkText, delimiter) = chunk
            if (chunkText.isBlank()) {
                translatedParts.add(chunkText to delimiter)
                continue
            }
            if (index > 0) delay(CHUNK_DELAY_MS)
            try {
                val response =
                    translateChunk(
                        translator = translator,
                        provider = provider,
                        text = chunkText,
                        targetLanguage = targetLanguage,
                        sourceLanguage = sourceLanguage,
                    )
                translatedParts.add(response.translatedText to delimiter)
                translatedChunks++
                if (detectedLang == null) {
                    detectedLang = response.detectedSourceLanguage
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailure = e
                translatedParts.add(chunkText to delimiter)
            }
        }

        if (translatedChunks == 0 && chunks.any { it.first.isNotBlank() }) {
            throw lastFailure ?: RuntimeException("Translation failed")
        }

        val joined =
            translatedParts
                .dropLast(1)
                .joinToString("") { (text, delim) -> text + delim } +
                translatedParts.lastOrNull()?.first.orEmpty()

        val result =
            TranslationResult(
                translatedText = restoreProtectedSpans(joined, protection.spans),
                detectedSourceLanguage = detectedLang,
            )

        cacheMutex.withLock {
            if (cache.size >= MAX_CACHE_SIZE) {
                val firstKey = cache.keys.first()
                cache.remove(firstKey)
            }
            cache[cacheKey] = CachedTranslation(result)
        }
        return result
    }

    private suspend fun translateChunk(
        translator: Translator,
        provider: TranslationProvider,
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
    ): TranslationResult {
        try {
            return translator.translate(text, targetLanguage, sourceLanguage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (provider != TranslationProvider.GOOGLE) throw e
            delay(RETRY_DELAY_MS)
            try {
                return translator.translate(text, targetLanguage, sourceLanguage)
            } catch (retryFailure: CancellationException) {
                throw retryFailure
            } catch (_: Exception) {
                return edgeTranslator.translate(text, targetLanguage, sourceLanguage)
            }
        }
    }

    private fun protectFromTranslation(text: String): TranslationProtection {
        val spans = mutableListOf<String>()
        var masked = text

        masked =
            Regex("```[\\s\\S]*?```", RegexOption.MULTILINE).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        masked =
            Regex("<[^/!][a-zA-Z0-9]*[^>]*?/>").replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }
        masked =
            Regex(
                "<(a|img|picture|source|video|audio|svg)\\b[^>]*>[\\s\\S]*?</\\1>",
                RegexOption.IGNORE_CASE,
            ).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }
        masked =
            Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        masked =
            Regex("\\]\\(([^)]+)\\)").replace(masked) { match ->
                val url = match.groupValues[1]
                "](" + replaceWithMarker(spans, url) + ")"
            }

        masked =
            Regex("https?://[^\\s<>\")]+").replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        masked =
            Regex(
                "\\[!(?:NOTE|TIP|IMPORTANT|WARNING|CAUTION)\\]",
                RegexOption.IGNORE_CASE,
            ).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        return TranslationProtection(masked, spans)
    }

    private fun replaceWithMarker(
        spans: MutableList<String>,
        value: String,
    ): String {
        val idx = spans.size
        spans += value

        return "⟦TR_${idx}_END⟧"
    }

    private fun restoreProtectedSpans(
        translated: String,
        spans: List<String>,
    ): String {
        if (spans.isEmpty()) return translated
        var result = translated
        spans.forEachIndexed { i, original ->

            val pattern = Regex("⟦\\s*TR_\\s*${i}\\s*_END\\s*⟧")
            result = pattern.replaceFirst(result, Regex.escapeReplacement(original))
        }
        return result
    }

    private data class TranslationProtection(
        val maskedText: String,
        val spans: List<String>,
    )

    override fun getDeviceLanguageCode(): String = localizationManager.getPrimaryLanguageCode()

    private suspend fun resolveTranslator(provider: TranslationProvider): Translator {
        return when (provider) {
            TranslationProvider.GOOGLE -> {
                googleTranslator
            }

            TranslationProvider.YOUDAO -> {
                val appKey = tweaksRepository.getYoudaoAppKey().first()
                val appSecret = tweaksRepository.getYoudaoAppSecret().first()
                YoudaoTranslator(
                    httpClient = { httpClient },
                    json = json,
                    appKey = appKey,
                    appSecret = appSecret,
                )
            }

            TranslationProvider.LIBRE_TRANSLATE -> {
                val configured = tweaksRepository.getLibreTranslateBaseUrl().first()
                val baseUrl = configured.takeIf { it.isNotBlank() } ?: LIBRE_TRANSLATE_DEFAULT_URL
                val apiKey = tweaksRepository.getLibreTranslateApiKey().first().takeIf { it.isNotBlank() }
                LibreTranslator(
                    httpClient = { httpClient },
                    json = json,
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                )
            }

            TranslationProvider.DEEPL -> {
                val authKey = tweaksRepository.getDeeplAuthKey().first()
                DeeplTranslator(
                    httpClient = { httpClient },
                    json = json,
                    authKey = authKey,
                )
            }

            TranslationProvider.MICROSOFT -> {
                val key = tweaksRepository.getMicrosoftTranslatorKey().first()
                val region = tweaksRepository.getMicrosoftTranslatorRegion().first()
                MicrosoftTranslator(
                    httpClient = { httpClient },
                    json = json,
                    subscriptionKey = key,
                    subscriptionRegion = region,
                )
            }
        }
    }

    private fun chunkText(
        text: String,
        maxChunkSize: Int,
    ): List<Pair<String, String>> {
        val paragraphs = text.split("\n\n")
        val chunks = mutableListOf<Pair<String, String>>()
        val currentChunk = StringBuilder()

        for (paragraph in paragraphs) {
            if (paragraph.length > maxChunkSize) {
                if (currentChunk.isNotEmpty()) {
                    chunks.add(Pair(currentChunk.toString(), "\n\n"))
                    currentChunk.clear()
                }
                chunkLargeParagraph(paragraph, chunks, maxChunkSize)
            } else if (currentChunk.length + paragraph.length + 2 > maxChunkSize) {
                chunks.add(Pair(currentChunk.toString(), "\n\n"))
                currentChunk.clear()
                currentChunk.append(paragraph)
            } else {
                if (currentChunk.isNotEmpty()) currentChunk.append("\n\n")
                currentChunk.append(paragraph)
            }
        }

        if (currentChunk.isNotEmpty()) {
            chunks.add(Pair(currentChunk.toString(), "\n\n"))
        }

        return chunks
    }

    private fun chunkLargeParagraph(
        paragraph: String,
        chunks: MutableList<Pair<String, String>>,
        maxChunkSize: Int,
    ) {
        val lines = paragraph.split("\n")
        val currentChunk = StringBuilder()

        for (line in lines) {
            if (line.length > maxChunkSize) {
                if (currentChunk.isNotEmpty()) {
                    chunks.add(Pair(currentChunk.toString(), "\n"))
                    currentChunk.clear()
                }
                var start = 0
                while (start < line.length) {
                    val end = minOf(start + maxChunkSize, line.length)
                    chunks.add(Pair(line.substring(start, end), ""))
                    start = end
                }
            } else if (currentChunk.length + line.length + 1 > maxChunkSize) {
                chunks.add(Pair(currentChunk.toString(), "\n"))
                currentChunk.clear()
                currentChunk.append(line)
            } else {
                if (currentChunk.isNotEmpty()) currentChunk.append("\n")
                currentChunk.append(line)
            }
        }

        if (currentChunk.isNotEmpty()) {
            chunks.add(Pair(currentChunk.toString(), "\n"))
        }
    }

    companion object {
        private const val MAX_CACHE_SIZE = 500
        private const val CACHE_TTL_MS = 30 * 60 * 1000L

        private const val LIBRE_TRANSLATE_DEFAULT_URL = "https://translate.disroot.org"
        private const val CHUNK_DELAY_MS = 150L
        private const val RETRY_DELAY_MS = 800L
    }

    @OptIn(ExperimentalTime::class)
    private class CachedTranslation(
        val result: TranslationResult,
        private val timestamp: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        fun isExpired(): Boolean = Clock.System.now().toEpochMilliseconds() - timestamp > CACHE_TTL_MS
    }

    private data class CacheKey(
        val text: String,
        val targetLanguage: String,
        val sourceLanguage: String,
    )
}
