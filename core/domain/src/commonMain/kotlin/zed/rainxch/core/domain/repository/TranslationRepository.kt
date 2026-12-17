package zed.rainxch.core.domain.repository

import zed.rainxch.core.domain.model.TranslationResult

interface TranslationRepository {
    suspend fun translate(
        text: String,
        targetLanguage: String,
        sourceLanguage: String = "auto",
    ): TranslationResult

    fun getDeviceLanguageCode(): String
}
