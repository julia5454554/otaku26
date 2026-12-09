package eu.kanade.tachiyomi.extension.pt.hqhentaiorg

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
    val type: List<FilterOption> = emptyList(),
    val status: List<FilterOption> = emptyList(),
    val genres: List<FilterOption> = emptyList(),
    val letters: List<FilterOption> = emptyList(),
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
        defaultIndex = options.indexOfFirst { it.value == "populares" }.coerceAtLeast(0),
    )

internal class TypeFilter(options: List<FilterOption>) : SelectFilter("Tipo", options)

internal class StatusFilter(options: List<FilterOption>) : SelectFilter("Status", options)

internal class LetterFilter(options: List<FilterOption>) : SelectFilter("Letra", options)

internal class GenreCheckBox(name: String, val value: String) : Filter.CheckBox(name)

internal class GenreFilter(options: List<FilterOption>) : Filter.Group<GenreCheckBox>("Gêneros", options.map { GenreCheckBox(it.name, it.value) }) {

    fun checked(): List<String> = state.filter { it.state }.map { it.value }
}
