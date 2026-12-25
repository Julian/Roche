package com.grayvines.roche.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import com.grayvines.roche.ui.theme.LocalRocheColors

internal const val DEFAULT_DISCARD_CHANGES_TITLE = "Discard unsaved changes?"
internal const val DEFAULT_DISCARD_CHANGES_MESSAGE = "You have unsaved changes that will be lost."
internal const val DISCARD_CHANGES_CONFIRM_LABEL = "Discard"
internal const val DISCARD_CHANGES_KEEP_LABEL = "Keep Editing"

internal enum class SheetDismissDecision {
    DISMISS,
    CONFIRM_DISCARD,
}

internal fun resolveDismissDecision(hasUnsavedChanges: Boolean): SheetDismissDecision =
    if (hasUnsavedChanges) SheetDismissDecision.CONFIRM_DISCARD else SheetDismissDecision.DISMISS

@OptIn(ExperimentalMaterial3Api::class)
internal fun shouldAllowSheetValueChange(
    target: SheetValue,
    hasUnsavedChanges: Boolean,
): Boolean = target != SheetValue.Hidden || !hasUnsavedChanges

@Stable
internal class UnsavedChangesTracker {
    private val dirtyKeys = mutableStateMapOf<Any, Boolean>()
    var isDiscarding by mutableStateOf(false)
        internal set

    val hasAnyDirty: Boolean
        get() = dirtyKeys.values.any { it }

    fun setDirty(key: Any, dirty: Boolean) {
        if (dirty) {
            if (dirtyKeys[key] != true) {
                dirtyKeys[key] = true
                if (isDiscarding) isDiscarding = false
            }
        } else if (key in dirtyKeys) {
            dirtyKeys.remove(key)
        }
    }

    fun clearKey(key: Any) {
        dirtyKeys.remove(key)
    }
}

internal val LocalUnsavedChangesTracker = staticCompositionLocalOf<UnsavedChangesTracker?> { null }

@Composable
internal fun TrackUnsavedChanges(key: Any, isDirty: Boolean) {
    val tracker = LocalUnsavedChangesTracker.current ?: return
    SideEffect { tracker.setDirty(key, isDirty) }
    DisposableEffect(tracker, key) { onDispose { tracker.clearKey(key) } }
}

@Stable
internal class SheetUnsavedGuardScope(
    val requestDismiss: () -> Unit,
    private val confirmDiscardAction: (closesSheet: Boolean, action: () -> Unit) -> Unit,
) {
    fun confirmDiscardBefore(closesSheet: Boolean = true, action: () -> Unit) {
        confirmDiscardAction(closesSheet, action)
    }
}

private data class PendingDiscardAction(
    val closesSheet: Boolean,
    val action: () -> Unit,
)

@Composable
private fun HideKeyboardWhen(visible: Boolean) {
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(visible) {
        if (visible) {
            keyboardController?.hide()
        }
    }
}

@Composable
internal fun DiscardUnsavedChangesDialog(
    onKeepEditing: () -> Unit,
    onDiscard: () -> Unit,
    title: String = DEFAULT_DISCARD_CHANGES_TITLE,
    message: String = DEFAULT_DISCARD_CHANGES_MESSAGE,
) {
    val colors = LocalRocheColors.current
    HideKeyboardWhen(visible = true)
    RocheAlertDialog(
        title = title,
        onDismissRequest = onKeepEditing,
        text = {
            Text(
                text = message,
                color = colors.textSecondary,
                modifier = Modifier.testTag("discard_changes_message"),
            )
        },
        confirmButton = {
            TextButton(
                onClick = onDiscard,
                modifier = Modifier.testTag("discard_changes_confirm_btn"),
            ) {
                Text(DISCARD_CHANGES_CONFIRM_LABEL, color = colors.accentIndianRed)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onKeepEditing,
                modifier = Modifier.testTag("discard_changes_keep_btn"),
            ) {
                Text(DISCARD_CHANGES_KEEP_LABEL, color = colors.textSecondary)
            }
        },
        modifier = Modifier.testTag("discard_changes_dialog"),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
private val EXPANDED_ONLY_SHEET_VALUES = setOf(SheetValue.Hidden, SheetValue.Expanded)

@OptIn(ExperimentalMaterial3Api::class)
private val ALL_SHEET_VALUES =
    setOf(SheetValue.Hidden, SheetValue.PartiallyExpanded, SheetValue.Expanded)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun rememberGuardedSheetState(
    hasUnsavedChanges: Boolean,
    showDiscardConfirm: Boolean,
    skipPartiallyExpanded: Boolean,
    dismissEnabled: Boolean,
    onRequestDiscardConfirm: () -> Unit,
) = run {
    val latestHasUnsaved by rememberUpdatedState(hasUnsavedChanges)
    val latestShowDiscardConfirm by rememberUpdatedState(showDiscardConfirm)
    val latestDismissEnabled by rememberUpdatedState(dismissEnabled)
    val latestOnRequestDiscardConfirm by rememberUpdatedState(onRequestDiscardConfirm)
    val enabledValues = if (skipPartiallyExpanded) EXPANDED_ONLY_SHEET_VALUES else ALL_SHEET_VALUES
    rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = enabledValues,
        confirmValueChange = { target ->
            if (target == SheetValue.Hidden && !latestDismissEnabled) {
                false
            } else {
                val allow = shouldAllowSheetValueChange(target, latestHasUnsaved)
                if (!allow && !latestShowDiscardConfirm) {
                    latestOnRequestDiscardConfirm()
                }
                allow
            }
        },
    )
}

private class SheetGuardController(
    val tracker: UnsavedChangesTracker,
    val guardScope: SheetUnsavedGuardScope,
    val showDiscardConfirm: Boolean,
    val effectiveHasUnsaved: Boolean,
    val onRequestDiscardConfirm: () -> Unit,
    val onKeepEditing: () -> Unit,
    val onConfirmDiscard: () -> Unit,
)

private fun buildSheetGuardScope(
    hasUnsaved: () -> Boolean,
    isDismissEnabled: () -> Boolean,
    onDismiss: () -> Unit,
    onPromptDiscard: (PendingDiscardAction?) -> Unit,
): SheetUnsavedGuardScope =
    SheetUnsavedGuardScope(
        requestDismiss = {
            if (isDismissEnabled()) {
                if (resolveDismissDecision(hasUnsaved()) == SheetDismissDecision.DISMISS) {
                    onDismiss()
                } else {
                    onPromptDiscard(null)
                }
            }
        },
        confirmDiscardAction = { closesSheet, action ->
            if (!closesSheet || isDismissEnabled()) {
                if (resolveDismissDecision(hasUnsaved()) == SheetDismissDecision.DISMISS) {
                    action()
                } else {
                    onPromptDiscard(PendingDiscardAction(closesSheet, action))
                }
            }
        },
    )

private fun executeDiscard(
    pending: PendingDiscardAction?,
    tracker: UnsavedChangesTracker,
    onDismiss: () -> Unit,
) {
    if (pending == null) {
        tracker.isDiscarding = true
        onDismiss()
        return
    }
    if (pending.closesSheet) {
        tracker.isDiscarding = true
    }
    pending.action()
}

@Composable
private fun rememberSheetGuardController(
    guardKey: Any,
    hasUnsavedChanges: Boolean,
    dismissEnabled: Boolean = true,
    onDismiss: () -> Unit,
): SheetGuardController {
    val tracker = remember(guardKey) { UnsavedChangesTracker() }
    val effectiveHasUnsaved = hasUnsavedChanges || tracker.hasAnyDirty
    val latestHasUnsaved by rememberUpdatedState(effectiveHasUnsaved)
    val latestDismissEnabled by rememberUpdatedState(dismissEnabled)
    val latestOnDismiss by rememberUpdatedState(onDismiss)
    var showDiscardConfirm by remember(guardKey) { mutableStateOf(false) }
    var pendingDiscardAction by remember(guardKey) { mutableStateOf<PendingDiscardAction?>(null) }

    LaunchedEffect(effectiveHasUnsaved) {
        if (!effectiveHasUnsaved && showDiscardConfirm) {
            showDiscardConfirm = false
            pendingDiscardAction = null
        }
    }

    val guardScope =
        remember(guardKey) {
            buildSheetGuardScope(
                hasUnsaved = { latestHasUnsaved },
                isDismissEnabled = { latestDismissEnabled },
                onDismiss = { latestOnDismiss() },
                onPromptDiscard = { pending ->
                    pendingDiscardAction = pending
                    showDiscardConfirm = true
                },
            )
        }

    return SheetGuardController(
        tracker = tracker,
        guardScope = guardScope,
        showDiscardConfirm = showDiscardConfirm,
        effectiveHasUnsaved = effectiveHasUnsaved,
        onRequestDiscardConfirm = {
            pendingDiscardAction = null
            showDiscardConfirm = true
        },
        onKeepEditing = {
            showDiscardConfirm = false
            pendingDiscardAction = null
        },
        onConfirmDiscard = {
            val pending = pendingDiscardAction
            pendingDiscardAction = null
            showDiscardConfirm = false
            executeDiscard(pending, tracker) { latestOnDismiss() }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RocheFormModalBottomSheet(
    hasUnsavedChanges: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    guardKey: Any = Unit,
    skipPartiallyExpanded: Boolean = true,
    sheetGesturesEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
    dragHandle: (@Composable () -> Unit)? = { BottomSheetDefaults.DragHandle() },
    additionalBackHandlerEnabled: Boolean = false,
    onAdditionalBack: ((SheetUnsavedGuardScope) -> Unit)? = null,
    discardTitle: String = DEFAULT_DISCARD_CHANGES_TITLE,
    discardMessage: String = DEFAULT_DISCARD_CHANGES_MESSAGE,
    content: @Composable ColumnScope.(guard: SheetUnsavedGuardScope) -> Unit,
) {
    val controller =
        rememberSheetGuardController(
            guardKey = guardKey,
            hasUnsavedChanges = hasUnsavedChanges,
            dismissEnabled = dismissEnabled,
            onDismiss = onDismiss,
        )
    val sheetState =
        rememberGuardedSheetState(
            hasUnsavedChanges = controller.effectiveHasUnsaved,
            showDiscardConfirm = controller.showDiscardConfirm,
            skipPartiallyExpanded = skipPartiallyExpanded,
            dismissEnabled = dismissEnabled,
            onRequestDiscardConfirm = controller.onRequestDiscardConfirm,
        )
    LaunchedEffect(controller.showDiscardConfirm, sheetState.currentValue) {
        if (controller.showDiscardConfirm && sheetState.currentValue == SheetValue.Hidden) {
            sheetState.show()
        }
    }
    val onBackPressed: () -> Unit =
        if (!dismissEnabled) {
            {}
        } else if (additionalBackHandlerEnabled && onAdditionalBack != null) {
            { onAdditionalBack(controller.guardScope) }
        } else {
            controller.guardScope.requestDismiss
        }

    CompositionLocalProvider(LocalUnsavedChangesTracker provides controller.tracker) {
        RocheModalBottomSheet(
            onDismissRequest = {
                if (dismissEnabled) {
                    controller.guardScope.requestDismiss()
                }
            },
            modifier = modifier,
            sheetState = sheetState,
            sheetGesturesEnabled = sheetGesturesEnabled && dismissEnabled,
            dragHandle = dragHandle,
            properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
        ) {
            HideKeyboardWhen(controller.showDiscardConfirm)
            BackHandler(enabled = !controller.showDiscardConfirm, onBack = onBackPressed)
            content(controller.guardScope)
        }
    }

    if (controller.showDiscardConfirm) {
        DiscardUnsavedChangesDialog(
            title = discardTitle,
            message = discardMessage,
            onKeepEditing = controller.onKeepEditing,
            onDiscard = controller.onConfirmDiscard,
        )
    }
}

@Composable
internal fun UnsavedChangesBackGuard(
    hasUnsavedChanges: Boolean,
    onNavigateBack: () -> Unit,
    guardKey: Any = Unit,
    discardTitle: String = DEFAULT_DISCARD_CHANGES_TITLE,
    discardMessage: String = DEFAULT_DISCARD_CHANGES_MESSAGE,
    content: @Composable (requestBack: () -> Unit) -> Unit,
) {
    val tracker = remember(guardKey) { UnsavedChangesTracker() }
    val effectiveHasUnsaved = hasUnsavedChanges || tracker.hasAnyDirty
    val latestHasUnsaved by rememberUpdatedState(effectiveHasUnsaved)
    val latestOnBack by rememberUpdatedState(onNavigateBack)
    var showDiscardConfirm by rememberSaveable(guardKey) { mutableStateOf(false) }

    LaunchedEffect(effectiveHasUnsaved) {
        if (!effectiveHasUnsaved && showDiscardConfirm) {
            showDiscardConfirm = false
        }
    }

    val requestBack =
        remember(guardKey) {
            {
                when (resolveDismissDecision(latestHasUnsaved)) {
                    SheetDismissDecision.DISMISS -> latestOnBack()
                    SheetDismissDecision.CONFIRM_DISCARD -> showDiscardConfirm = true
                }
            }
        }

    HideKeyboardWhen(showDiscardConfirm)
    BackHandler(enabled = effectiveHasUnsaved && !showDiscardConfirm, onBack = requestBack)
    CompositionLocalProvider(LocalUnsavedChangesTracker provides tracker) { content(requestBack) }

    if (showDiscardConfirm) {
        DiscardUnsavedChangesDialog(
            title = discardTitle,
            message = discardMessage,
            onKeepEditing = { showDiscardConfirm = false },
            onDiscard = {
                showDiscardConfirm = false
                tracker.isDiscarding = true
                latestOnBack()
            },
        )
    }
}
