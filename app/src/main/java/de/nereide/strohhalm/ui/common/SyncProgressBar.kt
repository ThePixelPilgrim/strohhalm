package de.nereide.strohhalm.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import de.nereide.strohhalm.R
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import de.nereide.strohhalm.domain.SyncProgress
import de.nereide.strohhalm.domain.SyncRunProgress
import kotlinx.coroutines.delay

/**
 * The run in flight: how far it is, and one block per lane that is working.
 *
 * Two repositories can be at work at once — one downloading, one being
 * indexed — so each gets its own name, clock and bar. Repositories whose pack
 * has arrived and waits for the index lane are only counted: they have nothing
 * to show but the wait.
 *
 * The engine reports object counts rather than bytes, and some phases report
 * no total at all, so a bar falls back to indeterminate rather than inventing
 * a number.
 */
@Composable
fun SyncProgressBar(
    run: SyncRunProgress?,
    modifier: Modifier = Modifier,
    onCancel: (() -> Unit)? = null,
) {
    if (run == null) return

    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.run_count, run.finished, run.total),
                style = MaterialTheme.typography.labelMedium
            )
            // Without this the only way out of a stuck sync is to force-quit the
            // app — which is precisely what strands rows at SYNCING.
            if (onCancel != null) {
                TextButton(onClick = onCancel) {
                    Text(stringResource(R.string.action_stop_sync))
                }
            }
        }
        run.downloading?.let { Lane(it) }
        run.indexing?.let { Lane(it) }
        if (run.queued > 0) {
            Text(
                text = pluralStringResource(R.plurals.run_queued, run.queued, run.queued),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Lane(progress: SyncProgress) {
    // Ticks once a second purely so the elapsed time advances. A label that
    // never changes is indistinguishable from a frozen app, which is exactly
    // the confusion this whole component exists to prevent.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(progress.repoId, progress.startedAt) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val elapsed = if (progress.startedAt > 0) (now - progress.startedAt) / 1000 else 0L

    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Text(
            text = progress.repoName + "  ·  " + formatElapsed(elapsed),
            style = MaterialTheme.typography.labelMedium
        )
        Text(
            text = if (progress.total > 0) {
                stringResource(
                    R.string.progress_of,
                    progress.task,
                    progress.completed,
                    progress.total
                )
            } else {
                stringResource(R.string.progress_indeterminate, progress.task)
            },
            style = MaterialTheme.typography.bodySmall
        )
        Spacer(Modifier.height(4.dp))
        val fraction = progress.fraction
        if (fraction != null) {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth()
            )
        } else {
            CalmIndeterminateBar(modifier = Modifier.fillMaxWidth())
        }
    }
}

private fun formatElapsed(seconds: Long): String {
    val m = seconds / 60
    val s = seconds % 60
    return if (m > 0) "%d:%02d".format(m, s) else "%ds".format(s)
}
