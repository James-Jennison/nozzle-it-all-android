package com.nozzleitall.companion

import androidx.compose.runtime.Composable

/** Release builds have no developer pages: nothing is shown, and nothing of the Scan probe or ARCore is built in. */
@Composable
internal fun DeveloperEntry(open: () -> Unit) = Unit

@Composable
internal fun DeveloperScreen(back: () -> Unit) = Unit
