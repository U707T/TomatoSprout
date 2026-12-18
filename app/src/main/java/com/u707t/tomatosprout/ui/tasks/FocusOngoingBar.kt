package com.u707t.tomatosprout.ui.tasks

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.u707t.tomatosprout.ui.feedback.LocalFeedback
import com.u707t.tomatosprout.ui.theme.Radii
import com.u707t.tomatosprout.ui.theme.Space

/**
 * 首页「进行中专注」条：**只读快照 + 命令转发**。
 *
 * 暂停 / 结束按钮不直接改计时，而是交给 FocusActionReceiver 的同一条广播链路，
 * 与通知 / 岛按钮共用一套语义（按按下时刻生效），避免两处各自改计时。
 */
@Composable
internal fun FocusOngoingBar(
    state: FocusOngoingUi,
    taskTitle: String,
    onOpen: () -> Unit,
    onToggle: () -> Unit,
    onStop: () -> Unit,
) {
    val feedback = LocalFeedback.current
    Surface(
        onClick = {
            feedback?.tap()
            onOpen()
        },
        shape = RoundedCornerShape(Radii.md),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(start = Space.lg, end = Space.xs, top = Space.sm, bottom = Space.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.PlayArrow,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(Space.sm))
            Column(Modifier.weight(1f)) {
                Text(
                    taskTitle,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${state.phaseLabel} · ${state.timeLabel}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.awaitingSettle) {
                Text(
                    "去结算",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = Space.md),
                )
            } else if (state.active) {
                TextButton(onClick = {
                    feedback?.tap()
                    onToggle()
                }) { Text(if (state.paused) "继续" else "暂停") }
                TextButton(onClick = {
                    feedback?.reject()
                    onStop()
                }) { Text("结束…", color = MaterialTheme.colorScheme.error) }
            } else {
                Text(
                    "去结算",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = Space.md),
                )
            }
        }
    }
}
