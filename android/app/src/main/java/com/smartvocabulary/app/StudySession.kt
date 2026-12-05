package com.smartvocabulary.app

import kotlin.random.Random

internal data class StudySession(
    val cardIds: List<String> = emptyList(),
    val index: Int = 0,
    val showingDefinition: Boolean = false,
    val shuffled: Boolean = false,
    val starredOnly: Boolean = false,
) {
    val currentId: String? get() = cardIds.getOrNull(index)

    fun flip(): StudySession =
        if (currentId == null) this else copy(showingDefinition = !showingDefinition)

    fun moveBy(step: Int): StudySession {
        val nextIndex = index + step
        return if (nextIndex in cardIds.indices && nextIndex != index) {
            copy(index = nextIndex, showingDefinition = false)
        } else {
            this
        }
    }

    fun toggleShuffle(cards: List<VocabularyCard>, random: Random = Random.Default): StudySession {
        if (shuffled) return copy(shuffled = false).withCards(cards)
        if (cardIds.size < 2) return this
        val randomOrder = cardIds.shuffled(random)
        val newOrder = if (randomOrder == cardIds) randomOrder.drop(1) + randomOrder.first() else randomOrder
        return copy(shuffled = true, cardIds = newOrder, index = 0, showingDefinition = false)
    }

    fun toggleStarFilter(cards: List<VocabularyCard>): StudySession =
        copy(starredOnly = !starredOnly).withCards(cards)

    fun withCards(cards: List<VocabularyCard>): StudySession {
        val eligibleIds = cards.asSequence()
            .filter { !starredOnly || it.isStarred }
            .map(VocabularyCard::id)
            .toList()
        val updatedIds = if (shuffled) {
            val eligible = eligibleIds.toHashSet()
            val retained = cardIds.filter { it in eligible }
            val previouslyShown = retained.toHashSet()
            retained + eligibleIds.filterNot { it in previouslyShown }.shuffled()
        } else {
            eligibleIds
        }
        val currentIndex = currentId?.let(updatedIds::indexOf)?.takeIf { it >= 0 }
        return copy(
            cardIds = updatedIds,
            index = currentIndex ?: index.coerceAtMost(updatedIds.lastIndex.coerceAtLeast(0)),
            showingDefinition = currentIndex != null && showingDefinition,
        )
    }
}
