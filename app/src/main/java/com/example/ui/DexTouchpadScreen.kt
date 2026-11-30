package com.example.ui

import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.shizuku.ShizukuStatus
import com.example.shizuku.ShizukuTouchpadInjector
import com.example.touchpad.DexCursorOverlayManager
import com.example.ui.theme.JetBrainsMonoFontFamily
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

@Composable
fun DexTouchpadScreen(
    displayId: Int,
    displayWidth: Int,
    displayHeight: Int,
    shizukuStatus: ShizukuStatus,
    onClose: () -> Unit
) {
    BackHandler(onBack = onClose)

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current

    val safeWidth = displayWidth.coerceAtLeast(1280)
    val safeHeight = displayHeight.coerceAtLeast(720)
    val shizukuActive = shizukuStatus == ShizukuStatus.ACTIVE

    var cursorX by remember(displayId) { mutableFloatStateOf(safeWidth / 2f) }
    var cursorY by remember(displayId) { mutableFloatStateOf(safeHeight / 2f) }
    var sensitivity by remember { mutableFloatStateOf(1.6f) }
    var overlayActive by remember { mutableStateOf(DexCursorOverlayManager.canDrawOverlay(context)) }
    var showKeyboardBar by remember { mutableStateOf(false) }
    var keyboardInput by remember { mutableStateOf("") }
    var lastActionBadge by remember { mutableStateOf<String?>(null) }
    var tapRipplePos by remember { mutableStateOf<Offset?>(null) }

    val focusRequester = remember { FocusRequester() }

    // Clear visual feedback badge & tap ripple shortly after gesture
    LaunchedEffect(lastActionBadge) {
        if (lastActionBadge != null) {
            delay(950L)
            lastActionBadge = null
        }
    }
    LaunchedEffect(tapRipplePos) {
        if (tapRipplePos != null) {
            delay(220L)
            tapRipplePos = null
        }
    }
    LaunchedEffect(showKeyboardBar) {
        if (showKeyboardBar) {
            delay(100L)
            try {
                focusRequester.requestFocus()
            } catch (_: Throwable) {
                // Ignore if detached
            }
        }
    }

    // Auto-grant SYSTEM_ALERT_WINDOW via Shizuku if needed and attach the visual DeX cursor
    LaunchedEffect(displayId, shizukuActive) {
        if (DexCursorOverlayManager.canDrawOverlay(context)) {
            overlayActive = DexCursorOverlayManager.show(context, displayId, cursorX, cursorY)
        } else if (shizukuActive) {
            ShizukuTouchpadInjector.grantOverlayPermissionAsync(context.packageName) {
                if (DexCursorOverlayManager.canDrawOverlay(context)) {
                    overlayActive = DexCursorOverlayManager.show(context, displayId, cursorX, cursorY)
                }
            }
        }
    }

    // Re-check overlay permission when returning from Android Settings
    DisposableEffect(lifecycleOwner, displayId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (DexCursorOverlayManager.canDrawOverlay(context)) {
                    overlayActive = DexCursorOverlayManager.show(context, displayId, cursorX, cursorY)
                } else {
                    overlayActive = false
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            DexCursorOverlayManager.hide()
        }
    }

    fun performLeftClick(touchOffset: Offset? = null) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        DexCursorOverlayManager.pulseClick()
        ShizukuTouchpadInjector.injectTap(displayId, cursorX, cursorY)
        tapRipplePos = touchOffset
        lastActionBadge = "CLIQUE (${cursorX.roundToInt()}, ${cursorY.roundToInt()})"
    }

    fun performLongPress(touchOffset: Offset? = null) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        DexCursorOverlayManager.pulseClick()
        ShizukuTouchpadInjector.injectLongPress(displayId, cursorX, cursorY)
        tapRipplePos = touchOffset
        lastActionBadge = "PRESSÃO LONGA"
    }

    fun performBackOrRightClick() {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        ShizukuTouchpadInjector.injectBack(displayId)
        lastActionBadge = "VOLTAR / DIR."
    }

    fun submitKeyboardText() {
        val text = keyboardInput
        if (text.isNotEmpty()) {
            ShizukuTouchpadInjector.injectText(displayId, text)
            keyboardInput = ""
            lastActionBadge = "TEXTO ENVIADO"
        }
    }

    Scaffold(
        containerColor = Color(0xFF05070B),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            TouchpadTopBar(
                displayId = displayId,
                cursorX = cursorX.roundToInt(),
                cursorY = cursorY.roundToInt(),
                sensitivity = sensitivity,
                overlayActive = overlayActive,
                keyboardOpen = showKeyboardBar,
                onClose = onClose,
                onCycleSensitivity = {
                    sensitivity = when {
                        sensitivity < 1.4f -> 1.6f
                        sensitivity < 2.0f -> 2.2f
                        else -> 1.1f
                    }
                    lastActionBadge = "VELOCIDADE ${sensitivity}x"
                },
                onBackAction = { performBackOrRightClick() },
                onToggleKeyboard = { showKeyboardBar = !showKeyboardBar },
                onRequestOverlayPermission = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                    )
                    try {
                        context.startActivity(intent)
                    } catch (_: Throwable) {
                        // Ignore on devices without settings handler
                    }
                }
            )
        },
        bottomBar = {
            if (!showKeyboardBar) {
                TouchpadBottomButtons(
                    onLeftClick = { performLeftClick() },
                    onRightBackClick = { performBackOrRightClick() }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
        ) {
            AnimatedVisibility(visible = !shizukuActive) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f))
                ) {
                    Text(
                        text = stringResource(R.string.touchpad_shizuku_required),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }

            AnimatedVisibility(visible = showKeyboardBar) {
                TouchpadKeyboardBar(
                    text = keyboardInput,
                    focusRequester = focusRequester,
                    onTextChange = { keyboardInput = it },
                    onSend = { submitKeyboardText() },
                    onBackspace = {
                        ShizukuTouchpadInjector.injectBackspace(displayId)
                        lastActionBadge = "APAGAR"
                    },
                    onEnter = {
                        if (keyboardInput.isNotEmpty()) {
                            submitKeyboardText()
                        }
                        ShizukuTouchpadInjector.injectEnter(displayId)
                        lastActionBadge = "ENTER"
                    }
                )
            }

            // Full-screen dark multi-touch trackpad surface
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Color(0xFF0A0E16))
                    .testTag("dex_touchpad_surface")
                    .pointerInput(displayId, safeWidth, safeHeight, sensitivity) {
                        awaitEachGesture {
                            val firstDown = awaitFirstDown(requireUnconsumed = false)
                            val startTime = SystemClock.uptimeMillis()
                            var maxPointers = 1
                            var totalMove = 0f
                            var longPressSent = false
                            var scrollAccumX = 0f
                            var scrollAccumY = 0f
                            var lastScrollTime = 0L
                            var lastPosition = firstDown.position

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break

                                if (pressed.size > maxPointers) {
                                    maxPointers = pressed.size
                                }

                                val now = SystemClock.uptimeMillis()

                                if (pressed.size == 1 && maxPointers == 1) {
                                    val change = pressed.first()
                                    val delta = change.positionChange()
                                    lastPosition = change.position
                                    val dist = hypot(delta.x, delta.y)
                                    totalMove += dist

                                    if (dist > 0.25f) {
                                        val accel = 1f + (dist / 26f).coerceAtMost(1.35f)
                                        cursorX = (cursorX + delta.x * sensitivity * accel)
                                            .coerceIn(0f, safeWidth.toFloat())
                                        cursorY = (cursorY + delta.y * sensitivity * accel)
                                            .coerceIn(0f, safeHeight.toFloat())
                                        DexCursorOverlayManager.moveTo(cursorX, cursorY)
                                        change.consume()
                                    } else if (!longPressSent && totalMove < 18f && (now - startTime) >= 480L) {
                                        longPressSent = true
                                        performLongPress(lastPosition)
                                    }
                                } else if (pressed.size >= 2) {
                                    var sumDx = 0f
                                    var sumDy = 0f
                                    pressed.forEach { ch ->
                                        val d = ch.positionChange()
                                        sumDx += d.x
                                        sumDy += d.y
                                        ch.consume()
                                    }
                                    val avgDx = sumDx / pressed.size
                                    val avgDy = sumDy / pressed.size
                                    totalMove += hypot(avgDx, avgDy)
                                    scrollAccumX += avgDx
                                    scrollAccumY += avgDy

                                    if (hypot(scrollAccumX, scrollAccumY) >= 48f && (now - lastScrollTime) >= 165L) {
                                        ShizukuTouchpadInjector.injectScroll(
                                            displayId = displayId,
                                            anchorX = cursorX,
                                            anchorY = cursorY,
                                            deltaX = scrollAccumX * 2.2f,
                                            deltaY = scrollAccumY * 2.2f,
                                            maxWidth = safeWidth,
                                            maxHeight = safeHeight
                                        )
                                        lastActionBadge = "SCROLL"
                                        scrollAccumX = 0f
                                        scrollAccumY = 0f
                                        lastScrollTime = now
                                    }
                                }
                            }

                            val elapsed = SystemClock.uptimeMillis() - startTime
                            if (maxPointers == 1 && !longPressSent && totalMove < 18f && elapsed < 260L) {
                                performLeftClick(lastPosition)
                            } else if (maxPointers >= 2 && totalMove < 28f && elapsed < 280L) {
                                performBackOrRightClick()
                            }
                        }
                    }
            ) {
                val primaryColor = MaterialTheme.colorScheme.primary
                val gridDotColor = Color.White.copy(alpha = 0.08f)

                // Subtle OLED dot grid + normalized mini crosshair mirror + click ripple
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val step = 36.dp.toPx()
                    var gx = step
                    while (gx < size.width) {
                        var gy = step
                        while (gy < size.height) {
                            drawCircle(
                                color = gridDotColor,
                                radius = 1.4.dp.toPx(),
                                center = Offset(gx, gy)
                            )
                            gy += step
                        }
                        gx += step
                    }

                    // Live mirrored crosshair position inside the pad
                    val normX = (cursorX / safeWidth.toFloat()).coerceIn(0f, 1f) * size.width
                    val normY = (cursorY / safeHeight.toFloat()).coerceIn(0f, 1f) * size.height
                    drawCircle(
                        color = primaryColor.copy(alpha = 0.16f),
                        radius = 18.dp.toPx(),
                        center = Offset(normX, normY)
                    )
                    drawCircle(
                        color = primaryColor.copy(alpha = 0.85f),
                        radius = 4.dp.toPx(),
                        center = Offset(normX, normY)
                    )

                    tapRipplePos?.let { pos ->
                        drawCircle(
                            color = primaryColor.copy(alpha = 0.35f),
                            radius = 30.dp.toPx(),
                            center = pos
                        )
                    }
                }

                // Subtle border frame
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    shape = RoundedCornerShape(22.dp),
                    color = Color.Transparent,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {}

                // Transient gesture confirmation pill
                androidx.compose.animation.AnimatedVisibility(
                    visible = lastActionBadge != null,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 14.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                    ) {
                        Text(
                            text = lastActionBadge.orEmpty(),
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                        )
                    }
                }

                // Subtle gesture legend at the bottom of the pad
                Row(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.TouchApp,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = stringResource(R.string.touchpad_hint_gestures),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun TouchpadTopBar(
    displayId: Int,
    cursorX: Int,
    cursorY: Int,
    sensitivity: Float,
    overlayActive: Boolean,
    keyboardOpen: Boolean,
    onClose: () -> Unit,
    onCycleSensitivity: () -> Unit,
    onBackAction: () -> Unit,
    onToggleKeyboard: () -> Unit,
    onRequestOverlayPermission: () -> Unit
) {
    Surface(
        color = Color(0xFF0C1018),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.weight(1f)
            ) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("touchpad_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = stringResource(R.string.cd_touchpad_close),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = stringResource(R.string.touchpad_title),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "ID $displayId · $cursorX, $cursorY",
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (!overlayActive) {
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(onClick = onRequestOverlayPermission)
                            .testTag("touchpad_enable_cursor_button"),
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Mouse,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = stringResource(R.string.touchpad_enable_cursor),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                    }
                }

                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onCycleSensitivity)
                        .testTag("touchpad_sensitivity_button"),
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                ) {
                    Text(
                        text = "${sensitivity}x",
                        fontFamily = JetBrainsMonoFontFamily,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                    )
                }

                IconButton(
                    onClick = onBackAction,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("touchpad_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = stringResource(R.string.cd_touchpad_back),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }

                IconButton(
                    onClick = onToggleKeyboard,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .background(
                            if (keyboardOpen) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                            } else {
                                Color.Transparent
                            }
                        )
                        .testTag("touchpad_keyboard_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Keyboard,
                        contentDescription = stringResource(R.string.cd_touchpad_keyboard),
                        tint = if (keyboardOpen) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun TouchpadKeyboardBar(
    text: String,
    focusRequester: FocusRequester,
    onTextChange: (String) -> Unit,
    onSend: () -> Unit,
    onBackspace: () -> Unit,
    onEnter: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.medium,
        color = Color(0xFF101622),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = onTextChange,
                singleLine = true,
                placeholder = {
                    Text(
                        text = stringResource(R.string.touchpad_keyboard_placeholder),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline
                ),
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester)
                    .testTag("touchpad_keyboard_input")
            )

            IconButton(
                onClick = onBackspace,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("touchpad_backspace_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Backspace,
                    contentDescription = stringResource(R.string.cd_touchpad_backspace),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            IconButton(
                onClick = onEnter,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("touchpad_enter_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardReturn,
                    contentDescription = stringResource(R.string.cd_touchpad_enter),
                    tint = MaterialTheme.colorScheme.secondary
                )
            }

            IconButton(
                onClick = onSend,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
                    .testTag("touchpad_send_text_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Send,
                    contentDescription = stringResource(R.string.touchpad_send_text),
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun TouchpadBottomButtons(
    onLeftClick: () -> Unit,
    onRightBackClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Surface(
            modifier = Modifier
                .weight(1f)
                .height(54.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onLeftClick)
                .testTag("touchpad_left_click_button"),
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF101622),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.touchpad_left_click),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        Surface(
            modifier = Modifier
                .weight(1f)
                .height(54.dp)
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onRightBackClick)
                .testTag("touchpad_right_back_button"),
            shape = RoundedCornerShape(14.dp),
            color = Color(0xFF101622),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(R.string.touchpad_right_back),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
