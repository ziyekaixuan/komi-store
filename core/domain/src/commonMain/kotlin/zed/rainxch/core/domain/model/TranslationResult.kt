package zed.rainxch.core.domain.model

data class TranslationResult(
    val translatedText: String,
    val detectedSourceLanguage: String?,
)
