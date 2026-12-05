package com.smartvocabulary.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
internal fun WordSearchScreen(state: LibraryState, viewModel: LibraryViewModel, modifier: Modifier) {
    val search = state.search ?: return
    val focus = LocalFocusManager.current
    val canSearch = search.query.isNotBlank() && !state.busy
    val submit = {
        if (canSearch) {
            focus.clearFocus()
            viewModel.submitWordSearch()
        }
    }

    LazyColumn(
        modifier = modifier.imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            OutlinedTextField(
                value = search.query,
                onValueChange = viewModel::updateWordQuery,
                label = { Text(stringResource(R.string.search_word_field)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
            )
        }
        item {
            Button(onClick = submit, enabled = canSearch, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.search))
            }
        }
        if (state.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (state.error != null) {
            item { Text(stringResource(state.error), color = MaterialTheme.colorScheme.error) }
        } else if (!state.busy && search.submitted && search.hits.isEmpty()) {
            item { Text(stringResource(R.string.no_word_matches)) }
        }
        items(search.hits, key = WordSearchHit::id) { hit ->
            Card(
                onClick = { viewModel.openSet(hit.studySet, focusCardId = hit.id) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(hit.word.orEmpty(), style = MaterialTheme.typography.titleMedium)
                    Text(setTitle(hit.studySet), style = MaterialTheme.typography.labelLarge)
                    if (!hit.definition.isNullOrBlank()) {
                        Text(
                            hit.definition,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
