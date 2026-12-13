package com.agentr.ui.glass

import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.background

// Controls and windows that change with the interface style (see AppLayout.kt for the rule: Classic is the
// original Material component, untouched).

/** Switch. Glass: translucent track with a white thumb and no outline. */
@Composable
fun AppSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (!isGlass()) {
        Switch(checked = checked, onCheckedChange = onCheckedChange, modifier = modifier, enabled = enabled)
        return
    }
    val scheme = MaterialTheme.colorScheme
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = scheme.primary.copy(alpha = 0.85f),
            checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = Color.White,
            uncheckedTrackColor = scheme.onSurface.copy(alpha = 0.22f),
            uncheckedBorderColor = Color.Transparent,
        ),
    )
}

/** Slider. Glass: thin translucent track with a white pill thumb. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    if (!isGlass()) {
        Slider(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier,
            enabled = enabled,
            valueRange = valueRange,
            onValueChangeFinished = onValueChangeFinished,
        )
        return
    }
    val scheme = MaterialTheme.colorScheme
    Slider(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        valueRange = valueRange,
        onValueChangeFinished = onValueChangeFinished,
        colors = SliderDefaults.colors(
            activeTrackColor = scheme.primary,
            inactiveTrackColor = scheme.onSurface.copy(alpha = 0.18f),
        ),
        thumb = {
            Box(
                Modifier
                    .size(width = 34.dp, height = 22.dp)
                    .shadow(4.dp, CircleShape)
                    .background(Color.White, CircleShape),
            )
        },
    )
}

/**
 * Blurs and dims what is behind the current window (dialogs and sheets are separate windows: nothing of the app
 * can be refracted through them, but the system can blur them, Android 12+). No-op when blur is disabled.
 */
@Composable
fun WindowBlurBehind(radius: Dp = 16.dp, dim: Float = 0.25f) {
    val view = LocalView.current
    val px = with(LocalDensity.current) { radius.roundToPx() }
    DisposableEffect(view, px, dim) {
        val root = view.rootView
        val params = root.layoutParams as? WindowManager.LayoutParams
        val windows = view.context.getSystemService(WindowManager::class.java)
        if (params != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && windows?.isCrossWindowBlurEnabled == true) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND or WindowManager.LayoutParams.FLAG_DIM_BEHIND
            params.blurBehindRadius = px
            params.dimAmount = dim
            runCatching { windows.updateViewLayout(root, params) }
        }
        onDispose { }
    }
}

/** Alert dialog. Glass: a frosted rounded panel over a blurred, dimmed window. */
@Composable
fun AppAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
) {
    if (!isGlass()) {
        AlertDialog(
            onDismissRequest = onDismissRequest,
            confirmButton = confirmButton,
            modifier = modifier,
            dismissButton = dismissButton,
            icon = icon,
            title = title,
            text = text,
        )
        return
    }
    val scheme = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        WindowBlurBehind(radius = 16.dp, dim = 0.28f)
        Box(Modifier.padding(horizontal = 28.dp)) {
            Column(
                modifier
                    .widthIn(max = 420.dp)
                    .shadow(24.dp, RoundedCornerShape(32.dp), clip = false)
                    .frosted(RoundedCornerShape(32.dp), glassSurfaceColor(), 0.78f)
                    .padding(24.dp),
            ) {
                CompositionLocalProvider(LocalContentColor provides scheme.onSurface) {
                    if (icon != null) {
                        Box(Modifier.align(Alignment.CenterHorizontally)) { icon() }
                        Spacer(Modifier.height(12.dp))
                    }
                    if (title != null) {
                        androidx.compose.material3.ProvideTextStyle(MaterialTheme.typography.headlineSmall) { title() }
                        Spacer(Modifier.height(16.dp))
                    }
                    if (text != null) {
                        CompositionLocalProvider(LocalContentColor provides scheme.onSurfaceVariant) {
                            androidx.compose.material3.ProvideTextStyle(MaterialTheme.typography.bodyMedium) { text() }
                        }
                        Spacer(Modifier.height(24.dp))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        dismissButton?.invoke()
                        confirmButton()
                    }
                }
            }
        }
    }
}

/** Modal bottom sheet. Glass: translucent container over a blurred window. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    if (!isGlass()) {
        ModalBottomSheet(onDismissRequest = onDismissRequest, modifier = modifier, sheetState = sheetState, content = content)
        return
    }
    val scheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = sheetState,
        containerColor = glassSurfaceColor().copy(alpha = 0.78f),
        scrimColor = Color.Black.copy(alpha = 0.20f),
    ) {
        WindowBlurBehind(radius = 16.dp, dim = 0.20f)
        content()
    }
}
