package zed.rainxch.core.presentation.components.cards

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import org.koin.core.context.GlobalContext
import zed.rainxch.core.domain.repository.DescriptionTranslator

@Composable
fun rememberTranslatedDescription(text: String): String {
    val translator =
        remember {
            try {
                GlobalContext.get().get<DescriptionTranslator>()
            } catch (_: Exception) {
                null
            }
        } ?: return text
    LaunchedEffect(text) {
        translator.request(text)
    }
    val translations by translator.translations.collectAsState()
    return translations[text.trim()] ?: text
}
