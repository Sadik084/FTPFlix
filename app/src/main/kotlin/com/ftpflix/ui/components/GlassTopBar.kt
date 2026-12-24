package com.ftpflix.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Deprecated("Renamed to TopBar; this name implied a blur it does not provide.")
@Composable
fun GlassTopBar(
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
    title: String = "FTPFLIX",
    scrolledFraction: Float = 0f,
) = TopBar(onSearch, modifier, title, scrolledFraction)
