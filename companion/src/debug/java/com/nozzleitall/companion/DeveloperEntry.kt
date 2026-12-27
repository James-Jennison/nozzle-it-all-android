package com.nozzleitall.companion

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.nozzleitall.companion.scanprobe.ScanProbeScreen

/** Debug builds only: the clearly marked way in to the developer's pages. */
@Composable
internal fun DeveloperEntry(open: () -> Unit) {
    NiaCard(Modifier.testTag("developer-scan-probe"), label = "Developer", onClick = open) {
        Text("Scan probe", style = MaterialTheme.typography.titleSmall)
        Muted("Test tool for phone scanning. Test builds only.")
    }
}

@Composable
internal fun DeveloperScreen(back: () -> Unit) = ScanProbeScreen(back)
