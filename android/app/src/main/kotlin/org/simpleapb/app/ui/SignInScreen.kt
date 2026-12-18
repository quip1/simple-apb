// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.simpleapb.app.App
import org.simpleapb.app.R
import org.simpleapb.app.data.SignInResult

@Composable
fun SignInScreen(onDone: () -> Unit) {
    val repo = App.instance.repo
    val scope = rememberCoroutineScope()
    var server by remember { mutableStateOf(repo.prefs.server?.removePrefix("http://") ?: "") }
    var user by remember { mutableStateOf(repo.prefs.username ?: "") }
    var pass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SignInResult?>(null) }

    fun go(discard: Boolean = false) {
        busy = true
        scope.launch {
            val r = repo.signIn(server, user, pass, discard)
            busy = false
            result = r
            if (r == SignInResult.Ok) onDone()
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
            Text(stringResource(R.string.sign_in_intro))
            OutlinedTextField(
                server,
                { server = it },
                label = { Text(stringResource(R.string.server_address)) },
                placeholder = { Text(stringResource(R.string.server_address_hint)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(user, { user = it }, label = { Text(stringResource(R.string.username)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(
                pass,
                { pass = it },
                label = { Text(stringResource(R.string.password)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            val error =
                when (val r = result) {
                    SignInResult.BadAddress -> stringResource(R.string.err_bad_address)
                    SignInResult.NotAServer -> stringResource(R.string.err_not_server)
                    is SignInResult.Unreachable -> stringResource(R.string.err_unreachable)
                    SignInResult.WrongPassword -> stringResource(R.string.err_wrong_password)
                    SignInResult.RateLimited -> stringResource(R.string.err_rate_limited)
                    is SignInResult.Failed -> stringResource(R.string.err_failed, r.detail)
                    else -> null
                }
            if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
            Button(onClick = { go() }, enabled = !busy && server.isNotBlank() && user.isNotBlank() && pass.isNotEmpty()) {
                if (busy) CircularProgressIndicator(Modifier.padding(end = 8.dp)) else Text(stringResource(R.string.sign_in))
            }
        }
    }

    val other = result as? SignInResult.OtherAccountUnsent
    if (other != null) {
        AlertDialog(
            onDismissRequest = { result = null },
            title = { Text(stringResource(R.string.other_account_title)) },
            text = { Text(pluralStringResource(R.plurals.other_account_body, other.count, other.count)) },
            confirmButton = { TextButton(onClick = { result = null; go(discard = true) }) { Text(stringResource(R.string.sign_in_anyway)) } },
            dismissButton = { TextButton(onClick = { result = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
