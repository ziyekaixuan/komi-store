package zed.rainxch.core.data.translation

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import zed.rainxch.core.domain.model.TranslationResult

internal class EdgeTranslator(
    private val httpClient: () -> HttpClient,
    private val json: Json,
) : Translator {
    override val maxChunkSize: Int = 3_000

    override suspend fun translate(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
    ): TranslationResult {
        val target = mapLanguageCode(targetLanguage)
        val source = mapSourceLanguageCode(sourceLanguage)
        val url =
            "https://edge.microsoft.com/translate/translatetext" +
                "?from=$source&to=$target&isEnterpriseClient=false"
        val requestBody: JsonArray =
            buildJsonArray {
                add(JsonPrimitive(text))
            }

        val response =
            httpClient().post(url) {
                header(HttpHeaders.UserAgent, "Mozilla/5.0")
                contentType(ContentType.Application.Json)
                setBody(requestBody.toString())
            }

        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            throw RuntimeException(
                "Microsoft Edge Translator HTTP ${response.status.value}: ${body.take(200)}",
            )
        }

        val parsed =
            try {
                json.parseToJsonElement(body)
            } catch (e: SerializationException) {
                throw RuntimeException(
                    "Microsoft Edge Translator returned non-JSON response: ${body.take(200)}",
                    e,
                )
            }

        val first =
            parsed.jsonArray.firstOrNull()?.jsonObject
                ?: throw RuntimeException("Microsoft Edge Translator response empty")
        val translation =
            first["translations"]
                ?.jsonArray
                ?.firstOrNull()
                ?.jsonObject
                ?.get("text")
                ?.jsonPrimitive
                ?.content
                ?: throw RuntimeException("Microsoft Edge Translator response missing translation text")
        val detected =
            first["detectedLanguage"]
                ?.jsonObject
                ?.get("language")
                ?.jsonPrimitive
                ?.content
                ?.lowercase()
                ?.takeIf { it.isNotBlank() }

        return TranslationResult(
            translatedText = translation,
            detectedSourceLanguage = detected,
        )
    }

    private fun mapLanguageCode(code: String): String =
        when (code.lowercase()) {
            "zh", "zh-cn", "zh-hans" -> "zh-Hans"
            "zh-tw", "zh-hant" -> "zh-Hant"
            "pt", "pt-br" -> "pt-br"
            "pt-pt" -> "pt-pt"
            "no" -> "nb"
            "sr-cyrl" -> "sr-Cyrl"
            "sr-latn" -> "sr-Latn"
            else -> code.lowercase()
        }

    private fun mapSourceLanguageCode(code: String): String =
        when (code.lowercase()) {
            "", "auto" -> ""
            else -> mapLanguageCode(code)
        }
}
