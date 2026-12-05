package com.smartvocabulary.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun GeminiSettingsDialog(state: GeminiSettings, viewModel: LibraryViewModel) {
    var input by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = viewModel::closeGeminiSettings,
        title = { Text(stringResource(R.string.gemini_key_settings)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(if (state.hasKey) R.string.gemini_key_saved else R.string.gemini_key_needed))
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text(stringResource(R.string.gemini_api_key)) },
                    enabled = !state.busy,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                )
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.error != null) {
                    Text(stringResource(state.error), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    viewModel.saveGeminiKey(input)
                    if (GeminiKeyFormat.matches(input.trim())) input = ""
                },
                enabled = input.isNotBlank() && !state.busy,
            ) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            Row {
                if (state.hasKey) {
                    TextButton(onClick = viewModel::removeGeminiKey, enabled = !state.busy) {
                        Text(stringResource(R.string.remove_gemini_key))
                    }
                }
                TextButton(onClick = viewModel::closeGeminiSettings, enabled = !state.busy) {
                    Text(stringResource(R.string.close))
                }
            }
        },
    )
}
