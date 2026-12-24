package zed.rainxch.core.data.translation

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.isSuccess
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import zed.rainxch.core.domain.model.TranslationResult

internal class GoogleTranslator(
    private val httpClient: () -> HttpClient,
    private val json: Json,
) : Translator {
    override val maxChunkSize: Int = 2_000

    override suspend fun translate(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
    ): TranslationResult {
        val response =
            httpClient().submitForm(
                url = "https://translate.googleapis.com/translate_a/single",
                formParameters =
                    Parameters.build {
                        append("client", "gtx")
                        append("sl", mapSourceLanguageCode(sourceLanguage))
                        append("tl", mapLanguageCode(targetLanguage))
                        append("dt", "t")
                        append("ie", "UTF-8")
                        append("oe", "UTF-8")
                        append("q", text)
                    },
            ) {
                header(HttpHeaders.UserAgent, "Mozilla/5.0")
            }

        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            throw RuntimeException(
                "Google Translate HTTP ${response.status.value}: ${body.take(200)}",
            )
        }

        val root =
            try {
                json.parseToJsonElement(body).jsonArray
            } catch (e: SerializationException) {
                throw RuntimeException(
                    "Google Translate returned non-JSON response: ${body.take(200)}",
                    e,
                )
            } catch (e: IllegalStateException) {
                throw RuntimeException(
                    "Google Translate returned unexpected response: ${body.take(200)}",
                    e,
                )
            }
        val segments =
            root.firstOrNull()?.takeIf { it !is JsonNull }?.jsonArray
                ?: throw RuntimeException("Google Translate response missing segments")
        val translated =
            segments.joinToString("") { segment ->
                val first = segment.jsonArray.firstOrNull()
                if (first == null || first is JsonNull) {
                    ""
                } else {
                    first.jsonPrimitive.content
                }
            }
        val detected =
            root.getOrNull(2)
                ?.takeIf { it !is JsonNull }
                ?.jsonPrimitive
                ?.content
                ?.takeIf { it.isNotBlank() }

        return TranslationResult(
            translatedText = translated,
            detectedSourceLanguage = detected,
        )
    }

    private fun mapLanguageCode(code: String): String =
        when (code.lowercase()) {
            "zh", "zh-hans" -> "zh-CN"
            "zh-hant" -> "zh-TW"
            else -> code
        }

    private fun mapSourceLanguageCode(code: String): String =
        when (code.lowercase()) {
            "", "auto" -> "auto"
            else -> mapLanguageCode(code)
        }
}
