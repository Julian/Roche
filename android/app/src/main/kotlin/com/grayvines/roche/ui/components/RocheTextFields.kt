package com.grayvines.roche.ui.components

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle

internal fun reconcilePendingTextEmit(
    pendingEmits: ArrayDeque<String>,
    incomingValue: String,
    currentStateText: String,
): Boolean {
    val matchIndex = pendingEmits.indexOf(incomingValue)
    if (matchIndex >= 0) {
        repeat(matchIndex + 1) { pendingEmits.removeFirst() }
        return false
    }
    if (currentStateText != incomingValue) {
        pendingEmits.clear()
        return true
    }
    return false
}

@Composable
internal fun rememberSyncedTextFieldState(
    value: String,
    onValueChange: (String) -> Unit,
): TextFieldState {
    val state = rememberTextFieldState(initialText = value)
    val pendingEmits = remember(state) { ArrayDeque<String>() }
    val latestValue by rememberUpdatedState(value)
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    LaunchedEffect(value) {
        if (reconcilePendingTextEmit(pendingEmits, value, state.text.toString())) {
            state.setTextAndPlaceCursorAtEnd(value)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }
            .collect { current ->
                if (current != latestValue) {
                    pendingEmits.addLast(current)
                    latestOnValueChange(current)
                }
            }
    }
    return state
}

internal fun digitsOnlyInputTransformation(maxDigits: Int): InputTransformation =
    InputTransformation {
        val original = asCharSequence().toString()
        val filtered = original.filter(Char::isDigit).take(maxDigits)
        if (filtered != original) {
            replace(0, length, filtered)
        }
    }

@Composable
internal fun RocheOutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = LocalTextStyle.current,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    suffix: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    inputTransformation: InputTransformation? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: (() -> Unit)? = null,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    shape: Shape = OutlinedTextFieldDefaults.shape,
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors(),
) {
    val state = rememberSyncedTextFieldState(value = value, onValueChange = onValueChange)
    val lineLimits =
        if (singleLine) {
            TextFieldLineLimits.SingleLine
        } else {
            TextFieldLineLimits.MultiLine(
                minHeightInLines = minLines.coerceAtLeast(1),
                maxHeightInLines = maxLines.coerceAtLeast(minLines.coerceAtLeast(1)),
            )
        }
    OutlinedTextField(
        state = state,
        modifier = modifier,
        enabled = enabled,
        readOnly = readOnly,
        textStyle = textStyle,
        label = label?.let { content -> { content() } },
        placeholder = placeholder,
        trailingIcon = trailingIcon,
        suffix = suffix,
        supportingText = supportingText,
        isError = isError,
        inputTransformation = inputTransformation,
        keyboardOptions = keyboardOptions,
        onKeyboardAction = onKeyboardAction?.let { action -> KeyboardActionHandler { action() } },
        lineLimits = lineLimits,
        shape = shape,
        colors = colors,
    )
}

@Composable
internal fun RocheSecureOutlinedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    revealed: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    textStyle: TextStyle = LocalTextStyle.current,
    label: (@Composable () -> Unit)? = null,
    placeholder: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
    supportingText: (@Composable () -> Unit)? = null,
    isError: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    onKeyboardAction: (() -> Unit)? = null,
    shape: Shape = OutlinedTextFieldDefaults.shape,
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors(),
) {
    val state = rememberSyncedTextFieldState(value = value, onValueChange = onValueChange)
    OutlinedSecureTextField(
        state = state,
        modifier = modifier,
        enabled = enabled,
        textStyle = textStyle,
        label = label?.let { content -> { content() } },
        placeholder = placeholder,
        trailingIcon = trailingIcon,
        supportingText = supportingText,
        isError = isError,
        keyboardOptions = keyboardOptions,
        onKeyboardAction = onKeyboardAction?.let { action -> KeyboardActionHandler { action() } },
        textObfuscationMode =
            if (revealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        shape = shape,
        colors = colors,
    )
}
