package com.smartvocabulary.app

import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private val libraryViewModel by viewModels<LibraryViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SmartVocabularyApp(libraryViewModel)
        }
    }
}

private val LightColors = lightColorScheme(
    background = Color(0xFFF7F8FA),
    onBackground = Color(0xFF2C3E50),
)

private val DarkColors = darkColorScheme(
    background = Color(0xFF121A23),
    onBackground = Color(0xFFEAF0F6),
)

@Composable
private fun SmartVocabularyApp(viewModel: LibraryViewModel) {
    val state by viewModel.state.collectAsState()
    val selected = state.selectedSet
    BackHandler(enabled = state.editor == null && (selected != null || state.search != null)) {
        when {
            state.study != null -> viewModel.endStudy()
            selected != null -> viewModel.closeSet()
            else -> viewModel.closeWordSearch()
        }
    }

    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                if (state.signedIn && state.editor == null) LibraryBar(state, viewModel)
            },
        ) { insets ->
            val content = Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets)
            when {
                !state.signedIn && state.accountForm != null -> AccountScreen(state, viewModel, content)
                !state.signedIn -> LoginScreen(state, viewModel, content)
                state.editor != null -> SetEditorScreen(state, viewModel, content)
                state.study != null -> StudyScreen(state, viewModel, content)
                state.selectedSet == null && state.search != null -> WordSearchScreen(state, viewModel, content)
                else -> LibraryScreen(state, viewModel, content)
            }
        }
        state.geminiSettings?.let { GeminiSettingsDialog(it, viewModel) }
    }
}

@Composable
private fun LoginScreen(
    state: LibraryState,
    viewModel: LibraryViewModel,
    modifier: Modifier,
) {
    var email by rememberSaveable { mutableStateOf(state.loginEmail) }
    var password by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val canEdit = state.configured && !state.busy
    val canSubmit = canEdit && email.isNotBlank() && password.isNotEmpty()
    val submit = {
        if (canSubmit) {
            focus.clearFocus()
            viewModel.signIn(email, password)
        }
    }

    Column(
        modifier = modifier.imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
        OutlinedTextField(
            value = email,
            onValueChange = { email = it },
            label = { Text(stringResource(R.string.email)) },
            singleLine = true,
            enabled = canEdit,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
        )
        OutlinedTextField(
            value = password,
            onValueChange = { password = it },
            label = { Text(stringResource(R.string.password)) },
            singleLine = true,
            enabled = canEdit,
            modifier = Modifier.fillMaxWidth(),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
        )
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                value = state.rememberEmail,
                enabled = canEdit,
                role = Role.Checkbox,
                onValueChange = viewModel::setRememberEmail,
            ),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = state.rememberEmail, onCheckedChange = null, enabled = canEdit)
            Text(stringResource(R.string.remember_email))
        }
        Button(onClick = submit, enabled = canSubmit, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.login))
        }
        if (state.busy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        val error = if (state.configured) state.error else R.string.connection_missing
        if (error != null) {
            Text(stringResource(error), color = MaterialTheme.colorScheme.error)
        } else if (state.accountNotice != null) {
            Text(stringResource(state.accountNotice))
        }
        if (state.configured) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = { viewModel.openAccountForm(AccountStep.Signup, email) },
                    enabled = !state.busy,
                ) { Text(stringResource(R.string.signup)) }
                TextButton(
                    onClick = { viewModel.openAccountForm(AccountStep.Recovery, email) },
                    enabled = !state.busy,
                ) { Text(stringResource(R.string.password_reset)) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LibraryBar(state: LibraryState, viewModel: LibraryViewModel) {
    val selected = state.selectedSet
    val searching = state.search != null && selected == null
    TopAppBar(
        title = {
            Text(
                text = when {
                    searching -> stringResource(R.string.word_search)
                    selected != null -> setTitle(selected)
                    else -> stringResource(R.string.my_sets)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        navigationIcon = {
            if (state.study != null) {
                TextButton(onClick = viewModel::endStudy) { Text(stringResource(R.string.back_to_set)) }
            } else if (selected != null) {
                TextButton(onClick = viewModel::closeSet, enabled = !state.deletingSet) {
                    Text(stringResource(if (state.search != null) R.string.back_to_search else R.string.back_to_sets))
                }
            } else if (searching) {
                TextButton(onClick = viewModel::closeWordSearch) { Text(stringResource(R.string.back_to_sets)) }
            }
        },
        actions = {
            if (state.study == null && !searching) {
                TextButton(onClick = viewModel::refresh, enabled = !state.busy) {
                    Text(stringResource(R.string.refresh))
                }
            }
            if (selected == null && !searching) {
                TextButton(onClick = viewModel::signOut, enabled = !state.busy && !state.savingStar) {
                    Text(stringResource(R.string.logout))
                }
            }
        },
    )
}

@Composable
private fun LibraryScreen(state: LibraryState, viewModel: LibraryViewModel, modifier: Modifier) {
    val selected = state.selectedSet
    val sortedSets = remember(state.sets, state.setSort) { state.setSort.applyTo(state.sets) }
    var confirmDelete by rememberSaveable(selected?.id) { mutableStateOf(false) }
    val setsScroll = rememberLazyListState()
    val cardsScroll = key(selected?.id) { rememberLazyListState() }
    val focusCard = state.focusCardId
    LaunchedEffect(selected?.id, focusCard, state.busy, state.cards.size) {
        if (selected != null && focusCard != null && !state.busy && state.error == null) {
            val index = state.cards.indexOfFirst { it.id == focusCard }
            if (index >= 0) {
                val controls = if (selected.description.isNullOrBlank()) 1 else 2
                cardsScroll.scrollToItem(controls + index)
            }
        }
    }
    if (selected != null && confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_set_title)) },
            text = { Text(stringResource(R.string.delete_set_message, setTitle(selected))) },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.cancel_set_delete))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        viewModel.deleteSelectedSet()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Text(stringResource(R.string.delete_set))
                }
            },
        )
    }
    LazyColumn(
        modifier = modifier,
        state = if (selected == null) setsScroll else cardsScroll,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.busy) item { LinearProgressIndicator(modifier = Modifier.fillMaxWidth()) }
        if (state.error != null) {
            item { Text(stringResource(state.error), color = MaterialTheme.colorScheme.error) }
        }
        if (selected == null) {
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = viewModel::createSet,
                        enabled = !state.busy,
                        modifier = Modifier.weight(1f),
                    ) { Text(stringResource(R.string.new_set)) }
                    OutlinedButton(onClick = viewModel::openWordSearch, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.word_search))
                    }
                }
            }
            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SetSortMenu(state.setSort, viewModel::setStudySetSort)
                    TextButton(onClick = viewModel::openGeminiSettings) {
                        Text(stringResource(R.string.gemini_key_settings))
                    }
                }
            }
            if (!state.busy && state.error == null && state.sets.isEmpty()) {
                item { Text(stringResource(R.string.no_sets)) }
            }
            items(sortedSets, key = { it.id }) { studySet ->
                Card(onClick = { viewModel.openSet(studySet) }, modifier = Modifier.fillMaxWidth()) {
                    LibraryRow(setTitle(studySet), studySet.description)
                }
            }
        } else {
            selected.description?.takeIf { it.isNotBlank() }?.let { description ->
                item { Text(description, style = MaterialTheme.typography.bodyMedium) }
            }
            item {
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = viewModel::editSelectedSet,
                            enabled = !state.busy,
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.edit_set)) }
                        Button(
                            onClick = viewModel::startStudy,
                            enabled = !state.busy && state.cards.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.start_study))
                        }
                    }
                    TextButton(
                        onClick = { confirmDelete = true },
                        enabled = !state.busy && !state.savingStar,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text(stringResource(R.string.delete_set))
                    }
                }
            }
            if (!state.busy && state.error == null && state.cards.isEmpty()) {
                item { Text(stringResource(R.string.no_cards)) }
            }
            items(state.cards, key = { it.id }) { card ->
                val colors = if (card.id == focusCard) {
                    CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                } else {
                    CardDefaults.cardColors()
                }
                Card(modifier = Modifier.fillMaxWidth(), colors = colors) {
                    LibraryRow(
                        card.word?.takeIf { it.isNotBlank() } ?: stringResource(R.string.untitled_card),
                        card.definition,
                    )
                }
            }
        }
    }
}

@Composable
private fun SetSortMenu(sort: StudySetSort, onSelect: (StudySetSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) {
            Text(stringResource(R.string.set_sort, stringResource(sort.label)))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            StudySetSort.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(option.label)) },
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                )
            }
        }
    }
}

@Composable
internal fun setTitle(studySet: StudySet): String =
    studySet.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.untitled_set)

@Composable
private fun LibraryRow(title: String, description: String?) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (title.isNotBlank()) Text(title, style = MaterialTheme.typography.titleMedium)
        if (!description.isNullOrBlank()) Text(description, style = MaterialTheme.typography.bodyMedium)
    }
}
