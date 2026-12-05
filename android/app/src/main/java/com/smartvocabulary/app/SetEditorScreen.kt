package com.smartvocabulary.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun SetEditorScreen(state: LibraryState, viewModel: LibraryViewModel, modifier: Modifier) {
    val editor = state.editor ?: return
    val focus = LocalFocusManager.current
    val editable = editor.ready && !state.busy && editor.review == null
    val listState = rememberLazyListState()
    var scrollToNewCard by rememberSaveable { mutableStateOf(false) }
    var confirmDiscard by rememberSaveable { mutableStateOf(false) }
    val close = {
        if (!state.busy) {
            if (editor.hasChanges()) confirmDiscard = true
            else viewModel.closeEditor()
        }
    }
    BackHandler(onBack = close)
    LaunchedEffect(editor.draft.cards.size, scrollToNewCard) {
        if (scrollToNewCard && editor.draft.cards.isNotEmpty()) {
            // The title and description share the first list item.
            listState.scrollToItem(editor.draft.cards.size)
            scrollToNewCard = false
        }
    }

    Column(modifier.imePadding()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(if (editor.setId == null) R.string.new_set else R.string.edit_set),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
            )
            TextButton(onClick = close, enabled = !state.busy) { Text(stringResource(R.string.close)) }
            Button(
                onClick = {
                    focus.clearFocus()
                    viewModel.saveEditor()
                },
                enabled = editable && !editor.needsReview && state.autofillCardId == null,
            ) { Text(stringResource(R.string.save)) }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.autofillCardId != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.error != null) {
            Text(
                stringResource(state.error),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (state.autofillError != null) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(stringResource(state.autofillError), color = MaterialTheme.colorScheme.error)
                if (state.autofillError in listOf(
                        R.string.gemini_key_needed, R.string.gemini_key_rejected, R.string.gemini_key_storage_error,
                    )
                ) {
                    TextButton(onClick = viewModel::openGeminiSettings) {
                        Text(stringResource(R.string.gemini_key_settings))
                    }
                }
            }
        }
        if (editor.needsReview) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(stringResource(R.string.edit_conflict), style = MaterialTheme.typography.bodyMedium)
                OutlinedButton(
                    onClick = {
                        focus.clearFocus()
                        viewModel.reviewLatest()
                    },
                    enabled = !state.busy,
                ) { Text(stringResource(R.string.review_latest)) }
            }
        } else if (editor.reviewed) {
            Text(
                stringResource(R.string.edit_review_complete),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!editor.ready) {
            if (!state.busy) {
                TextButton(
                    onClick = viewModel::loadEditor,
                    modifier = Modifier.padding(horizontal = 16.dp),
                ) { Text(stringResource(R.string.retry)) }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                state = listState,
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = editor.draft.title,
                            onValueChange = { viewModel.editFields(title = it) },
                            label = { Text(stringResource(R.string.set_title_field)) },
                            singleLine = true,
                            enabled = editable,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = editor.draft.description,
                            onValueChange = { viewModel.editFields(description = it) },
                            label = { Text(stringResource(R.string.set_description_field)) },
                            enabled = editable,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                itemsIndexed(editor.draft.cards, key = { _, card -> card.id }) { index, card ->
                    CardDraftFields(
                        card, index, editable,
                        canAutofill = editable && !editor.needsReview && state.autofillCardId == null,
                        filling = state.autofillCardId == card.id,
                        viewModel = viewModel,
                    )
                }
                item {
                    OutlinedButton(
                        onClick = {
                            viewModel.addDraftCard()
                            scrollToNewCard = true
                        },
                        enabled = editable,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.add_card)) }
                }
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text(stringResource(R.string.discard_title)) },
            text = { Text(stringResource(R.string.discard_message)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    viewModel.closeEditor()
                }) { Text(stringResource(R.string.discard)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text(stringResource(R.string.continue_editing)) }
            },
        )
    }
    editor.review?.let { review ->
        ConflictDialog(review.conflict, viewModel::chooseConflict, viewModel::cancelReview)
    }
}

@Composable
private fun CardDraftFields(
    card: DraftCard,
    index: Int,
    editable: Boolean,
    canAutofill: Boolean,
    filling: Boolean,
    viewModel: LibraryViewModel,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.card_number, index + 1),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                )
                TextButton(
                    onClick = { viewModel.autofillCard(card.id) },
                    enabled = canAutofill && card.word.isNotBlank(),
                ) {
                    Text(stringResource(if (filling) R.string.autofill_in_progress else R.string.autofill_card_action))
                }
                TextButton(onClick = { viewModel.removeDraftCard(card.id) }, enabled = editable) {
                    Text(stringResource(R.string.remove_card))
                }
            }
            OutlinedTextField(
                value = card.word,
                onValueChange = { viewModel.editDraftCard(card.id, word = it) },
                label = { Text(stringResource(R.string.card_word)) },
                singleLine = true,
                enabled = editable,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = card.definition,
                onValueChange = { viewModel.editDraftCard(card.id, definition = it) },
                label = { Text(stringResource(R.string.card_definition)) },
                minLines = 2,
                enabled = editable,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun ConflictDialog(
    conflict: DraftConflict,
    onChoose: (ConflictChoice) -> Unit,
    onCancel: () -> Unit,
) {
    val heading = when (conflict.field) {
        ConflictField.Title -> stringResource(R.string.set_title_field)
        ConflictField.Description -> stringResource(R.string.set_description_field)
        ConflictField.Card -> conflict.word?.takeIf { it.isNotBlank() } ?: stringResource(R.string.untitled_card)
    }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(heading) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ConflictValue(stringResource(R.string.my_draft), conflict.mine)
                ConflictValue(stringResource(R.string.latest_saved), conflict.latest)
            }
        },
        confirmButton = {
            TextButton(onClick = { onChoose(ConflictChoice.Mine) }) { Text(stringResource(R.string.use_my_draft)) }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onCancel) { Text(stringResource(R.string.close)) }
                TextButton(onClick = { onChoose(ConflictChoice.Latest) }) {
                    Text(stringResource(R.string.use_latest))
                }
            }
        },
    )
}

@Composable
private fun ConflictValue(label: String, text: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Text(
            when {
                text == null -> stringResource(R.string.deleted_card)
                text.isBlank() -> stringResource(R.string.empty_edit_value)
                else -> text
            },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
