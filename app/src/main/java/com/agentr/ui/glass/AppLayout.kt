package com.agentr.ui.glass

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

// Layout components that change with the interface style. In the Classic style each one calls exactly the
// Material component it replaced, with the same arguments, so that UI is untouched. In Liquid Glass they draw
// glass instead. Screens only talk to these, so logic and navigation are shared.

/**
 * Screen frame. Glass: the screen content sits in the backdrop layer, full-bleed behind the bars; the bars, the FAB
 * and [overlay] are drawn OUTSIDE that layer so they refract the content instead of themselves.
 *
 * @param overlay glass only: extra elements drawn over the content, e.g. the chat composer (ignored when Classic).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScaffold(
    modifier: Modifier = Modifier,
    topBar: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    snackbarHost: @Composable () -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    /**
     * Collapsing behaviour of a large top bar. Classic wires its nested scroll to the screen; glass has no collapsing
     * bar, and leaving the connection on would swallow every scroll (its limit is never set), so it is NOT applied.
     */
    scrollBehavior: TopAppBarScrollBehavior? = null,
    overlay: (@Composable BoxScope.() -> Unit)? = null,
    content: @Composable (PaddingValues) -> Unit,
) {
    if (!isGlass()) {
        Scaffold(
            modifier = if (scrollBehavior != null) modifier.nestedScroll(scrollBehavior.nestedScrollConnection) else modifier,
            topBar = topBar,
            bottomBar = bottomBar,
            snackbarHost = snackbarHost,
            floatingActionButton = floatingActionButton,
            content = content,
        )
        return
    }
    val scheme = MaterialTheme.colorScheme
    val background = scheme.surface
    val backdrop = rememberLayerBackdrop {
        drawRect(background)
        drawContent()
    }
    CompositionLocalProvider(LocalGlassBackdrop provides backdrop, LocalGlassSurface provides scheme.surface) {
        Box(modifier.fillMaxSize()) {
            Scaffold(
                containerColor = Color.Transparent,
                contentColor = scheme.onSurface,
                topBar = topBar,
                bottomBar = bottomBar,
                snackbarHost = snackbarHost,
                floatingActionButton = floatingActionButton,
            ) { padding ->
                Box(Modifier.fillMaxSize().layerBackdrop(backdrop)) {
                    GlassBackground()
                    // Page surfaces go transparent so the gradient shows through list rows and plain Surfaces.
                    MaterialTheme(
                        colorScheme = scheme.copy(surface = Color.Transparent, background = Color.Transparent),
                        typography = MaterialTheme.typography,
                        shapes = MaterialTheme.shapes,
                    ) {
                        // Inside the layer there is NO backdrop to refract: a lens here would sample the layer it is
                        // drawn into (an infinite render-node cycle that crashes in libhwui). Any glass() in the
                        // content falls back to the frosted look; the bars, FAB and overlay (outside) keep the lens.
                        CompositionLocalProvider(
                            LocalContentColor provides scheme.onSurface,
                            LocalGlassBackdrop provides null,
                        ) { content(padding) }
                    }
                }
            }
            if (overlay != null) CompositionLocalProvider(LocalContentColor provides scheme.onSurface) { overlay() }
        }
    }
}

/** Soft colour blobs from the theme: something for the glass to refract behind otherwise plain content. */
@Composable
fun GlassBackground(modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val strength = if (c.surface.luminance() < 0.5f) 0.34f else 0.24f
    Canvas(modifier.fillMaxSize()) {
        fun blob(color: Color, x: Float, y: Float, r: Float) {
            drawCircle(
                Brush.radialGradient(listOf(color.copy(alpha = strength), Color.Transparent), Offset(x, y), r),
                r,
                Offset(x, y),
            )
        }
        val w = size.width
        val h = size.height
        blob(c.primary, w * 0.12f, h * 0.10f, w * 0.95f)
        blob(c.tertiary, w * 0.98f, h * 0.36f, w * 0.85f)
        blob(c.primaryContainer, w * 0.10f, h * 0.70f, w * 0.90f)
        blob(c.secondary, w * 0.92f, h * 0.96f, w * 0.75f)
    }
}

/**
 * Top bar. Classic: [LargeTopAppBar] (collapsing, when [large]) or [TopAppBar]. Glass: one glass capsule holding the
 * navigation icon, title and actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppTopBar(
    title: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    large: Boolean = false,
    scrollBehavior: TopAppBarScrollBehavior? = null,
    /** Classic only: container of the small bar (null keeps Material's default). */
    classicContainerColor: Color? = null,
) {
    if (!isGlass()) {
        if (large) {
            LargeTopAppBar(
                title = title,
                modifier = modifier,
                navigationIcon = navigationIcon,
                actions = actions,
                scrollBehavior = scrollBehavior,
            )
        } else {
            TopAppBar(
                title = title,
                modifier = modifier,
                navigationIcon = navigationIcon,
                actions = actions,
                colors = if (classicContainerColor != null) TopAppBarDefaults.topAppBarColors(containerColor = classicContainerColor) else TopAppBarDefaults.topAppBarColors(),
                scrollBehavior = scrollBehavior,
            )
        }
        return
    }
    Box(modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .glass(CircleShape, lensHeight = 20.dp, lensAmount = 28.dp, boost = 0.22f)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            navigationIcon()
            Box(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                ProvideTextStyle(if (large) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium) { title() }
            }
            actions()
        }
    }
}

/** Icon button for bars. Glass: springs up while pressed. */
@Composable
fun AppIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    if (!isGlass()) {
        IconButton(onClick = onClick, modifier = modifier, enabled = enabled, content = content)
        return
    }
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 1.18f else 1f, spring(0.45f, 500f), label = "press")
    IconButton(
        onClick = onClick,
        modifier = modifier.graphicsLayer { scaleX = scale; scaleY = scale },
        enabled = enabled,
        interactionSource = source,
        content = content,
    )
}

/** Extended FAB. Glass: a tinted glass capsule that springs up while pressed. */
@Composable
fun AppExtendedFab(
    text: @Composable () -> Unit,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    expanded: Boolean = true,
) {
    if (!isGlass()) {
        ExtendedFloatingActionButton(text = text, icon = icon, onClick = onClick, modifier = modifier, expanded = expanded)
        return
    }
    val scheme = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 1.1f else 1f, spring(0.45f, 500f), label = "press")
    CompositionLocalProvider(LocalContentColor provides scheme.onPrimary) {
        Row(
            modifier
                .heightIn(min = 56.dp)
                .glass(CircleShape, lensHeight = 18.dp, lensAmount = 24.dp, tint = scheme.primary, layerBlock = { scaleX = scale; scaleY = scale })
                .clickable(interactionSource = source, indication = null, onClick = onClick)
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            icon()
            AnimatedVisibility(expanded) {
                Row {
                    Spacer(Modifier.width(10.dp))
                    ProvideTextStyle(MaterialTheme.typography.labelLarge) { text() }
                }
            }
        }
    }
}

/** Small FAB. [containerColor] only applies in Classic (null keeps Material's default). */
@Composable
fun AppSmallFab(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color? = null,
    content: @Composable () -> Unit,
) {
    if (!isGlass()) {
        if (containerColor != null) {
            SmallFloatingActionButton(onClick = onClick, modifier = modifier, containerColor = containerColor, content = content)
        } else {
            SmallFloatingActionButton(onClick = onClick, modifier = modifier, content = content)
        }
        return
    }
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 1.15f else 1f, spring(0.45f, 500f), label = "press")
    Box(
        modifier
            .size(44.dp)
            .glass(CircleShape, lensHeight = 14.dp, lensAmount = 20.dp, boost = 0.18f, layerBlock = { scaleX = scale; scaleY = scale })
            .clickable(interactionSource = source, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** Filled button. Glass: a tinted glass capsule. */
@Composable
fun AppButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    if (!isGlass()) {
        Button(onClick = onClick, modifier = modifier, enabled = enabled, content = content)
        return
    }
    val scheme = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 1.06f else 1f, spring(0.45f, 500f), label = "press")
    CompositionLocalProvider(LocalContentColor provides scheme.onPrimary) {
        Row(
            modifier
                .heightIn(min = 48.dp)
                .graphicsLayerAlpha(if (enabled) 1f else 0.5f)
                .glass(CircleShape, lensHeight = 16.dp, lensAmount = 22.dp, tint = scheme.primary, layerBlock = { scaleX = scale; scaleY = scale })
                .clickable(enabled = enabled, interactionSource = source, indication = null, onClick = onClick)
                .padding(horizontal = 24.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) { ProvideTextStyle(MaterialTheme.typography.labelLarge) { content() } }
    }
}

private fun Modifier.graphicsLayerAlpha(alpha: Float) = if (alpha >= 1f) this else this.graphicsLayer { this.alpha = alpha }

/**
 * Card-like surface inside lists. Classic: [Surface]. Glass: frosted (translucent + lit rim, no shader), so a
 * long list stays smooth and the cards, which live inside the backdrop layer, never refract themselves.
 */
@Composable
fun AppSurface(
    color: Color,
    modifier: Modifier = Modifier,
    shape: Shape = RectangleShape,
    contentColor: Color = contentColorFor(color),
    content: @Composable () -> Unit,
) {
    if (!isGlass()) {
        Surface(modifier = modifier, shape = shape, color = color, contentColor = contentColor, content = content)
        return
    }
    val scheme = MaterialTheme.colorScheme
    val s = LocalGlassSettings.current
    Box(modifier.frosted(shape, glassSurfaceColor(), (s.surfaceAlpha + 0.30f).coerceAtMost(0.85f))) {
        CompositionLocalProvider(LocalContentColor provides scheme.onSurface) { content() }
    }
}

/**
 * Floating panel drawn OUTSIDE the backdrop layer (e.g. the chat composer). Classic: [Surface] with
 * [classicColor]. Glass: real liquid glass with lens refraction.
 */
@Composable
fun AppGlassPanel(
    classicColor: Color,
    shape: CornerBasedShape,
    modifier: Modifier = Modifier,
    lensHeight: androidx.compose.ui.unit.Dp = 18.dp,
    lensAmount: androidx.compose.ui.unit.Dp = 26.dp,
    content: @Composable () -> Unit,
) {
    if (!isGlass()) {
        Surface(color = classicColor, shape = shape, modifier = modifier, content = content)
        return
    }
    Box(modifier.glass(shape, lensHeight, lensAmount, boost = 0.22f).clip(shape)) {
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) { content() }
    }
}
