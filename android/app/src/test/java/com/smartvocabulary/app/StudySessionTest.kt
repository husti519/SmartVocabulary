package com.smartvocabulary.app

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StudySessionTest {
    private val cards = listOf(
        VocabularyCard("a", "apple", "사과", true),
        VocabularyCard("b", "book", "책", false),
        VocabularyCard("c", "cloud", "구름", null),
    )

    @Test
    fun `moving between cards resets the face and respects the deck boundaries`() {
        val first = StudySession().withCards(cards)
        assertEquals(first, first.moveBy(-1))
        assertTrue(first.flip().showingDefinition)
        val next = first.flip().moveBy(1)
        assertEquals("b", next.currentId)
        assertFalse(next.showingDefinition)
        val last = next.moveBy(1)
        assertEquals(last, last.moveBy(1))
    }

    @Test
    fun `shuffle restarts from the front and turning it off restores the original order`() {
        val twoCards = cards.take(2)
        val original = StudySession().withCards(twoCards)
        val shuffled = original.flip().toggleShuffle(twoCards, Random(0))
        assertNotEquals(original.cardIds, shuffled.cardIds)
        assertEquals(original.cardIds.toSet(), shuffled.cardIds.toSet())
        assertFalse(shuffled.showingDefinition)
        val restored = shuffled.toggleShuffle(twoCards)
        assertEquals(original.cardIds, restored.cardIds)
        assertEquals(shuffled.currentId, restored.currentId)
    }

    @Test
    fun `unstarred cards leave the starred deck after a confirmed update`() {
        val starred = StudySession().withCards(cards).toggleStarFilter(cards)
        assertEquals(listOf("a"), starred.cardIds)
        val updated = listOf(cards.first().copy(starred = false)) + cards.drop(1)
        val empty = starred.flip().withCards(updated)
        assertTrue(empty.cardIds.isEmpty())
        assertNull(empty.currentId)
        assertFalse(empty.showingDefinition)
        assertEquals(cards.map { it.id }, empty.toggleStarFilter(updated).cardIds)
    }
}
