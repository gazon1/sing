package com.singularity.todo.feature.tasks.presentation.components.detail

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.core.ui.components.localizedShortDateWithYear
import com.singularity.todo.core.ui.components.rememberDateLabels
import com.singularity.todo.core.ui.components.sheet.DatePickerSheet
import com.singularity.todo.core.ui.focus.keyboardOwnedByTextEntry
import com.singularity.todo.core.ui.focus.restorableFocus
import com.singularity.todo.core.ui.preview.PreviewThemed
import com.singularity.todo.core.ui.preview.noopClick
import com.singularity.todo.core.ui.textfields.dayOfMonthTransformation
import com.singularity.todo.core.ui.textfields.recurrenceIntervalTransformation
import com.singularity.todo.core.ui.textfields.rememberAnchoredTextFieldState
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.Interval
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.Monthly
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.RecurrenceBase
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.Weekly
import com.singularity.todo.feature.tasks.domain.model.RecurrenceSpec.Yearly
import com.singularity.todo.feature.tasks.domain.model.RecurrenceTermination
import com.singularity.todo.feature.tasks.presentation.components.RecurrenceFormatters
import com.singularity.todo.feature.tasks.presentation.components.RecurrenceFormatters.baseLabel
import com.singularity.todo.feature.tasks.presentation.components.RecurrenceSentence
import com.singularity.todo.feature.tasks.presentation.components.TaskEditorSheetHost
import com.singularity.todo.feature.tasks.presentation.components.weekdayResource
import com.singularity.todo.preview.PreviewFixtures
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.number
import kotlinx.datetime.plus
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.recurrence_change
import singularity_todo.shared.generated.resources.recurrence_day_of_month
import singularity_todo.shared.generated.resources.recurrence_day_of_month_hint
import singularity_todo.shared.generated.resources.recurrence_do_not_repeat
import singularity_todo.shared.generated.resources.recurrence_ends
import singularity_todo.shared.generated.resources.recurrence_ends_never
import singularity_todo.shared.generated.resources.recurrence_ends_on_date
import singularity_todo.shared.generated.resources.recurrence_every
import singularity_todo.shared.generated.resources.recurrence_frequency
import singularity_todo.shared.generated.resources.recurrence_mode
import singularity_todo.shared.generated.resources.recurrence_month_label
import singularity_todo.shared.generated.resources.recurrence_option_daily
import singularity_todo.shared.generated.resources.recurrence_option_day_of_month
import singularity_todo.shared.generated.resources.recurrence_option_monthly
import singularity_todo.shared.generated.resources.recurrence_option_specific_weekdays
import singularity_todo.shared.generated.resources.recurrence_option_weekly
import singularity_todo.shared.generated.resources.recurrence_option_yearly
import singularity_todo.shared.generated.resources.recurrence_option_yearly_on_date
import singularity_todo.shared.generated.resources.recurrence_picker_title
import singularity_todo.shared.generated.resources.recurrence_preview
import singularity_todo.shared.generated.resources.recurrence_unit_day
import singularity_todo.shared.generated.resources.recurrence_unit_month
import singularity_todo.shared.generated.resources.recurrence_unit_week
import singularity_todo.shared.generated.resources.recurrence_unit_year

/**
 * Recurrence rule picker bottom sheet.
 *
 * Supports all [RecurrenceSpec] types: Interval (daily/weekly/monthly/yearly),
 * Weekly (specific weekdays), Monthly (day of month), Yearly (month + day).
 *
 * @param currentSpec The currently selected recurrence spec, or null for no recurrence.
 * @param anchorDate The date to use as anchor for preview (typically task's due date or today).
 * @param dueDate The task's due date, or null when it has none. The preview says
 *        when the series starts only when the rule hangs on this date; the anchor
 *        above falls back to today, and today is not a date the task has. It has
 *        no default: a caller that forgets it would show a rule without a start
 *        date, and "no due date" is a thing to say out loud.
 * @param onApply Called with the selected [RecurrenceSpec], or null to clear recurrence.
 * @param onDismiss Called when the user dismisses the sheet.
 */
@OptIn(ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun RecurrencePickerSheet(
    currentSpec: RecurrenceSpec?,
    anchorDate: LocalDate,
    dueDate: LocalDate?,
    onApply: (RecurrenceSpec?) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedBase by remember {
        mutableStateOf(
            currentSpec?.base
                ?: RecurrenceBase.FROM_COMPLETION,
        )
    }
    var selectedType by remember {
        mutableStateOf(
            currentSpec?.specType()
                ?: SpecType.INTERVAL_DAY,
        )
    }
    var intervalAmount by remember {
        mutableIntStateOf(
            currentSpec?.intervalAmount()
                ?: 1,
        )
    }
    var selectedUnit by remember {
        mutableStateOf(
            currentSpec?.intervalUnit()
                ?: DateTimeUnit.WEEK,
        )
    }
    var selectedWeekdays by remember {
        mutableStateOf(
            (currentSpec as? Weekly)?.weekdays?.toImmutableSet()
                ?: persistentSetOf(anchorDate.dayOfWeek.ordinal + 1),
        )
    }
    var monthlyDay by remember {
        mutableIntStateOf(
            (currentSpec as? Monthly)?.dayOfMonth
                ?: anchorDate.day,
        )
    }
    var yearlyMonth by remember {
        mutableStateOf(
            (currentSpec as? Yearly)?.month
                ?: anchorDate.month.number,
        )
    }
    var yearlyDay by remember {
        mutableIntStateOf(
            (currentSpec as? Yearly)?.day
                ?: anchorDate.day,
        )
    }
    var endDate by remember { mutableStateOf(currentSpec?.termination?.endDate) }
    var pickingEndDate by remember { mutableStateOf(false) }

    val spec =
        remember(
            selectedBase,
            selectedType,
            intervalAmount,
            selectedUnit,
            selectedWeekdays,
            monthlyDay,
            yearlyMonth,
            yearlyDay,
            endDate,
        ) {
            buildSpec(
                endDate,
                selectedType,
                selectedBase,
                intervalAmount,
                selectedUnit,
                selectedWeekdays,
                monthlyDay,
                yearlyMonth,
                yearlyDay,
            )
        }

    TaskEditorSheetHost(
        title = stringResource(Res.string.recurrence_picker_title),
        onClose = onDismiss,
        onConfirm = { onApply(spec) },
        // The ✓ commits the pending rule, so it is the button a flow has to press.
        // The tag was declared in the registry and tapped by the Maestro flow while
        // no element carried it — the sheet that hosts the picker rendered a header
        // without a ✓, and the picker's own ✓ had no tag.
        testTagConfirm = TestTags.SHEET_CONFIRM,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
        ) {
            // ── Clear recurrence ─────────────────────────────────────────────
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag(TestTags.RECURRENCE_OPTION_NONE)
                        .selectable(
                            selected = currentSpec == null,
                            onClick = { onApply(null) },
                            role = Role.RadioButton,
                        ).padding(vertical = 8.dp, horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = currentSpec == null, onClick = null)
                Text(
                    text = stringResource(Res.string.recurrence_do_not_repeat),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }

            Spacer(Modifier.height(8.dp))

            ModeSelector(
                selectedBase = selectedBase,
                onBaseChange = { selectedBase = it },
            )

            Spacer(Modifier.height(16.dp))

            // ── Type selector ───────────────────────────────────────────────
            FrequencySelector(
                selectedType = selectedType,
                onSelectedTypeChange = { selectedType = it },
            )

            Spacer(Modifier.height(12.dp))

            // ── Interval amount + unit ──────────────────────────────────────
            when (selectedType) {
                SpecType.INTERVAL_DAY, SpecType.INTERVAL_WEEK,
                SpecType.INTERVAL_MONTH, SpecType.INTERVAL_YEAR,
                -> {
                    IntervalEditor(
                        amount = intervalAmount,
                        unit = selectedUnit,
                        type = selectedType,
                        onAmountChange = { intervalAmount = it },
                        onUnitChange = { selectedUnit = it },
                    )
                }

                SpecType.WEEKLY -> {
                    WeekdayEditor(
                        selected = selectedWeekdays,
                        onChange = { selectedWeekdays = it },
                    )
                }

                SpecType.MONTHLY -> {
                    DayOfMonthEditor(
                        day = monthlyDay,
                        onChange = { monthlyDay = it },
                    )
                }

                SpecType.YEARLY -> {
                    YearlyEditor(
                        month = yearlyMonth,
                        day = yearlyDay,
                        onMonthChange = { yearlyMonth = it },
                        onDayChange = { yearlyDay = it },
                    )
                }
            }

            Spacer(Modifier.height(16.dp))

            TerminationSection(
                endDate = endDate,
                anchorDate = anchorDate,
                onEndDateChange = { endDate = it },
                onPickEndDate = { pickingEndDate = true },
            )

            Spacer(Modifier.height(16.dp))

            PreviewSection(spec = spec, anchorDate = anchorDate, dueDate = dueDate)

            Spacer(Modifier.height(16.dp))
        }
    }

    // The date picker opens over this sheet rather than replacing it, so the
    // frequency chosen above is still on screen to sanity-check the bound against.
    if (pickingEndDate) {
        DatePickerSheet(
            initialDate = endDate,
            onDateSelected = { date ->
                endDate = date
                pickingEndDate = false
            },
            onDismiss = { pickingEndDate = false },
        )
    }
}

// ─── buildSpec ──────────────────────────────────────────────────────────────────

/**
 * Builds a [RecurrenceSpec] from the current picker state.
 *
 * A series with no end date stores `termination = null` rather than an empty
 * wrapper, so an unbounded rule keeps exactly the JSON it had before this field existed.
 */
private fun buildSpec(
    endDate: LocalDate?,
    selectedType: SpecType,
    selectedBase: RecurrenceBase,
    intervalAmount: Int,
    @Suppress("UNUSED_PARAMETER") selectedUnit: DateTimeUnit, // intentionally present for API symmetry
    selectedWeekdays: Set<Int>,
    monthlyDay: Int,
    yearlyMonth: Int,
    yearlyDay: Int,
): RecurrenceSpec {
    val termination = endDate?.let { RecurrenceTermination(it) }
    return when (selectedType) {
        SpecType.INTERVAL_DAY -> Interval(selectedBase, intervalAmount, DateTimeUnit.DAY, termination)
        SpecType.INTERVAL_WEEK -> Interval(selectedBase, intervalAmount, DateTimeUnit.WEEK, termination)
        SpecType.INTERVAL_MONTH -> Interval(selectedBase, intervalAmount, DateTimeUnit.MONTH, termination)
        SpecType.INTERVAL_YEAR -> Interval(selectedBase, intervalAmount, DateTimeUnit.YEAR, termination)
        SpecType.WEEKLY -> Weekly(selectedBase, selectedWeekdays, termination)
        SpecType.MONTHLY -> Monthly(selectedBase, monthlyDay, termination)
        SpecType.YEARLY -> Yearly(selectedBase, yearlyMonth, yearlyDay, termination)
    }
}

/**
 * The mode (base) selector — "From completion" vs "From due date".
 */
@Composable
private fun ModeSelector(
    selectedBase: RecurrenceBase,
    onBaseChange: (RecurrenceBase) -> Unit,
) {
    Text(
        text = stringResource(Res.string.recurrence_mode),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        RecurrenceBase.entries.forEachIndexed { index, base ->
            SegmentedButton(
                selected = selectedBase == base,
                onClick = { onBaseChange(base) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = RecurrenceBase.entries.size),
                label = { Text(baseLabel(base), style = MaterialTheme.typography.labelSmall) },
            )
        }
    }
}

/**
 * The frequency (type) selector — Daily / Weekly / Monthly / etc.
 */
@Composable
private fun FrequencySelector(
    selectedType: SpecType,
    onSelectedTypeChange: (SpecType) -> Unit,
) {
    Text(
        text = stringResource(Res.string.recurrence_frequency),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
    Column(modifier = Modifier.selectableGroup()) {
        SpecType.entries.forEach { type ->
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag(type.testTag())
                        .selectable(
                            selected = selectedType == type,
                            onClick = { onSelectedTypeChange(type) },
                            role = Role.RadioButton,
                        ).padding(vertical = 6.dp, horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selectedType == type, onClick = null)
                Text(
                    text = stringResource(type.labelRes()),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
        }
    }
}

/**
 * The recurrence preview — the rule as a sentence, and the next occurrence
 * based on the anchor date.
 *
 * The sentence is the same one the task detail row wears, so the rule reads the
 * same in the place it is chosen and in the place it is shown.
 */
@Composable
private fun PreviewSection(
    spec: RecurrenceSpec,
    anchorDate: LocalDate,
    dueDate: LocalDate?,
) {
    Text(
        text = stringResource(Res.string.recurrence_preview),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
    ) {
        Text(
            text = RecurrenceSentence(spec, dueDate),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.testTag(TestTags.RECURRENCE_PICKER_PREVIEW),
        )
    }
    Text(
        text = RecurrenceFormatters.nextOccurrencePreview(anchorDate, spec),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 8.dp),
    )
}

/**
 * The "Ends" section of the recurrence picker.
 *
 * Off by default: an unbounded series keeps the behaviour it had before this
 * control existed — setting the end date to null means "never stops".
 */
@Composable
private fun TerminationSection(
    endDate: LocalDate?,
    anchorDate: LocalDate,
    onEndDateChange: (LocalDate?) -> Unit,
    onPickEndDate: () -> Unit,
) {
    Text(
        text = stringResource(Res.string.recurrence_ends),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(TestTags.RECURRENCE_ENDS_NEVER)
                .selectable(
                    selected = endDate == null,
                    onClick = { onEndDateChange(null) },
                    role = Role.RadioButton,
                ).padding(vertical = 6.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = endDate == null, onClick = null)
        Text(
            text = stringResource(Res.string.recurrence_ends_never),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .testTag(TestTags.RECURRENCE_ENDS_ON_DATE)
                .selectable(
                    selected = endDate != null,
                    // Default to a year out rather than today: an end date of
                    // today would stop the series on its very next occurrence.
                    onClick = { onEndDateChange(endDate ?: anchorDate.plus(1, DateTimeUnit.YEAR)) },
                    role = Role.RadioButton,
                ).padding(vertical = 6.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = endDate != null, onClick = null)
        Text(
            text = stringResource(Res.string.recurrence_ends_on_date),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 12.dp),
        )
    }
    if (endDate != null) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .testTag(TestTags.RECURRENCE_END_DATE_VALUE)
                    .clickable { onPickEndDate() },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = localizedShortDateWithYear(endDate),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = stringResource(Res.string.recurrence_change),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun IntervalEditor(
    amount: Int,
    unit: DateTimeUnit.DateBased,
    type: SpecType,
    onAmountChange: (Int) -> Unit,
    onUnitChange: (DateTimeUnit.DateBased) -> Unit,
) {
    val unitsForType =
        when (type) {
            SpecType.INTERVAL_DAY -> listOf(DateTimeUnit.DAY to stringResource(Res.string.recurrence_unit_day))
            SpecType.INTERVAL_WEEK -> listOf(DateTimeUnit.WEEK to stringResource(Res.string.recurrence_unit_week))
            SpecType.INTERVAL_MONTH -> listOf(DateTimeUnit.MONTH to stringResource(Res.string.recurrence_unit_month))
            SpecType.INTERVAL_YEAR -> listOf(DateTimeUnit.YEAR to stringResource(Res.string.recurrence_unit_year))
            else -> emptyList()
        }

    // The field owns the text; the amount is only committed when the text is a valid
    // number. An invalid edit is rejected outright, so the text snaps back to the last
    // valid value — exactly what the old onValueChange guard did.
    //
    // The text is anchored to the committed amount: the amount is the value the app
    // keeps, and the field follows it when it changes — a rejected edit snaps back
    // here, and so does an amount changed from outside the field.
    val amountState = rememberAnchoredTextFieldState(amount.toString())
    // The field is a target the focus can go back to: the palette gives the
    // focus back to the field it was opened from, and this field is one of
    // them — the requester is the field's own, so the focus goes back to the
    // field and not to a node that only looks like it.
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(amountState) {
        snapshotFlow { amountState.text.toString() }
            .distinctUntilChanged()
            .collect { text ->
                text
                    .toIntOrNull()
                    ?.let { v -> if (v > 0) onAmountChange(v) }
            }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            state = amountState,
            label = { Text(stringResource(Res.string.recurrence_every)) },
            modifier =
                Modifier
                    .width(80.dp)
                    .focusRequester(focusRequester)
                    .restorableFocus(focusRequester)
                    .keyboardOwnedByTextEntry(),
            inputTransformation = recurrenceIntervalTransformation(),
        )
        Spacer(Modifier.width(8.dp))
        Column {
            unitsForType.forEach { (u, label) ->
                Row(
                    modifier =
                        Modifier
                            .selectable(
                                selected = unit == u,
                                onClick = { onUnitChange(u) },
                                role = Role.RadioButton,
                            ).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = unit == u, onClick = null)
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WeekdayEditor(
    selected: ImmutableSet<Int>,
    onChange: (ImmutableSet<Int>) -> Unit,
) {
    val weekdays = (1..7).map { it to stringResource(weekdayResource(it)) }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        weekdays.forEach { (iso, name) ->
            FilterChip(
                selected = iso in selected,
                onClick = {
                    onChange(
                        if (iso in selected) (selected - iso).toImmutableSet() else (selected + iso).toImmutableSet(),
                    )
                },
                label = { Text(name) },
            )
        }
    }
}

@Composable
private fun DayOfMonthEditor(
    day: Int,
    onChange: (Int) -> Unit,
) {
    // Same contract as the interval amount: the text snaps back when it is not a day
    // of the month. Anchored to the committed day, for the same reason.
    val dayState = rememberAnchoredTextFieldState(day.toString())
    // The field is a target the focus can go back to: the palette gives the
    // focus back to the field it was opened from, and this field is one of
    // them — the requester is the field's own, so the focus goes back to the
    // field and not to a node that only looks like it.
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(dayState) {
        snapshotFlow { dayState.text.toString() }
            .distinctUntilChanged()
            .collect { text ->
                text
                    .toIntOrNull()
                    ?.let { d -> if (d in 1..31) onChange(d) }
            }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            state = dayState,
            label = { Text(stringResource(Res.string.recurrence_day_of_month)) },
            modifier =
                Modifier
                    .width(140.dp)
                    .focusRequester(focusRequester)
                    .restorableFocus(focusRequester)
                    .keyboardOwnedByTextEntry(),
            inputTransformation = dayOfMonthTransformation(),
        )
        Text(
            text = stringResource(Res.string.recurrence_day_of_month_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun YearlyEditor(
    month: Int,
    day: Int,
    onMonthChange: (Int) -> Unit,
    onDayChange: (Int) -> Unit,
) {
    // The twelve month names are the ones the dates are written with: a month
    // is named one way in the app and not another way in the picker about it.
    val labels = rememberDateLabels()
    val months = (1..12).map { it to labels.monthName(it) }
    Column {
        Text(
            text = stringResource(Res.string.recurrence_month_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            months.forEach { (m, name) ->
                FilterChip(
                    selected = month == m,
                    onClick = { onMonthChange(m) },
                    label = { Text(name) },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        DayOfMonthEditor(day = day, onChange = onDayChange)
    }
}

// ─── Spec type enum ───────────────────────────────────────────────────────────

private enum class SpecType {
    INTERVAL_DAY,
    INTERVAL_WEEK,
    INTERVAL_MONTH,
    INTERVAL_YEAR,
    WEEKLY,
    MONTHLY,
    YEARLY,
}

/** The translated label for this frequency option. */
private fun SpecType.labelRes(): StringResource =
    when (this) {
        SpecType.INTERVAL_DAY -> Res.string.recurrence_option_daily
        SpecType.INTERVAL_WEEK -> Res.string.recurrence_option_weekly
        SpecType.INTERVAL_MONTH -> Res.string.recurrence_option_monthly
        SpecType.INTERVAL_YEAR -> Res.string.recurrence_option_yearly
        SpecType.WEEKLY -> Res.string.recurrence_option_specific_weekdays
        SpecType.MONTHLY -> Res.string.recurrence_option_day_of_month
        SpecType.YEARLY -> Res.string.recurrence_option_yearly_on_date
    }

/**
 * The stable test tag for a frequency option.
 *
 * Keyed on the enum constant, never on translated copy.
 */
private fun SpecType.testTag(): String =
    when (this) {
        SpecType.INTERVAL_DAY -> TestTags.RECURRENCE_OPTION_DAILY
        SpecType.INTERVAL_WEEK -> TestTags.RECURRENCE_OPTION_WEEKLY
        SpecType.INTERVAL_MONTH -> TestTags.RECURRENCE_OPTION_MONTHLY
        SpecType.INTERVAL_YEAR -> TestTags.RECURRENCE_OPTION_YEARLY
        SpecType.WEEKLY -> TestTags.RECURRENCE_OPTION_SPECIFIC_WEEKDAYS
        SpecType.MONTHLY -> TestTags.RECURRENCE_OPTION_DAY_OF_MONTH
        SpecType.YEARLY -> TestTags.RECURRENCE_OPTION_YEARLY_ON_DATE
    }

// ─── Helpers ─────────────────────────────────────────────────────────────────

private fun RecurrenceSpec.specType(): SpecType =
    when (this) {
        is Interval -> {
            when (unit) {
                DateTimeUnit.DAY -> SpecType.INTERVAL_DAY
                DateTimeUnit.WEEK -> SpecType.INTERVAL_WEEK
                DateTimeUnit.MONTH -> SpecType.INTERVAL_MONTH
                DateTimeUnit.YEAR -> SpecType.INTERVAL_YEAR
                else -> SpecType.INTERVAL_DAY
            }
        }

        is Weekly -> {
            SpecType.WEEKLY
        }

        is Monthly -> {
            SpecType.MONTHLY
        }

        is Yearly -> {
            SpecType.YEARLY
        }
    }

private fun RecurrenceSpec.intervalAmount(): Int =
    (this as? Interval)?.amount
        ?: 1

private fun RecurrenceSpec.intervalUnit(): DateTimeUnit.DateBased =
    (this as? Interval)?.unit
        ?: DateTimeUnit.WEEK

// ===== Preview =====

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun RecurrencePickerSheetPreview() =
    PreviewThemed(darkTheme = false) {
        RecurrencePickerSheet(
            currentSpec = null,
            anchorDate = PreviewFixtures.today,
            dueDate = null,
            onApply = { },
            onDismiss = noopClick,
        )
    }

@androidx.compose.ui.tooling.preview.Preview
@Composable
private fun RecurrencePickerSheetWeeklyPreview() =
    PreviewThemed(darkTheme = false) {
        RecurrencePickerSheet(
            currentSpec =
                Weekly(
                    base = RecurrenceBase.FROM_DUE,
                    weekdays = setOf(1, 3, 5),
                ),
            anchorDate = PreviewFixtures.today,
            dueDate = null,
            onApply = { },
            onDismiss = noopClick,
        )
    }
