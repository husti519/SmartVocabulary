package com.smartvocabulary.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StudyScreen(state: LibraryState, viewModel: LibraryViewModel, modifier: Modifier) {
    val study = state.study ?: return
    val card = state.cards.firstOrNull { it.id == study.currentId }
    val pronunciation = rememberPronunciation(card?.id)
    val scroll = rememberScrollState()
    LaunchedEffect(card?.id, study.showingDefinition) { scroll.scrollTo(0) }

    Column(
        modifier = modifier.verticalScroll(scroll).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = study.shuffled,
                onClick = viewModel::toggleShuffle,
                enabled = study.shuffled || study.cardIds.size > 1,
                label = { Text(stringResource(R.string.shuffle_cards)) },
            )
            FilterChip(
                selected = study.starredOnly,
                onClick = viewModel::toggleStarFilter,
                label = { Text(stringResource(R.string.starred_only)) },
            )
        }

        if (card == null) {
            Text(stringResource(if (study.starredOnly) R.string.no_starred_cards else R.string.no_cards))
        } else {
            Text(
                stringResource(R.string.study_progress, study.index + 1, study.cardIds.size),
                style = MaterialTheme.typography.titleSmall,
            )
            StudyCard(card, study.showingDefinition, viewModel::flipCard)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            ) {
                val word = card.word.orEmpty()
                OutlinedButton(
                    onClick = { pronunciation?.speak(word) },
                    enabled = word.isNotBlank() && pronunciation?.status == VoiceStatus.Ready,
                ) {
                    Text(stringResource(R.string.pronounce_word))
                }
                FilterChip(
                    selected = card.isStarred,
                    onClick = viewModel::toggleCurrentStar,
                    enabled = !state.savingStar,
                    label = {
                        Text(stringResource(if (card.isStarred) R.string.remove_star else R.string.add_star))
                    },
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = { viewModel.moveCard(-1) },
                    enabled = study.index > 0,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.previous_card))
                }
                Button(
                    onClick = { viewModel.moveCard(1) },
                    enabled = study.index < study.cardIds.lastIndex,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.next_card))
                }
            }
            if (pronunciation?.status == VoiceStatus.Unavailable && !card.word.isNullOrBlank()) {
                Text(stringResource(R.string.voice_unavailable), color = MaterialTheme.colorScheme.error)
            } else if (pronunciation?.playbackFailed == true) {
                Text(stringResource(R.string.voice_playback_failed), color = MaterialTheme.colorScheme.error)
            }
        }
        if (state.savingStar) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.error != null) {
            Text(stringResource(state.error), color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun StudyCard(card: VocabularyCard, showingDefinition: Boolean, onFlip: () -> Unit) {
    val text = if (showingDefinition) card.definition else card.word
    val emptyText = if (showingDefinition) R.string.empty_definition else R.string.untitled_card
    val textSpacing = 12.dp
    val contentModifier = if (showingDefinition) {
        // Keep the definition and its hint at their original positions.
        val labelHeight = with(LocalDensity.current) { MaterialTheme.typography.labelLarge.lineHeight.toDp() }
        Modifier.fillMaxWidth().padding(top = labelHeight + textSpacing)
    } else {
        Modifier.padding(top = 64.dp)
    }
    Card(
        onClick = onFlip,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(textSpacing, Alignment.CenterVertically),
        ) {
            Text(
                text = text?.takeIf { it.isNotBlank() } ?: stringResource(emptyText),
                modifier = contentModifier,
                style = if (showingDefinition) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.headlineMedium,
            )
            Text(
                stringResource(if (showingDefinition) R.string.show_word else R.string.show_definition),
                modifier = if (showingDefinition) Modifier else Modifier.padding(top = 24.dp),
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun rememberPronunciation(cardId: String?): StudyPronunciation? {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var instance by remember { mutableStateOf<StudyPronunciation?>(null) }
    DisposableEffect(context, lifecycle) {
        val voice = StudyPronunciation(context)
        instance = voice
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) voice.stop()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            voice.close()
        }
    }
    val voice = instance
    DisposableEffect(voice, cardId) {
        onDispose { voice?.stop() }
    }
    return voice
}
