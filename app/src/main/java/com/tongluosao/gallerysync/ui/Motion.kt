package com.tongluosao.gallerysync.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection

internal enum class PageMotion { TAB, FORWARD, BACK }

internal fun pageMotion(from: Screen, to: Screen): PageMotion = when {
    from.parent == null && to.parent == null -> PageMotion.TAB
    from.parent == to || to.parent == null ||
        (from == Screen.NATIVE_SLIM && to == Screen.ADVANCED) -> PageMotion.BACK
    else -> PageMotion.FORWARD
}

/** Compose honours the system animator duration scale, including disabled animations. */
@Composable
internal fun PageTransition(screen: Screen, content: @Composable (Screen) -> Unit) {
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    AnimatedContent(
        targetState = screen,
        modifier = Modifier.fillMaxSize(),
        label = "module-navigation",
        transitionSpec = {
            val motion = pageMotion(initialState, targetState)
            if (motion == PageMotion.TAB) {
                fadeIn(tween(180)) togetherWith fadeOut(tween(130))
            } else {
                val forward = motion == PageMotion.FORWARD
                val distance = if (forward) direction else -direction
                val enter = slideInHorizontally(tween(300, easing = FastOutSlowInEasing)) {
                    distance * it / if (forward) 4 else 12
                } + fadeIn(tween(200))
                val exit = slideOutHorizontally(tween(260, easing = FastOutSlowInEasing)) {
                    -distance * it / if (forward) 12 else 4
                } + fadeOut(tween(170))
                enter togetherWith exit
            }
        }
    ) { destination -> content(destination) }
}

@Composable
internal fun progressMotion(value: Float?): Float? {
    if (value == null) return null
    return animateFloatAsState(value.coerceIn(0f, 1f), tween(180), label = "transfer-progress").value
}
