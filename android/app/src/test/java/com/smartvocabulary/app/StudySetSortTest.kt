package com.smartvocabulary.app

import org.junit.Assert.assertEquals
import org.junit.Test

class StudySetSortTest {
    @Test
    fun `creation order and case independent title order can be selected`() {
        val newestFirst = listOf(
            StudySet("4", "zebra", null),
            StudySet("3", "Alpha", null),
            StudySet("2", "beta", null),
            StudySet("1", "alpha", null),
        )

        assertEquals(listOf("4", "3", "2", "1"), StudySetSort.Latest.applyTo(newestFirst).map { it.id })
        assertEquals(listOf("1", "2", "3", "4"), StudySetSort.Oldest.applyTo(newestFirst).map { it.id })
        assertEquals(listOf("3", "1", "2", "4"), StudySetSort.Alphabetical.applyTo(newestFirst).map { it.id })
        assertEquals(listOf("4", "2", "3", "1"), StudySetSort.ReverseAlphabetical.applyTo(newestFirst).map { it.id })
    }
}
