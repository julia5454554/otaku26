package eu.kanade.tachiyomi.extension.pt.hq18

import eu.kanade.tachiyomi.source.model.Filter
import kotlinx.serialization.Serializable

@Serializable
data class FilterOption(
    val name: String,
    val value: String,
)

@Serializable
data class FilterData(
    val order: List<FilterOption> = emptyList(),
    val genres: List<FilterOption> = emptyList(),
)

internal open class SelectFilter(
    name: String,
    options: List<FilterOption>,
    defaultIndex: Int = 0,
) : Filter.Select<String>(name, options.map { it.name }.toTypedArray(), defaultIndex) {

    private val optionValues = options.map { it.value }

    fun selected(): String = optionValues.getOrNull(state).orEmpty()
}

internal class OrderFilter(options: List<FilterOption>) :
    SelectFilter(
        name = "Ordenar",
        options = options,
        defaultIndex = options.indexOfFirst { it.value == "mais-lidos" }.coerceAtLeast(0),
    )

internal class GenreCheckBox(name: String, val value: String) : Filter.CheckBox(name)

internal class GenreFilter(options: List<FilterOption>) : Filter.Group<GenreCheckBox>("Gêneros", options.map { GenreCheckBox(it.name, it.value) }) {

    fun checked(): List<String> = state.filter { it.state }.map { it.value }
}
