package eu.kanade.tachiyomi.extension.pt.mundohentai

import eu.kanade.tachiyomi.source.model.Filter

internal class SelectFilter(
    name: String,
    private val options: Array<Pair<String, String>>,
) : Filter.Select<String>(
    name,
    options.map { it.first }.toTypedArray(),
) {
    fun selectedValue(): String = options.getOrNull(state)?.second.orEmpty()
}
