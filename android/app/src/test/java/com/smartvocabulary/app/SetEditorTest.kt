package com.smartvocabulary.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SetEditorTest {
    private val apple = VocabularyCard("a", "apple", "fruit")
    private val pear = VocabularyCard("b", "pear", "배")

    @Test
    fun `independent changes merge against the latest card set version`() {
        val original = snapshot(apple)
        val draft = original.toDraft().copy(title = "My title")
        val edited = draft.copy(cards = listOf(draft.cards.single().copy(definition = "사과")))
        val latest = snapshot(apple, pear, version = 2, description = "saved on Windows")
        val merge = mergeDraft(original, edited, latest)

        assertNull(merge.conflict)
        assertEquals("My title", merge.draft.title)
        assertEquals("saved on Windows", merge.draft.description)
        assertEquals(listOf("사과", "배"), merge.draft.cards.map { it.definition })
        assertEquals(2L, merge.draft.prepareSave(latest).version)
        assertTrue(merge.draft.prepareSave(latest).deletedIds.isEmpty())
    }

    @Test
    fun `a local deletion conflicts with a remote edit and can keep either version`() {
        val original = snapshot(apple, pear)
        val draft = original.toDraft().copy(cards = listOf(original.toDraft().cards.last()))
        val latest = snapshot(apple.copy(definition = "사과"), pear, version = 2)
        val pending = checkNotNull(mergeDraft(original, draft, latest).conflict)

        assertNull(pending.mine)
        assertTrue(pending.latest.orEmpty().contains("사과"))
        assertEquals(listOf("b"), draft.cards.map { it.id })
        val saved = mergeDraft(original, draft, latest, mapOf(pending.key to ConflictChoice.Latest))
        val mine = mergeDraft(original, draft, latest, mapOf(pending.key to ConflictChoice.Mine))
        assertNull(saved.conflict)
        assertEquals(listOf("a", "b"), saved.draft.cards.map { it.id })
        assertEquals(listOf("a"), mine.draft.prepareSave(latest).deletedIds)
    }

    @Test
    fun `restoring a remotely deleted card creates a new id`() {
        val original = snapshot(apple, pear)
        val draft = original.toDraft().copy(
            cards = listOf(original.toDraft().cards.first().copy(definition = "내 수정"), original.toDraft().cards.last()),
        )
        val latest = snapshot(pear, version = 2)
        val pending = checkNotNull(mergeDraft(original, draft, latest).conflict)
        assertNull(pending.latest)

        val merged = mergeDraft(original, draft, latest, mapOf(pending.key to ConflictChoice.Mine))
        val restored = merged.draft.cards.single { it.word == "apple" }
        assertNotEquals(apple.id, restored.id)
        assertFalse(restored.existing)
        assertTrue(merged.draft.prepareSave(latest).deletedIds.isEmpty())
    }

    @Test
    fun `a card already committed on an earlier attempt is not added again`() {
        val original = snapshot(apple)
        val pending = DraftCard("b", word = "pear", definition = "배")
        val draft = original.toDraft().copy(cards = original.toDraft().cards + pending)
        val latest = snapshot(apple, pear, version = 2)
        val merged = mergeDraft(original, draft, latest)

        assertNull(merged.conflict)
        assertEquals(listOf("a", "b"), merged.draft.cards.map { it.id })
        assertTrue(merged.draft.cards.all { it.existing })
    }

    @Test
    fun `saving preserves untouched legacy values and rejects a partial new card`() {
        val original = snapshot(apple.copy(definition = null))
        val draft = original.toDraft()
        assertNull(draft.prepareSave(original).cards.single().definition)
        val incomplete = draft.copy(cards = draft.cards + DraftCard(word = "pear"))
        val error = assertThrows(DraftValidationException::class.java) { incomplete.prepareSave(original) }
        assertEquals(DraftProblem.IncompleteCard, error.problem)
        assertEquals(original.toDraft(), draft)
    }

    private fun snapshot(
        vararg cards: VocabularyCard,
        version: Long = 1,
        description: String = "",
    ): EditSnapshot = EditSnapshot(EditSetVersion("set-1", "Words", description, version), cards.toList())
}
