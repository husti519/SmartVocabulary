package com.smartvocabulary.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

@Composable
internal fun AccountScreen(state: LibraryState, viewModel: LibraryViewModel, modifier: Modifier) {
    val form = state.accountForm ?: return
    val enabled = !state.busy
    val signingUp = form.step in setOf(AccountStep.Signup, AccountStep.SignupCode)
    var email by rememberSaveable(form.step, form.email) { mutableStateOf(form.email) }
    var username by rememberSaveable { mutableStateOf(form.username) }
    var code by remember(form.step) { mutableStateOf("") }
    var password by remember(form.step) { mutableStateOf("") }
    var confirmation by remember(form.step) { mutableStateOf("") }
    BackHandler(onBack = viewModel::closeAccountForm)

    Column(
        modifier.imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            stringResource(if (signingUp) R.string.signup else R.string.password_reset),
            style = MaterialTheme.typography.headlineMedium,
        )
        when (form.step) {
            AccountStep.Signup, AccountStep.Recovery -> {
                if (signingUp) {
                    OutlinedTextField(
                        value = username, onValueChange = { username = it },
                        label = { Text(stringResource(R.string.username)) },
                        enabled = enabled, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = email, onValueChange = { email = it },
                    label = { Text(stringResource(R.string.email)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                    enabled = enabled, modifier = Modifier.fillMaxWidth(),
                )
                if (signingUp) {
                    AccountPassword(password, { password = it }, enabled, R.string.password)
                    Button(
                        onClick = { viewModel.signUp(email, password, username) },
                        enabled = enabled && email.isNotBlank() && username.isNotBlank() && password.length >= 6,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.signup)) }
                } else {
                    Button(
                        onClick = { viewModel.sendRecoveryCode(email) },
                        enabled = enabled && email.isNotBlank(), modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.send_recovery_code)) }
                }
            }
            AccountStep.SignupCode, AccountStep.RecoveryCode -> {
                Text(form.email)
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.filter { digit -> digit in '0'..'9' }.take(10) },
                    label = { Text(stringResource(R.string.email_code)) },
                    singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                )
                Button(
                    onClick = { viewModel.verifyAccountCode(code) },
                    enabled = enabled && code.length in 6..10, modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.verify_code)) }
                TextButton(onClick = viewModel::resendAccountCode, enabled = enabled) {
                    Text(stringResource(R.string.resend_code))
                }
            }
            AccountStep.NewPassword -> {
                AccountPassword(password, { password = it }, enabled, R.string.new_password)
                AccountPassword(confirmation, { confirmation = it }, enabled, R.string.confirm_new_password)
                if (confirmation.isNotEmpty() && confirmation != password) {
                    Text(stringResource(R.string.password_mismatch), color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = { viewModel.changeRecoveredPassword(password) },
                    enabled = enabled && password.length >= 6 && confirmation == password,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.save_new_password)) }
            }
        }
        if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.error != null) {
            Text(stringResource(state.error), color = MaterialTheme.colorScheme.error)
        } else if (state.accountNotice != null) {
            Text(stringResource(state.accountNotice))
        }
        TextButton(onClick = viewModel::closeAccountForm, enabled = enabled) {
            Text(stringResource(R.string.back_to_login))
        }
    }
}

@Composable
private fun AccountPassword(value: String, update: (String) -> Unit, enabled: Boolean, label: Int) {
    OutlinedTextField(
        value = value, onValueChange = update, label = { Text(stringResource(label)) },
        singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        visualTransformation = PasswordVisualTransformation(),
    )
}
