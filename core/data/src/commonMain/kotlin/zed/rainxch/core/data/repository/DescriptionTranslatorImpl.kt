package zed.rainxch.core.data.repository

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import zed.rainxch.core.data.cache.CacheManager
import zed.rainxch.core.domain.repository.DescriptionTranslator
import zed.rainxch.core.domain.repository.TranslationRepository
import zed.rainxch.core.domain.repository.TweaksRepository

class DescriptionTranslatorImpl(
    private val translationRepository: TranslationRepository,
    private val tweaksRepository: TweaksRepository,
    private val cacheManager: CacheManager,
    private val appScope: CoroutineScope,
) : DescriptionTranslator {
    private val _translations = MutableStateFlow<Map<String, String>>(emptyMap())
    override val translations: StateFlow<Map<String, String>> = _translations

    private val semaphore = Semaphore(MAX_CONCURRENT)
    private val stateMutex = Mutex()
    private val inFlight = mutableSetOf<String>()
    private val failed = mutableSetOf<String>()

    override fun request(text: String) {
        val source = text.trim()
        if (source.isEmpty() || source in _translations.value) return
        if (!stateMutex.tryLock()) return
        try {
            if (source in inFlight || source in failed) return
            inFlight += source
        } finally {
            stateMutex.unlock()
        }
        appScope.launch {
            try {
                translate(source)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                stateMutex.withLock { failed += source }
            } finally {
                stateMutex.withLock { inFlight -= source }
            }
        }
    }

    private suspend fun translate(source: String) {
        if (!tweaksRepository.getAutoTranslateEnabled().first()) return
        val target =
            sequenceOf(
                tweaksRepository.getAutoTranslateTargetLang().first(),
                tweaksRepository.getAppLanguage().first(),
                translationRepository.getDeviceLanguageCode(),
            ).mapNotNull { it?.trim() }.firstOrNull { it.isNotEmpty() } ?: return
        if (target.startsWith("zh", ignoreCase = true) && isMostlyCjk(source)) return

        val cacheKey = "desc-tr:$target:${fnvHash(source)}"
        cacheManager.get<String>(cacheKey)?.takeIf { it.isNotBlank() }?.let { cached ->
            publish(source, cached)
            return
        }

        val translated =
            semaphore.withPermit {
                translationRepository.translate(source, target).translatedText.trim()
            }
        if (translated.isEmpty() || translated == source) return
        cacheManager.put(cacheKey, translated, CACHE_TTL_MS)
        publish(source, translated)
    }

    private fun publish(
        source: String,
        translated: String,
    ) {
        _translations.update { current ->
            val next = LinkedHashMap(current)
            next[source] = translated
            while (next.size > MAX_MEMORY_ENTRIES) {
                next.remove(next.keys.first())
            }
            next
        }
    }

    private fun isMostlyCjk(text: String): Boolean {
        var cjk = 0
        var letters = 0
        for (ch in text) {
            if (ch.isLetter()) {
                letters++
                if (ch in '一'..'鿿' || ch in '぀'..'ヿ' || ch in '가'..'힯') cjk++
            }
        }
        return letters > 0 && cjk * 2 >= letters
    }

    private fun fnvHash(text: String): String {
        var hash = -3750763034362895579L
        for (ch in text) {
            hash = hash xor ch.code.toLong()
            hash *= 1099511628211L
        }
        return hash.toString(16)
    }

    private companion object {
        const val MAX_CONCURRENT = 5
        const val MAX_MEMORY_ENTRIES = 500
        const val CACHE_TTL_MS = 90L * 24 * 60 * 60 * 1000
    }
}
