package com.smartvocabulary.app

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
internal data class EditSetVersion(
    val id: String,
    val title: String?,
    val description: String?,
    @SerialName("edit_version") val version: Long,
)

@Serializable
internal data class EditSnapshot(
    @SerialName("set") val metadata: EditSetVersion,
    val cards: List<VocabularyCard>,
) {
    fun toDraft() = SetDraft(
        title = metadata.title.orEmpty(),
        description = metadata.description.orEmpty(),
        cards = cards.map { DraftCard(it.id, true, it.word.orEmpty(), it.definition.orEmpty()) },
    )
}

internal data class DraftCard(
    val id: String = UUID.randomUUID().toString(),
    val existing: Boolean = false,
    val word: String = "",
    val definition: String = "",
)

internal data class SetDraft(
    val title: String = "",
    val description: String = "",
    val cards: List<DraftCard> = emptyList(),
) {
    fun prepareSave(original: EditSnapshot?): SetSaveRequest {
        val savedTitle = title.trim()
        if (savedTitle.isEmpty()) throw DraftValidationException(DraftProblem.MissingTitle)
        val originalCards = original?.cards.orEmpty().associateBy(VocabularyCard::id)
        val validatedCards = cards.mapNotNull { card ->
            val previous = originalCards[card.id].takeIf { card.existing }
            if (previous != null) {
                SaveCard(
                    card.id,
                    existing = true,
                    word = if (card.word == previous.word.orEmpty()) previous.word else card.word.trim(),
                    definition = if (card.definition == previous.definition.orEmpty()) {
                        previous.definition
                    } else {
                        card.definition.trim()
                    },
                )
            } else {
                val word = card.word.trim()
                val definition = card.definition.trim()
                when {
                    word.isEmpty() && definition.isEmpty() -> null
                    word.isEmpty() || definition.isEmpty() -> throw DraftValidationException(DraftProblem.IncompleteCard)
                    else -> SaveCard(card.id, existing = false, word = word, definition = definition)
                }
            }
        }
        if (validatedCards.isEmpty()) throw DraftValidationException(DraftProblem.NoCards)
        val retainedIds = validatedCards.filter { it.existing }.mapTo(hashSetOf(), SaveCard::id)
        return SetSaveRequest(
            setId = original?.metadata?.id,
            version = original?.metadata?.version,
            title = savedTitle,
            description = description.trim(),
            cards = validatedCards,
            deletedIds = originalCards.keys.filterNot { it in retainedIds },
        )
    }
}

internal enum class DraftProblem { MissingTitle, IncompleteCard, NoCards }

internal class DraftValidationException(val problem: DraftProblem) : IllegalArgumentException()

internal data class SaveCard(val id: String, val existing: Boolean, val word: String?, val definition: String?)

internal data class SetSaveRequest(
    val setId: String?,
    val version: Long?,
    val title: String,
    val description: String,
    val cards: List<SaveCard>,
    val deletedIds: List<String>,
)

internal enum class ConflictChoice { Mine, Latest }

internal enum class ConflictField { Title, Description, Card }

internal data class DraftConflict(
    val key: String,
    val field: ConflictField,
    val word: String? = null,
    val mine: String?,
    val latest: String?,
)

internal data class DraftMerge(val draft: SetDraft, val conflict: DraftConflict?)

internal data class EditReview(
    val latest: EditSnapshot,
    val choices: Map<String, ConflictChoice>,
    val conflict: DraftConflict,
)

internal data class SetEditorState(
    val setId: String? = null,
    val original: EditSnapshot? = null,
    val draft: SetDraft = SetDraft(),
    val needsReview: Boolean = false,
    val review: EditReview? = null,
    val reviewed: Boolean = false,
) {
    val ready: Boolean get() = setId == null || original != null

    fun hasChanges(): Boolean {
        val initial = original?.toDraft() ?: SetDraft()
        val filledCards = draft.cards.filter { it.existing || it.word.isNotBlank() || it.definition.isNotBlank() }
        return initial != draft.copy(cards = filledCards)
    }
}

internal fun mergeDraft(
    original: EditSnapshot,
    draft: SetDraft,
    latest: EditSnapshot,
    choices: Map<String, ConflictChoice> = emptyMap(),
): DraftMerge {
    var firstConflict: DraftConflict? = null

    fun <T> mergeValue(base: T, mine: T, saved: T, conflict: () -> DraftConflict): T {
        if (mine == base) return saved
        if (saved == base || saved == mine) return mine
        val detail = conflict()
        return when (choices[detail.key]) {
            ConflictChoice.Mine -> mine
            ConflictChoice.Latest -> saved
            null -> {
                if (firstConflict == null) firstConflict = detail
                mine
            }
        }
    }

    val saved = latest.toDraft()
    val base = original.toDraft()
    val title = mergeValue(base.title, draft.title, saved.title) {
        DraftConflict("title", ConflictField.Title, mine = draft.title, latest = saved.title)
    }
    val description = mergeValue(base.description, draft.description, saved.description) {
        DraftConflict("description", ConflictField.Description, mine = draft.description, latest = saved.description)
    }

    val previousCards = base.cards.associateBy(DraftCard::id)
    val draftCards = draft.cards.associateBy(DraftCard::id)
    val savedCards = saved.cards.associateBy(DraftCard::id)
    val mergedCards = (savedCards.keys + previousCards.keys).mapNotNull { id ->
        val previous = previousCards[id]?.text()
        val mine = draftCards[id]?.text()
        val current = savedCards[id]?.text()
        val text = mergeValue(previous, mine, current) {
            DraftConflict(
                id,
                ConflictField.Card,
                word = (previous ?: current)?.word,
                mine = mine?.preview(),
                latest = current?.preview(),
            )
        } ?: return@mapNotNull null
        // A card deleted on the server can only be restored as a new row.
        val restoredId = if (current == null) UUID.randomUUID().toString() else id
        DraftCard(restoredId, existing = current != null, word = text.word, definition = text.definition)
    } + draft.cards.filter { !it.existing && it.id !in savedCards }
    return DraftMerge(SetDraft(title, description, mergedCards), firstConflict)
}

private data class CardText(val word: String, val definition: String) {
    fun preview(): String = listOf(word, definition).filter(String::isNotEmpty).joinToString("\n\n")
}

private fun DraftCard.text() = CardText(word, definition)
