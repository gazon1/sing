package com.singularity.todo.feature.profile.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.theme.ProfileIdentityColors
import com.singularity.todo.core.ui.touchTarget
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.profile_color
import singularity_todo.shared.generated.resources.profile_color_selected

/**
 * The row of colour swatches a new profile picks its colour from.
 *
 * A swatch is a circle of colour and nothing else: it carries no text, so a
 * screen reader has to be told what it is, and what it is told is the colour's
 * name in the app's language. The name is read here, in the composition, because
 * the semantics block is not a composable scope.
 *
 * The selected swatch says so as well — the colour's name and the fact that it
 * is the chosen one — so the state is announced and not only drawn.
 *
 * @param selectedIndex Which swatch is chosen, by its place in the colour order.
 * @param onSelect Called with the index of the swatch that was tapped.
 * @param modifier Compose modifier.
 */
@Composable
fun ProfileColorSwatches(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        ProfileIdentityColors.ordered.forEachIndexed { idx, color ->
            val colorDescription =
                stringResource(Res.string.profile_color, profileColorName(color)) +
                    if (idx == selectedIndex) stringResource(Res.string.profile_color_selected) else ""
            Box(
                modifier =
                    Modifier
                        .touchTarget()
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(color)
                        // A circle of colour is a button a screen reader has to be
                        // able to name — it carries no text, and the check inside
                        // is decorative.
                        .semantics {
                            contentDescription = colorDescription
                        }.clickable(role = Role.Button) { onSelect(idx) },
                contentAlignment = Alignment.Center,
            ) {
                if (idx == selectedIndex) {
                    Icon(
                        Icons.Default.Check,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}
