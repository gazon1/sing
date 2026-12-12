package com.singularity.todo.core.ui.components

/**
 * The English date labels, spelled out.
 *
 * The production labels are read from the resource bundle, and the bundle a test
 * sees is the one the process's locale picks — so the words would be the
 * machine's, not the code's. This fixture is the English half of what the
 * `values` bundle holds; the JVM test that reads the bundle says the two agree,
 * so a bundle that drifts is caught rather than believed.
 */
internal fun englishDateLabels(): DateLabels =
    DateLabels(
        shortMonths =
            listOf(
                "Jan",
                "Feb",
                "Mar",
                "Apr",
                "May",
                "Jun",
                "Jul",
                "Aug",
                "Sep",
                "Oct",
                "Nov",
                "Dec",
            ),
        fullMonths =
            listOf(
                "January",
                "February",
                "March",
                "April",
                "May",
                "June",
                "July",
                "August",
                "September",
                "October",
                "November",
                "December",
            ),
        shortWeekdays = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"),
        today = "Today",
        tomorrow = "Tomorrow",
        yesterday = "Yesterday",
        dueDatePattern = "%1\$s, %2\$s %3\$s %4\$s",
        dueDateTimePattern = "%1\$s, %2\$s %3\$s %4\$s %5\$s",
        shortDatePattern = "%1\$s %2\$s",
        shortDateYearPattern = "%1\$s %2\$s %3\$s",
        monthYearPattern = "%1\$s %2\$s",
        chipTimePattern = "%1\$s, %2\$s",
        listSeparator = ", ",
    )

/**
 * The Russian date labels, spelled out.
 *
 * The same counterpart of the English half: the JVM test that reads the
 * bundle says the two agree, so a bundle that drifts is caught rather than
 * believed.
 */
internal fun russianDateLabels(): DateLabels =
    DateLabels(
        shortMonths =
            listOf(
                "янв",
                "фев",
                "мар",
                "апр",
                "мая",
                "июн",
                "июл",
                "авг",
                "сен",
                "окт",
                "ноя",
                "дек",
            ),
        fullMonths =
            listOf(
                "Январь",
                "Февраль",
                "Март",
                "Апрель",
                "Май",
                "Июнь",
                "Июль",
                "Август",
                "Сентябрь",
                "Октябрь",
                "Ноябрь",
                "Декабрь",
            ),
        shortWeekdays = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс"),
        today = "Сегодня",
        tomorrow = "Завтра",
        yesterday = "Вчера",
        dueDatePattern = "%1\$s, %2\$s %3\$s %4\$s",
        dueDateTimePattern = "%1\$s, %2\$s %3\$s %4\$s %5\$s",
        shortDatePattern = "%1\$s %2\$s",
        shortDateYearPattern = "%1\$s %2\$s %3\$s",
        monthYearPattern = "%1\$s %2\$s",
        chipTimePattern = "%1\$s, %2\$s",
        listSeparator = ", ",
    )
