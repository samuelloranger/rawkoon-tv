package cloud.rawkoon.tv.screens

import android.content.Context
import cloud.rawkoon.tv.R
import cloud.rawkoon.tv.jellyfin.LibraryFilter
import cloud.rawkoon.tv.jellyfin.LibraryQuery
import cloud.rawkoon.tv.jellyfin.LibrarySort
import cloud.rawkoon.tv.jellyfin.StudioRef
import cloud.rawkoon.tv.jellyfin.withSort
import cloud.rawkoon.tv.ui.ChoiceDialog

fun sortLabel(sort: LibrarySort) = when (sort) {
    LibrarySort.ADDED -> R.string.library_sort_added
    LibrarySort.TITLE -> R.string.library_sort_title
    LibrarySort.YEAR -> R.string.library_sort_year
    LibrarySort.RATING -> R.string.library_sort_rating
}

fun filterLabel(filter: LibraryFilter) = when (filter) {
    LibraryFilter.ALL -> R.string.library_filter_all
    LibraryFilter.UNWATCHED -> R.string.library_filter_unwatched
    LibraryFilter.FAVORITES -> R.string.library_filter_favorites
}

/** The sort choices: each order, and reversing it. [apply] takes the query a choice leads to. */
fun sortDialog(context: Context, query: LibraryQuery, apply: (LibraryQuery) -> Unit): ChoiceDialog {
    val sorts = LibrarySort.entries
    val current = sorts.indexOf(query.sort)
    val choices = sorts.map { sort -> context.getString(sortLabel(sort)) to { apply(query.withSort(sort)) } } +
        (context.getString(if (query.reverse) R.string.library_reverse_on else R.string.library_reverse_off) to { apply(query.copy(reverse = !query.reverse)) })
    return ChoiceDialog(context, context.getString(R.string.library_sort_dialog), choices, selected = if (query.reverse) sorts.size else current)
}

/**
 * The filter choices: what to show (all, unwatched, favorites) and, under them, the genre, studio
 * and year the grid is narrowed to. Picking one of the last three opens its own list; [apply] takes
 * the query a choice leads to. "All" means the whole library: it also drops genre, studio and
 * year, and it is not checked while one of them still narrows the grid.
 */
fun filterDialog(
    context: Context,
    query: LibraryQuery,
    openGenres: () -> Unit,
    openStudios: () -> Unit,
    openYears: () -> Unit,
    apply: (LibraryQuery) -> Unit,
): ChoiceDialog {
    val filters = LibraryFilter.entries
    val any = context.getString(R.string.library_filter_any)
    val choices = buildList {
        filters.forEach { filter ->
            add(context.getString(filterLabel(filter)) to {
                apply(
                    if (filter == LibraryFilter.ALL) query.copy(filter = filter, genre = null, studio = null, year = null)
                    else query.copy(filter = filter)
                )
            })
        }
        add(context.getString(R.string.library_filter_genre, query.genre ?: any) to openGenres)
        add(context.getString(R.string.library_filter_studio, query.studio?.name ?: any) to openStudios)
        add(context.getString(R.string.library_filter_year, query.year?.toString() ?: any) to openYears)
        if (query.hasBrowse) add(context.getString(R.string.library_filter_clear_browse) to { apply(query.copy(genre = null, studio = null, year = null)) })
    }
    return ChoiceDialog(context, context.getString(R.string.library_filter_dialog), choices, selected = if (query.filter == LibraryFilter.ALL && query.hasBrowse) -1 else filters.indexOf(query.filter))
}

/** The genres the library holds, with "Any" first to drop the genre. */
fun genreDialog(context: Context, current: String?, genres: List<String>, apply: (String?) -> Unit): ChoiceDialog {
    val values = listOf<String?>(null) + genres
    val any = context.getString(R.string.library_filter_any)
    return ChoiceDialog(
        context,
        context.getString(R.string.library_filter_genre, current ?: any),
        values.map { genre -> (genre ?: any) to { apply(genre) } },
        selected = values.indexOf(current),
    )
}

/** The studios the library holds, with "Any" first to drop the studio. */
fun studioDialog(context: Context, current: StudioRef?, studios: List<StudioRef>, apply: (StudioRef?) -> Unit): ChoiceDialog {
    val values = listOf<StudioRef?>(null) + studios
    val any = context.getString(R.string.library_filter_any)
    return ChoiceDialog(
        context,
        context.getString(R.string.library_filter_studio, current?.name ?: any),
        values.map { studio -> (studio?.name ?: any) to { apply(studio) } },
        selected = values.indexOf(current),
    )
}

/** The years the library holds, newest first, with "Any" first to drop the year. */
fun yearDialog(context: Context, current: Int?, years: List<Int>, apply: (Int?) -> Unit): ChoiceDialog {
    val values = listOf<Int?>(null) + years
    val any = context.getString(R.string.library_filter_any)
    return ChoiceDialog(
        context,
        context.getString(R.string.library_filter_year, current?.toString() ?: any),
        values.map { year -> (year?.toString() ?: any) to { apply(year) } },
        selected = values.indexOf(current),
    )
}
