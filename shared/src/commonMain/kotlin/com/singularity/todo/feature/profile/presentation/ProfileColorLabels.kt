package com.singularity.todo.feature.profile.presentation

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.singularity.todo.core.ui.theme.ProfileIdentityColors
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.profile_color_blue
import singularity_todo.shared.generated.resources.profile_color_custom
import singularity_todo.shared.generated.resources.profile_color_cyan
import singularity_todo.shared.generated.resources.profile_color_green
import singularity_todo.shared.generated.resources.profile_color_grey
import singularity_todo.shared.generated.resources.profile_color_orange
import singularity_todo.shared.generated.resources.profile_color_pink
import singularity_todo.shared.generated.resources.profile_color_purple
import singularity_todo.shared.generated.resources.profile_color_red

/**
 * The name of a profile colour, in the language the app is in.
 *
 * A colour swatch carries no text, so a screen reader has to be told what it
 * is — and what it is told is a word, which belongs to the bundle. The colour
 * itself stays the colour it was: the same RGB, the same place in the order,
 * the same index. Only the name is translated.
 *
 * A colour that is not one of the eight the app offers is a *custom* one, and
 * it says so rather than borrowing another colour's name: a user who made
 * their own swatch must not be told it is Blue.
 *
 * @param color The swatch's colour.
 */
@Composable
fun profileColorName(color: Color): String =
    when (color) {
        ProfileIdentityColors.Blue -> stringResource(Res.string.profile_color_blue)
        ProfileIdentityColors.Green -> stringResource(Res.string.profile_color_green)
        ProfileIdentityColors.Red -> stringResource(Res.string.profile_color_red)
        ProfileIdentityColors.Orange -> stringResource(Res.string.profile_color_orange)
        ProfileIdentityColors.Purple -> stringResource(Res.string.profile_color_purple)
        ProfileIdentityColors.Cyan -> stringResource(Res.string.profile_color_cyan)
        ProfileIdentityColors.Pink -> stringResource(Res.string.profile_color_pink)
        ProfileIdentityColors.Grey -> stringResource(Res.string.profile_color_grey)
        else -> stringResource(Res.string.profile_color_custom)
    }
