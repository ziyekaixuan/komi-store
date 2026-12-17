package zed.rainxch.core.presentation.components.text

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.flow.Flow
import org.koin.core.context.GlobalContext
import zed.rainxch.core.domain.repository.FONT_SCALE_PERCENT_DEFAULT
import zed.rainxch.core.domain.repository.TweaksRepository

@Composable
private fun FontScaleProvider(
    percentFlow: (TweaksRepository) -> Flow<Int>,
    content: @Composable () -> Unit,
) {
    val repository =
        remember {
            try {
                GlobalContext.get().get<TweaksRepository>()
            } catch (_: Exception) {
                null
            }
        }
    if (repository == null) {
        content()
        return
    }
    val percent by remember(repository) { percentFlow(repository) }
        .collectAsState(initial = FONT_SCALE_PERCENT_DEFAULT)
    val baseDensity = LocalDensity.current
    val scaledDensity =
        remember(baseDensity, percent) {
            Density(
                density = baseDensity.density,
                fontScale = baseDensity.fontScale * percent / 100f,
            )
        }
    CompositionLocalProvider(LocalDensity provides scaledDensity) {
        content()
    }
}

/** Scales card/header description text by the description font size setting. */
@Composable
fun DescriptionFontScale(content: @Composable () -> Unit) {
    FontScaleProvider(percentFlow = { it.getDescriptionFontScalePercent() }, content = content)
}

/** Scales README/release-notes body text by the detail font size setting. */
@Composable
fun DetailFontScale(content: @Composable () -> Unit) {
    FontScaleProvider(percentFlow = { it.getDetailFontScalePercent() }, content = content)
}
