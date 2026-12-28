package com.lagradost.cloudstream4.desktop.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.lagradost.cloudstream4.desktop.data.tr
import com.lagradost.cloudstream4.compose.ProfileAvatar as SharedAvatar

typealias Avatar = com.lagradost.cloudstream4.compose.Avatar

val Avatar.title: String get() = tr(english)

/** The picture of a profile. Decoration, the name next to it says who it is */
@Composable
fun ProfileAvatar(avatar: Int, size: Dp, modifier: Modifier = Modifier, corner: Dp = size * 0.22f) = SharedAvatar(avatar, size, modifier, corner)
