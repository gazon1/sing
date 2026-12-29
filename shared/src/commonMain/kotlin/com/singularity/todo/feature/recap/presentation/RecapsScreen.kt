package com.singularity.todo.feature.recap.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.ui.components.EmptyState
import com.singularity.todo.core.ui.components.LoadingIndicator
import com.singularity.todo.core.ui.components.TopAppBar
import com.singularity.todo.core.ui.text.SelectableText
import com.singularity.todo.feature.recap.domain.model.Recap
import com.singularity.todo.feature.recap.domain.model.RecapPeriod
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.recap_current_day
import singularity_todo.shared.generated.resources.recap_current_week
import singularity_todo.shared.generated.resources.recap_empty_subtitle
import singularity_todo.shared.generated.resources.recap_empty_title
import singularity_todo.shared.generated.resources.recap_failed
import singularity_todo.shared.generated.resources.recap_minutes_tracked
import singularity_todo.shared.generated.resources.recap_notes_created
import singularity_todo.shared.generated.resources.recap_period_day
import singularity_todo.shared.generated.resources.recap_period_week
import singularity_todo.shared.generated.resources.recap_refresh
import singularity_todo.shared.generated.resources.recap_tasks_completed
import singularity_todo.shared.generated.resources.recap_title
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * The recaps: what the user did, period by period.
 *
 * The period the user is living in is on top and is not written — a period
 * that has not closed is not a record yet. The closed periods follow it, newest
 * first.
 */
@Composable
fun RecapsScreen(
    modifier: Modifier = Modifier,
    viewModel: RecapsViewModel = koinViewModel(),
) {
    val state by viewModel.stateFlow.collectAsStateWithLifecycle()

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.recap_title)) },
                actions = {
                    IconButton(
                        onClick = { viewModel.onIntent(RecapsIntent.Refresh) },
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Refresh,
                            contentDescription = stringResource(Res.string.recap_refresh),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(padding),
        ) {
            when (val content = state) {
                RecapsUiState.Loading -> {
                    LoadingIndicator()
                }

                is RecapsUiState.Error -> {
                    EmptyState(
                        title = stringResource(Res.string.recap_failed),
                        subtitle = content.message,
                    )
                }

                is RecapsUiState.Content -> {
                    PeriodSelector(
                        period = content.period,
                        onSelect = { period -> viewModel.onIntent(RecapsIntent.SelectPeriod(period)) },
                    )
                    if (content.generating) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (content.current == null && content.recaps.isEmpty()) {
                        EmptyState(
                            title = stringResource(Res.string.recap_empty_title),
                            subtitle = stringResource(Res.string.recap_empty_subtitle),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(16.dp),
                        ) {
                            content.current?.let { current ->
                                item(key = "current") {
                                    RecapCard(
                                        recap = current,
                                        title = currentTitle(current.period),
                                        isCurrent = true,
                                    )
                                }
                            }
                            items(content.recaps, key = { recap -> recap.id.value }) { recap ->
                                RecapCard(
                                    recap = recap,
                                    title = periodLabel(recap),
                                    isCurrent = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The two periods the recaps are read in. */
@Composable
private fun PeriodSelector(
    period: RecapPeriod,
    onSelect: (RecapPeriod) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RecapPeriod.entries.forEach { candidate ->
            FilterChip(
                selected = candidate == period,
                onClick = { onSelect(candidate) },
                label = { Text(periodLabelOf(candidate)) },
            )
        }
    }
}

/** One recap: its counts, and the tasks it names. */
@Composable
private fun RecapCard(
    recap: Recap,
    title: String,
    isCurrent: Boolean,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors =
            CardDefaults.cardColors(
                containerColor =
                    if (isCurrent) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
            ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            SelectableText(
                text =
                    pluralStringResource(
                        Res.plurals.recap_tasks_completed,
                        recap.tasksCompleted,
                        recap.tasksCompleted,
                    ),
                style = MaterialTheme.typography.bodyMedium,
            )
            SelectableText(
                text =
                    pluralStringResource(
                        Res.plurals.recap_notes_created,
                        recap.notesCreated,
                        recap.notesCreated,
                    ),
                style = MaterialTheme.typography.bodyMedium,
            )
            SelectableText(
                text =
                    pluralStringResource(
                        Res.plurals.recap_minutes_tracked,
                        recap.minutesTracked,
                        recap.minutesTracked,
                    ),
                style = MaterialTheme.typography.bodyMedium,
            )
            recap.highlights.forEach { title ->
                SelectableText(
                    text = "• " + title,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

/** The title of the period the user is living in. */
@Composable
private fun currentTitle(period: RecapPeriod): String =
    when (period) {
        RecapPeriod.Day -> stringResource(Res.string.recap_current_day)
        RecapPeriod.Week -> stringResource(Res.string.recap_current_week)
    }

/** The name of a period, as the selector writes it. */
@Composable
private fun periodLabelOf(period: RecapPeriod): String =
    when (period) {
        RecapPeriod.Day -> stringResource(Res.string.recap_period_day)
        RecapPeriod.Week -> stringResource(Res.string.recap_period_week)
    }

/**
 * The label of a closed period: the days it covers.
 *
 * The dates are written the way the rest of the app writes them — as an ISO
 * date — so that a day and a week read the same way wherever they are read.
 */
private fun periodLabel(recap: Recap): String {
    val start = isoDate(recap.window.start)
    return when (recap.period) {
        RecapPeriod.Day -> start
        RecapPeriod.Week -> start + " – " + isoDate(recap.window.end - 1.milliseconds)
    }
}

/** The date of an instant, in the device's own zone. */
private fun isoDate(instant: Instant): String {
    val date =
        kotlinx.datetime.Instant
            .fromEpochMilliseconds(instant.toEpochMilliseconds())
            .toLocalDateTime(TimeZone.currentSystemDefault())
            .date
    return pad(date.year, 4) + "-" + pad(date.month.number, 2) + "-" + pad(date.dayOfMonth, 2)
}

/**
 * A number, padded to [width] digits.
 *
 * Padded by hand: `"%02d".format()` writes the digits in the device's locale, and
 * on an Arabic phone it writes Arabic-Indic digits into a date that the rest of
 * the app writes in ASCII.
 */
private fun pad(
    value: Int,
    width: Int,
): String {
    val digits = value.toString()
    return if (digits.length >= width) {
        digits
    } else {
        "0".repeat(width - digits.length) + digits
    }
}
