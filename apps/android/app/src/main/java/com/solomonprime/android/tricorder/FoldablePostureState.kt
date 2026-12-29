package com.solomonprime.android.tricorder

import android.app.Activity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker

enum class FoldablePosture {
  OPEN_FLAT,
  TABLETOP_FLEX,
  BOOK_FLEX,
}

/**
 * Jetpack WindowManager foldable/hinge posture observer (Flip 5 tabletop/flex/open layouts).
 * Degrades cleanly to OPEN_FLAT on non-foldable phones (Z01RD, S6).
 */
@Composable
fun rememberFoldablePosture(): FoldablePosture {
  val context = LocalContext.current
  var posture by remember { mutableStateOf(FoldablePosture.OPEN_FLAT) }

  LaunchedEffect(context) {
    val activity = context as? Activity ?: return@LaunchedEffect
    try {
      WindowInfoTracker.getOrCreate(activity).windowLayoutInfo(activity).collect { info ->
        val fold = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()
        posture =
          when {
            fold == null || fold.state != FoldingFeature.State.HALF_OPENED -> FoldablePosture.OPEN_FLAT
            fold.orientation == FoldingFeature.Orientation.HORIZONTAL -> FoldablePosture.TABLETOP_FLEX
            else -> FoldablePosture.BOOK_FLEX
          }
      }
    } catch (_: Throwable) {
      posture = FoldablePosture.OPEN_FLAT
    }
  }
  return posture
}
