package com.androidharness.app.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.androidharness.app.ui.theme.LocalHarnessGlass

/**
 * The NOC mark: a four-point star with a small companion star.
 *
 * Geometry mirrors `res/drawable/ic_launcher_foreground.xml` (the launcher icon)
 * scaled to a 24dp viewport, so the in-app identity and the home-screen icon
 * match. Filled, not stroked, it stays crisp at 14dp and holds up at 56dp.
 */
val PromptMark: ImageVector = ImageVector.Builder(
    name = "PromptMark",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        // The big star.
        moveTo(12f, 3.5f)
        curveTo(12.4f, 8.6f, 14.4f, 10.6f, 19.5f, 11f)
        curveTo(14.4f, 11.4f, 12.4f, 13.4f, 12f, 18.5f)
        curveTo(11.6f, 13.4f, 9.6f, 11.4f, 4.5f, 11f)
        curveTo(9.6f, 10.6f, 11.6f, 8.6f, 12f, 3.5f)
        close()
    }
    path(fill = SolidColor(Color.Black)) {
        // The companion.
        moveTo(18.6f, 14.6f)
        curveTo(18.85f, 17.1f, 19.6f, 17.85f, 22.1f, 18.1f)
        curveTo(19.6f, 18.35f, 18.85f, 19.1f, 18.6f, 21.6f)
        curveTo(18.35f, 19.1f, 17.6f, 18.35f, 15.1f, 18.1f)
        curveTo(17.6f, 17.85f, 18.35f, 17.1f, 18.6f, 14.6f)
        close()
    }
}.build()

/**
 * Brand tile: the AH monogram on a near-black (light theme) / near-white (dark
 * theme) rounded square. Deliberately monochrome, the dynamic accent is reserved
 * for actions, not logos.
 */
@Composable
fun HarnessMark(
    size: Dp,
    modifier: Modifier = Modifier,
) {
    // Harness Glass clears the surface role, so the glyph falls back to the glass base color.
    val ink = MaterialTheme.colorScheme.surface.takeIf { it.alpha > 0f } ?: LocalHarnessGlass.current.surface
    Surface(
        color = MaterialTheme.colorScheme.onSurface,
        contentColor = ink,
        shape = RoundedCornerShape(size * 0.28f),
        modifier = modifier.size(size),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                PromptMark,
                contentDescription = null,
                modifier = Modifier.size(size * 0.7f),
            )
        }
    }
}
