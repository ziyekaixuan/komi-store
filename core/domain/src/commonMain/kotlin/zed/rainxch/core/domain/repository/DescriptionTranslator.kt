package zed.rainxch.core.domain.repository

import kotlinx.coroutines.flow.StateFlow

interface DescriptionTranslator {
    val translations: StateFlow<Map<String, String>>

    fun request(text: String)
}
