package com.smartvocabulary.app

import androidx.annotation.StringRes

internal enum class StudySetSort(@param:StringRes @get:StringRes val label: Int) {
    Latest(R.string.set_sort_latest),
    Oldest(R.string.set_sort_oldest),
    Alphabetical(R.string.set_sort_az),
    ReverseAlphabetical(R.string.set_sort_za);

    // The repository returns the complete list in newest-first creation order.
    fun applyTo(newestFirst: List<StudySet>): List<StudySet> = when (this) {
        Latest -> newestFirst
        Oldest -> newestFirst.asReversed()
        Alphabetical -> newestFirst.sortedBy { it.title.orEmpty().lowercase() }
        ReverseAlphabetical -> newestFirst.sortedByDescending { it.title.orEmpty().lowercase() }
    }
}
