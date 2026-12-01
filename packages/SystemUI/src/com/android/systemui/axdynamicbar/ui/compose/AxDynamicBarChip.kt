package com.android.systemui.axdynamicbar.ui.compose

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.dimensionResource
import com.android.compose.animation.Expandable
import com.android.compose.animation.rememberExpandableController
import com.android.systemui.animation.Expandable as SystemUiExpandable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.graphics.drawable.Drawable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.res.stringResource
import com.android.systemui.axdynamicbar.model.IslandEvent
import com.android.systemui.axdynamicbar.shared.ChipTier
import com.android.systemui.axdynamicbar.shared.AlphaGlass
import com.android.systemui.axdynamicbar.shared.AlphaIconBg
import com.android.systemui.axdynamicbar.shared.AlphaSecondary
import com.android.systemui.axdynamicbar.shared.AlphaTertiary
import com.android.systemui.axdynamicbar.shared.ChipHighlightWidth
import com.android.systemui.axdynamicbar.shared.pillMorphAlpha
import com.android.systemui.axdynamicbar.shared.rememberChipMorphScale
import com.android.systemui.axdynamicbar.shared.boundsOnScreen
import com.android.systemui.axdynamicbar.shared.islandBlur
import com.android.systemui.axdynamicbar.shared.PillPrimary
import com.android.systemui.axdynamicbar.shared.ShapeXl
import com.android.systemui.axdynamicbar.shared.ShapeXs
import com.android.systemui.axdynamicbar.shared.SizeBadge
import com.android.systemui.axdynamicbar.shared.SpaceMd
import com.android.systemui.axdynamicbar.shared.SpaceSm
import com.android.systemui.axdynamicbar.shared.SpaceXs
import com.android.systemui.axdynamicbar.shared.TsBadge
import com.android.systemui.axdynamicbar.shared.chipAccentColorFor
import com.android.systemui.axdynamicbar.shared.chipContentColorFor
import com.android.systemui.axdynamicbar.shared.chipCornerRadius
import com.android.systemui.axdynamicbar.shared.chipHeight
import com.android.systemui.axdynamicbar.shared.chipProgressFor
import com.android.systemui.axdynamicbar.shared.textKeyFor
import com.android.systemui.axdynamicbar.shared.tierFor
import com.android.systemui.axdynamicbar.shared.toScaledBitmap
import com.android.systemui.axdynamicbar.ui.AxDynamicBarChipViewModel
import com.android.systemui.res.R
import kotlin.math.abs

private val ChipShape = ShapeXl

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AxDynamicBarChip(
    viewModel: AxDynamicBarChipViewModel,
    modifier: Modifier = Modifier,
    ignoreKeyguard: Boolean = false,
    island: android.graphics.Rect? = null,
) {
    val state by viewModel.chipState.collectAsStateWithLifecycle()
    val isOnKeyguard by viewModel.isOnKeyguard.collectAsStateWithLifecycle()
    val keyguardCarrier by viewModel.keyguardCarrierText.collectAsStateWithLifecycle()
    
    val carrierName = if (isOnKeyguard && ignoreKeyguard) keyguardCarrier.takeIf { it.isNotBlank() } else null
    val chipTextMaxWidth = dimensionResource(R.dimen.ongoing_activity_chip_max_text_width)
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val view = LocalView.current
    val expandableController = rememberExpandableController(color = Color.Transparent, shape = ChipShape)
    val expandableHolder = remember { arrayOfNulls<SystemUiExpandable>(1) }
    val currentState = rememberUpdatedState(state)
    val minimized by viewModel.isIslandMinimized.collectAsStateWithLifecycle()
    val currentMinimized = rememberUpdatedState(minimized)

    val motionScheme = MaterialTheme.motionScheme

    val isExpanded by viewModel.isExpanded.collectAsStateWithLifecycle()
    val morphEnabled by viewModel.chipMorphEnabled.collectAsStateWithLifecycle()
    val hasAlert = state?.notificationAlert != null
    val morphScale = rememberChipMorphScale(morphEnabled && (isExpanded || hasAlert) && !ignoreKeyguard)
    val morphAlpha by remember { derivedStateOf { pillMorphAlpha(morphScale.value) } }

    AnimatedVisibility(
        visible = state != null && (ignoreKeyguard || !isOnKeyguard),
        enter = fadeIn(motionScheme.defaultEffectsSpec()) + scaleIn(initialScale = 0.8f, animationSpec = motionScheme.defaultSpatialSpec()),
        exit = fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(targetScale = 0.8f, animationSpec = motionScheme.fastSpatialSpec()),
        modifier = modifier
            .pointerInput(viewModel, state?.event?.id, isOnKeyguard, ignoreKeyguard, island) {
                awaitEachGesture {
                    val down = awaitFirstDown(pass = PointerEventPass.Initial)
                    val pointerId = down.id
                    val start = down.position
                    var dragging = false
                    var swipeUp = false
                    var direction = 0
                    var totalDx = 0f
                    var canceled = false
                    val longPressAt = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
                    while (true) {
                        val canLongPress =
                            direction == 0 && !currentMinimized.value &&
                                currentState.value?.notificationAlert == null &&
                                currentState.value?.event is IslandEvent.Media
                        val event =
                            if (canLongPress) {
                                val left = longPressAt - SystemClock.uptimeMillis()
                                withTimeoutOrNull(left.coerceAtLeast(0L)) {
                                    awaitPointerEvent(PointerEventPass.Initial)
                                }
                            } else {
                                awaitPointerEvent(PointerEventPass.Initial)
                            }
                        if (event == null) {
                            viewModel.openMediaAppFromChip(view)
                            // The rest of the gesture belongs to the long-press.
                            do {
                                val rest = awaitPointerEvent(PointerEventPass.Initial)
                                rest.changes.forEach { it.consume() }
                            } while (rest.changes.any { it.pressed })
                            break
                        }
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        val dx = change.position.x - start.x
                        val dy = change.position.y - start.y
                        if (!change.pressed) {
                            // Allow nested controls to handle the release first. Never launch
                            // an AOSP chip action from a tap that a child already consumed.
                            val releaseConsumed = if (!dragging && !canceled) {
                                awaitPointerEvent(PointerEventPass.Final)
                                    .changes.firstOrNull { it.id == pointerId }?.isConsumed == true
                            } else change.isConsumed
                            if (swipeUp) {
                                change.consume()
                                if (viewModel.isExpanded.value) {
                                    viewModel.statusBarExpansion.collapse()
                                } else if (viewModel.minimizeIsland()) {
                                    viewModel.performTapHaptic(view)
                                }
                            } else if (!canceled && !releaseConsumed && (dragging || direction == 0)) {
                                if (dragging) {
                                    change.consume()
                                    if (totalDx > 0f) viewModel.cyclePrev()
                                    else viewModel.cycleNext()
                                } else if (currentState.value != null && currentMinimized.value) {
                                    change.consume()
                                    viewModel.performTapHaptic(view)
                                    viewModel.restoreIsland()
                                } else if (currentState.value != null) {
                                    change.consume()
                                    viewModel.performTapHaptic(view)
                                    if (viewModel.chipTapClosesPanel(down.uptimeMillis)) {
                                        viewModel.statusBarExpansion.collapse()
                                    } else {
                                        val current = currentState.value?.event
                                        if (current is IslandEvent.AospChip) {
                                            val expandable = expandableHolder[0]
                                            if (expandable == null ||
                                                !viewModel.handleAospChipTap(current, expandable)) {
                                                viewModel.statusBarExpansion.expand()
                                            }
                                        } else {
                                            viewModel.statusBarExpansion.expand()
                                        }
                                    }
                                }
                            }
                            break
                        }
                        if (change.isConsumed && !dragging) { canceled = true; break }
                        if (direction == 0 && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            direction = if (abs(dx) > abs(dy)) 1 else 2
                            if (direction == 2) {
                                // Up tucks the island into the camera; down belongs to the shade.
                                if (island == null || dy > 0f || currentMinimized.value) break
                                swipeUp = true
                            } else {
                                dragging = true
                            }
                        }
                        if (swipeUp) change.consume()
                        if (dragging) {
                            totalDx = dx
                            change.consume()
                        }
                    }
                }
            },
    ) {
        val visibilityBlurAlpha by transition.animateFloat(
            transitionSpec = { motionScheme.fastEffectsSpec() },
            label = "chip_blur_visibility",
        ) { if (it == EnterExitState.Visible) 1f else 0f }

        state?.let { chipState ->
            val displayEvent = chipState.notificationAlert ?: chipState.event
            val isAlert = chipState.notificationAlert != null

            Expandable(
                controller = expandableController,
                onClick = null,
                defaultMinSize = false,
            ) { expandable ->
                expandableHolder[0] = expandable
                AnimatedContent(
                    targetState = chipDisplayKey(displayEvent, isAlert),
                    transitionSpec = {
                        ((
                            fadeIn(motionScheme.defaultEffectsSpec()) +
                                scaleIn(
                                    initialScale = 0.92f,
                                    animationSpec = motionScheme.defaultSpatialSpec(),
                                )
                            ) togetherWith (
                            fadeOut(motionScheme.fastEffectsSpec()) +
                                scaleOut(
                                    targetScale = 0.92f,
                                    animationSpec = motionScheme.fastSpatialSpec(),
                                )
                            ))
                            .using(sizeTransform = null)
                    },
                    label = "chip_event",
                ) {
                    val contentBlurAlpha by transition.animateFloat(
                        transitionSpec = { motionScheme.fastEffectsSpec() },
                        label = "chip_blur_content",
                    ) { if (it == EnterExitState.Visible) 1f else 0f }
                    val event = displayEvent
                    val accent by animateColorAsState(
                        chipAccentColorFor(event), motionScheme.fastEffectsSpec(), label = "accent",
                    )
                    val contentColor by animateColorAsState(
                        chipContentColorFor(event), motionScheme.fastEffectsSpec(), label = "content",
                    )
                    val progress = chipProgressFor(event)

                    // Height carries urgency, corner radius carries kind. Animated rather than
                    // swapped so a tier change (an alarm starting to ring) interpolates.
                    val tier = if (isAlert) ChipTier.ACTIVE else tierFor(event)
                    val chipHeight by animateDpAsState(
                        tier.chipHeight, motionScheme.defaultSpatialSpec(), label = "chip_height",
                    )
                    val chipCorner by animateDpAsState(
                        tier.chipCornerRadius, motionScheme.defaultSpatialSpec(), label = "chip_corner",
                    )

                if (island != null) {
                    val widthKey = remember { Any() }
                    DisposableEffect(widthKey) { onDispose { viewModel.clearIslandWidth(widthKey) } }
                    AnimatedContent(
                        targetState = minimized,
                        transitionSpec = {
                            (fadeIn(motionScheme.defaultEffectsSpec()) +
                                scaleIn(initialScale = 0.4f, animationSpec = motionScheme.defaultSpatialSpec())) togetherWith
                                (fadeOut(motionScheme.fastEffectsSpec()) +
                                    scaleOut(targetScale = 0.4f, animationSpec = motionScheme.fastSpatialSpec()))
                        },
                        contentAlignment = Alignment.Center,
                        label = "island_minimize",
                    ) { tucked ->
                        if (tucked) {
                            IslandCurves(
                                hole = island,
                                onWidth = { viewModel.reportIslandWidth(widthKey, it) },
                            )
                        } else {
                            IslandPill(
                                event = event,
                                isAlert = isAlert,
                                hole = island,
                                progress = progress,
                                morphScale = { morphScale.value },
                                morphAlpha = { morphAlpha },
                                onPositioned = viewModel::updateChipBounds,
                                onWidth = { viewModel.reportIslandWidth(widthKey, it) },
                            )
                        }
                    }
                } else Box(
                    modifier = Modifier.fillMaxHeight(),
                    contentAlignment = Alignment.Center,
                ) {
                  Box(contentAlignment = Alignment.Center) {
                    Row(
                        modifier =
                            Modifier.onGloballyPositioned {
                                    viewModel.updateChipBounds(it.boundsOnScreen(view))
                                }
                                .graphicsLayer {
                                    scaleX = morphScale.value
                                    alpha = morphAlpha
                                }
                                .height(chipHeight)
                                .widthIn(max = 100.dp)
                                .clip(RoundedCornerShape(chipCorner))
                                // The frost is tinted with the accent itself: one coloured
                                // glass layer rather than a fill stacked on a neutral frost.
                                .islandBlur(
                                    cornerRadius = chipCorner,
                                    fallbackColor = accent,
                                    tint = accent.copy(alpha = AlphaGlass),
                                    alpha = visibilityBlurAlpha * contentBlurAlpha * morphAlpha,
                                    highlightWidth = ChipHighlightWidth,
                                )
                                .then(
                                    if (progress != null) {
                                        val trackColor = lerp(accent, contentColor, 0.2f)
                                        val fillColor = lerp(accent, contentColor, 0.6f)
                                        Modifier.drawWithContent {
                                            drawContent()
                                            val barH = 2.dp.toPx()
                                            val y = size.height - barH
                                            drawRect(
                                                trackColor,
                                                topLeft = Offset(0f, y),
                                                size = Size(size.width, barH),
                                            )
                                            drawRect(
                                                fillColor,
                                                topLeft = Offset(0f, y),
                                                size = Size(size.width * progress, barH),
                                            )
                                        }
                                    } else Modifier
                                )
                                .padding(start = SpaceSm, end = SpaceMd),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (carrierName != null) {
                            Text(
                                text = carrierName,
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor.copy(alpha = AlphaSecondary),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 56.dp),
                            )
                            Text(
                                text = " · ",
                                style = MaterialTheme.typography.labelSmall,
                                color = contentColor.copy(alpha = AlphaTertiary),
                            )
                        }
                        if (isAlert && event is IslandEvent.Notification) {
                            val notif = event
                            AnimatedContent(
                                targetState = notif.sbn.key,
                                transitionSpec = {
                                    (fadeIn(motionScheme.defaultEffectsSpec()) togetherWith fadeOut(motionScheme.fastEffectsSpec()))
                                        .using(sizeTransform = null)
                                },
                                label = "alert_content",
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    notif.appIcon?.let { icon ->
                                        Image(
                                            bitmap = icon.toScaledBitmap(16.dp),
                                            contentDescription = null,
                                            modifier =
                                                Modifier.size(16.dp)
                                                    .clip(ShapeXs),
                                            contentScale = ContentScale.Crop,
                                        )
                                        Spacer(Modifier.width(SpaceXs))
                                    }
                                    Text(
                                        text = notif.appName ?: "",
                                        style = PillPrimary,
                                        color = contentColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.widthIn(max = chipTextMaxWidth).basicMarquee(iterations = 1),
                                    )
                                }
                            }
                        } else if (event is IslandEvent.Sports && event.team2Name.isNotEmpty()) {
                            val sport = event
                            StatusBarSportsTeamBadge(sport.team1Name, sport.team1Icon, contentColor)
                            Spacer(Modifier.width(SpaceXs))
                            Text(
                                if (sport.score1.isNotEmpty()) "${sport.score1} - ${sport.score2}"
                                    else stringResource(R.string.ax_dynamic_bar_sports_vs),
                                style = PillPrimary,
                                color = contentColor,
                                maxLines = 1,
                            )
                            Spacer(Modifier.width(SpaceXs))
                            StatusBarSportsTeamBadge(sport.team2Name, sport.team2Icon, contentColor)
                        } else {
                            AnimatedContent(
                                targetState = chipIconKey(event),
                                transitionSpec = {
                                    (fadeIn(motionScheme.defaultEffectsSpec()) togetherWith
                                        fadeOut(motionScheme.fastEffectsSpec()))
                                        .using(sizeTransform = null)
                                },
                                label = "chip_icon",
                            ) {
                                PillEventIcon(event, tint = contentColor, animated = false)
                            }
                            Spacer(Modifier.width(SpaceXs))
                            AnimatedContent(
                                targetState = textKeyFor(event),
                                transitionSpec = {
                                    (fadeIn(motionScheme.defaultEffectsSpec()) togetherWith
                                        fadeOut(motionScheme.fastEffectsSpec()))
                                        .using(sizeTransform = null)
                                },
                                label = "chip_text",
                                modifier = Modifier.weight(1f, fill = false).widthIn(max = chipTextMaxWidth),
                            ) {
                                PillEventText(
                                    event,
                                    Modifier.widthIn(max = chipTextMaxWidth),
                                    overrideColor = contentColor,
                                )
                            }
                            if (chipState.eventCount > 1) {
                                Spacer(Modifier.width(SpaceXs))
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .height(SizeBadge)
                                        .widthIn(min = SizeBadge)
                                        .background(
                                            lerp(accent, contentColor, 0.3f),
                                            RoundedCornerShape(SizeBadge / 2),
                                        )
                                        .padding(horizontal = 3.dp),
                                ) {
                                    Text(
                                        text = "${chipState.eventCount}",
                                        style = TsBadge,
                                        color = contentColor,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                  }
                }
            }
            }
        }
    }
}

@Composable
private fun StatusBarSportsTeamBadge(name: String, icon: Drawable?, contentColor: Color) {
    val badgeSize = 16.dp
    if (icon != null) {
        Image(
            bitmap = icon.toScaledBitmap(badgeSize),
            contentDescription = name,
            modifier = Modifier.size(badgeSize).clip(CircleShape),
            contentScale = ContentScale.Crop,
        )
    } else {
        Box(
            modifier = Modifier.size(badgeSize).clip(CircleShape)
                .background(contentColor.copy(alpha = AlphaIconBg)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                name.take(2).uppercase(),
                style = TsBadge,
                color = contentColor,
            )
        }
    }
}


private fun chipDisplayKey(event: IslandEvent, isAlert: Boolean): String =
    if (isAlert) "alert:${event.id}" else event.id

private fun chipIconKey(event: IslandEvent): Any =
    when (event) {
        is IslandEvent.AppSwitch -> {
            val app = event.previousApp ?: event.recentApps.firstOrNull()
            app?.taskId ?: app?.packageName ?: event.id
        }
        is IslandEvent.Media -> event.albumArt ?: event.packageName
        is IslandEvent.Notification -> event.sbn.key
        else -> event.id
    }
