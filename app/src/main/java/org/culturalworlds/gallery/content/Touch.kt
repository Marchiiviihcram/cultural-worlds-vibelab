package org.culturalworlds.gallery.content

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.pico.spatial.ui.foundation.hover.SpatialHoverEffectGroup
import com.pico.spatial.ui.foundation.hover.spatialHoverEffect
import com.pico.spatial.ui.foundation.hover.spatialHoverEffectGroup
import com.pico.spatial.ui.foundation.hover.tween

// The system draws this light over whatever the visitor looks or points at, so it always shows what a
// pinch would press. It never tells the application, which therefore needs no permission for it.

private val GLOW = Color(0x47ffd9a0)

/** Fills the box with light while it is looked at. */
@Composable
internal fun BoxScope.Light(shape: RoundedCornerShape, fill: Color = GLOW) = Box(
    Modifier.matchParentSize().spatialHoverEffect { now ->
        animation(tween(durationMillis = 120)) { alpha(if (now.isActive) 1f else 0f) }
    }.background(fill, shape).border(4.dp, Color(0xffffe9c8), shape)
)

/** Something to press. [said] is its name for those who listen, and for the checks. */
@Composable
internal fun Pressable(
    act: () -> Unit, modifier: Modifier = Modifier, shape: RoundedCornerShape = RoundedCornerShape(30.dp),
    said: String? = null, lit: Boolean = true, fill: Color = GLOW, content: @Composable BoxScope.() -> Unit,
) {
    val group = remember { SpatialHoverEffectGroup.obtain() }
    val words = if (said == null) modifier else modifier.clearAndSetSemantics {
        text = AnnotatedString(said)
        role = Role.Button
        onClick { act(); true }
    }
    Box(
        words.clip(shape).spatialHoverEffectGroup(group).clickable(onClick = act),
        contentAlignment = Alignment.Center, propagateMinConstraints = true,
    ) {
        content()
        if (lit) Light(shape, fill)
    }
}
