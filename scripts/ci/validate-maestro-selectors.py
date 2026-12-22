#!/usr/bin/env python3
"""
Validates Maestro flow id: selectors against the TestTags.kt catalogue.

Every id: used in a Maestro flow YAML must come from the canonical set in
TestTags.kt (static constants) or be a known dynamic expansion (e.g.
navTab("today") → nav_tab_today). An unknown id: is silently ignored by
Maestro and produces a false green — this script catches those before they
reach CI.

It also catches the second kind of a false green: a command whose selector is
*dropped* rather than unknown. Maestro's `inputText` types into the focused
field, so a selector on it goes nowhere — the text lands in the field above,
and the flow fails on the app's behaviour instead of on its own mistake.

Usage:
    python scripts/ci/validate-maestro-selectors.py [--warn] [flows-dir]

Args:
    flows-dir   Root of Maestro flows (default: Maestro/flows)
    --warn      Exit 0 even if errors are found (advisory mode for initial rollout)

Exit codes:
    0  All selectors valid (or only warnings in --warn mode)
    1  Unknown selectors found (blocking mode)
    2  Usage / file-not-found error
"""

import os
import re
import sys
from pathlib import Path
from typing import List, Set, Tuple

import yaml


# ---------------------------------------------------------------------------
# slug() — must match the algorithm in TestTags.kt
# ---------------------------------------------------------------------------
def slug(s: str) -> str:
    """Lowercase + replace runs of non-alphanumeric with underscore; trim separators at both ends."""
    result = []
    pending_sep = False
    for ch in s.strip():
        if ch.isalnum():
            if pending_sep and result:
                result.append("_")
            result.append(ch.lower())
            pending_sep = False
        else:
            pending_sep = True
    # Strip trailing non-alphanumeric
    while result and not result[-1].isalnum():
        result.pop()
    # Strip leading non-alphanumeric
    while result and not result[0].isalnum():
        result.pop(0)
    if not result:
        return "untitled"
    return "".join(result)


# ---------------------------------------------------------------------------
# Canonical ID set from TestTags.kt static constants
#
# The set below was previously a hand-copied snapshot that drifted from
# TestTags.kt. As of 2026-10-13 we additionally parse TestTags.kt at runtime
# so new `const val` entries are picked up automatically. The hardcoded set
# remains as a fallback for tags that use string templates or are defined
# outside the simple `const val NAME = "value"` pattern.
# ---------------------------------------------------------------------------
_STATIC_CONST_PATTERN = re.compile(r'const\s+val\s+(\w+)\s*=\s*"([^"]+)"')


def _testtags_path() -> Path:
    """Where the UI test-tag catalogue lives.

    It moved from ``shared/`` to ``shared-ui/`` when the shared UI module was
    split out; both locations are looked up so the catalogue is read whichever
    tree it sits in.
    """
    root = Path(__file__).resolve().parents[2]
    for relative in (
        "shared-ui/src/commonMain/kotlin/com/singularity/todo/core/ui/TestTags.kt",
        "shared/src/commonMain/kotlin/com/singularity/todo/core/ui/TestTags.kt",
    ):
        candidate = root / relative
        if candidate.exists():
            return candidate
    return root / ("shared-ui/src/commonMain/kotlin/com/singularity/todo/core/ui/TestTags.kt")


def _parse_testtags_kt() -> Set[str]:
    """Extract all `const val NAME = "value"` strings from TestTags.kt."""
    testtags = _testtags_path()
    if not testtags.exists():
        return set()
    ids: Set[str] = set()
    for m in _STATIC_CONST_PATTERN.finditer(testtags.read_text(encoding="utf-8")):
        ids.add(m.group(2))
    return ids


#: `fun savedAgendaCard(name: String) = "saved_agenda_card_${slug(name)}"` — the
#: prefix a dynamic generator stamps onto everything it emits. Parsed from
#: TestTags.kt so the question "can this id still be produced?" is answered by the
#: file that declares the generator, rather than by whether a flow happens to
#: exercise that path today.
_DYNAMIC_GENERATOR_PATTERN = re.compile(r'"([a-z_0-9]+)_\$\{')


def _live_dynamic_prefixes() -> Set[str]:
    """Prefixes of every dynamic id generator currently declared in TestTags.kt."""
    testtags = _testtags_path()
    if not testtags.exists():
        return set()
    return {
        f"{m.group(1)}_"
        for m in _DYNAMIC_GENERATOR_PATTERN.finditer(testtags.read_text(encoding="utf-8"))
    }


def _is_stale_entry(de_id: str, live_prefixes: Set[str]) -> bool:
    """True when no generator left in TestTags.kt can still produce `de_id`.

    Split out so the predicate is exercised directly rather than re-implemented in
    a test. A second copy of this rule is the exact drift this repository has
    already paid for twice — the copy agrees until the rule changes, and then the
    test keeps passing the version nobody runs.
    """
    return not any(de_id.startswith(prefix) for prefix in live_prefixes)


# ---------------------------------------------------------------------------
# Known finite input spaces for TestTags dynamic functions.
#
# Documents all inputs whose output is deterministic and enumerable.
# Each entry is: (function_name_in_TestTags, input_string, expected_id_prefix).
# The validator uses this only to warn about DYNAMIC_EXPANSIONS entries that
# are NOT used in any flow — which suggests a stale or removed feature.
#
# Functions with unbounded inputs (e.g. taskItem(title), noteItemByTitle(title))
# are not listed here; their outputs are validated solely by being present in
# DYNAMIC_EXPANSIONS. When adding a new finite-space dynamic function, add its
# known inputs here so they are tracked and the validator can catch removals.
#
# Format per entry: (TestTags_function_name, input_display, id_prefix_for_check)
# ---------------------------------------------------------------------------
FINITE_DYNAMIC_SPACES: List[tuple[str, str, str]] = [
    # navTab — the four bottom-bar tabs (prefix: nav_tab_)
    ("navTab", "Today", "nav_tab_"),
    ("navTab", "Inbox", "nav_tab_"),
    ("navTab", "Upcoming", "nav_tab_"),
    ("navTab", "Calendar", "nav_tab_"),
    # Pomodoro is not a tab: it is an entry of the app menu, and a flow
    # addresses it by its MENU_* tag (`menu_pomodoro`). A `navTab(...)` output
    # for it names a node the shell never draws.
    # themeModeButton — 3 ThemeMode values (prefix: settings_theme_mode_)
    ("themeModeButton", "System", "settings_theme_mode_"),
    ("themeModeButton", "Light", "settings_theme_mode_"),
    ("themeModeButton", "Dark", "settings_theme_mode_"),
    # noteFilterChip — filter names from NoteFilter enum
    ("noteFilterChip", "All", "note_filter_chip_"),
    ("noteFilterChip", "Archived", "note_filter_chip_"),
    ("noteFilterChip", "Pinned", "note_filter_chip_"),
    # noteAction — action names from NoteAction enum
    ("noteAction", "Edit", "note_action_"),
    ("noteAction", "Delete", "note_action_"),
    # calendarViewMode — the four CalendarViewMode constants, lowercased
    ("calendarViewMode", "day", "calendar_view_mode_"),
    ("calendarViewMode", "four_days", "calendar_view_mode_"),
    ("calendarViewMode", "week", "calendar_view_mode_"),
    ("calendarViewMode", "month", "calendar_view_mode_"),
    # calendarViewModeSelected — the same four constants, lowercased
    ("calendarViewModeSelected", "day", "calendar_view_mode_selected_"),
    ("calendarViewModeSelected", "four_days", "calendar_view_mode_selected_"),
    ("calendarViewModeSelected", "week", "calendar_view_mode_selected_"),
    ("calendarViewModeSelected", "month", "calendar_view_mode_selected_"),
]

# ---------------------------------------------------------------------------
# Dynamic ID expansions — known inputs for TestTags dynamic functions
# ---------------------------------------------------------------------------
DYNAMIC_EXPANSIONS: Set[str] = {
    # navTab("Today") etc. — the four bottom-bar tabs
    "nav_tab_today",
    "nav_tab_inbox",
    "nav_tab_upcoming",
    "nav_tab_calendar",
    # Not drawn, and kept for exactly one purpose: the composition flow asserts
    # the *absence* of this from the bar, and an id the validator has never
    # heard of cannot be asserted to be missing. Nothing may tap it — a tap on
    # an absent id is the false green this file exists to catch, and the standing
    # guard against it is #2142.
    "nav_tab_pomodoro",
    # menuItem(...) — menu sheet items
    "menu_archive",
    "menu_profiles",
    "menu_settings",
    "menu_calendar",
    "menu_all_projects",
    # menuProjectNode(...) / menuProjectExpander(...) — the menu's project tree.
    # The seed is given the project's id, so the node and its expander are
    # addressable by that id.
    "menu_project_node_roadmap",
    "menu_project_node_childless",
    "menu_project_node_latecomer",
    # The roots-and-their-child fixture: the parent is a root the menu lists,
    # and the child is one that the menu does not — it is behind its parent.
    # The grandchild is one level deeper: the menu does not list it either,
    # and it is reached through the child's own screen.
    "menu_project_node_parent",
    "menu_project_node_child",
    "menu_project_node_grandchild",
    # projectChildRow(...) — a sub-project in the sheet that opens on the
    # parent's own screen.
    "project_child_row_child",
    "project_child_row_grandchild",
    # The bulk fixture — a profile with a hundred projects. The seed writes
    # them with the ids "bulk-001"…, and the flow addresses the first of them.
    "menu_project_node_bulk_001",
    "menu_project_expander_roadmap",
    "menu_project_expander_childless",
    # taskItem(...) — from seed flows
    "task_item_bigoverdue_1",
    "task_item_buy_milk",
    "task_item_buy_milk_edited",
    "task_item_todayreachable",
    "task_item_uniquesearchabletask2026",
    "task_item_water_the_plants",
    "task_item_return_to_today",
    "task_item_return_to_inbox",
    "task_item_task_from_inbox_tab",
    "task_item_task_from_today_tab",
    "task_item_full_task_with_all_fields",
    "task_item_renameme",
    "task_item_yesterdaytask",
    "task_item_todaytask",
    "task_item_tomorrowtask",
    "task_item_write_spec",
    "task_item_worktask",
    "task_item_grocery_run",
    # taskItem(...) — seeded by the seed-helper contract flow: one seed with
    # no WAIT_FOR and one with a WAIT_FOR
    "task_item_helperoptionalinput",
    "task_item_helpernamedentity",
    # taskItem(...) — the task the nav/deep-link-task flow's link addresses:
    # the seed names it, and the helper waits for the row before the link
    # is sent
    "task_item_deep_link_target",
    # taskItem(...) — from the Upcoming feed's flow: its dated rows
    "task_item_due_today",
    "task_item_due_tomorrow",
    "task_item_due_in_three_days",
    "task_item_due_in_six_days",
    # projectCard(...) — from the menu's flows: the full project list's rows
    "project_card_roadmap",
    "project_card_childless",
    "project_card_latecomer",
    # taskCheckbox(...) — from seed flows
    "task_checkbox_buy_milk",
    # subtaskItem(...) — from TASK-SUB-01 flow
    "subtask_item_child_task_one",
    # subtaskDelete(...) — from TASK-SUB-01 flow
    "subtask_delete_child_task_one",
    # taskItem(...) — seeded via DebugSeedActivity for TASK-SUB-01
    "task_item_parent_task",
    # taskItem("Anonymous task") — AUTH-FIRSTRUN-01 anonymous first-run flow
    "task_item_anonymous_task",
    # taskItem(...) — seeded by the SEARCH-08 flow: one title begins with the
    # term, the other only contains it
    "task_item_architecture_of_the_house",
    "task_item_airport_run",
    # taskItem(...) — seeded by Maestro/capture/demo-dataset.yaml, the shared
    # demo profile the capture flows photograph
    "task_item_review_the_launch_checklist",
    "task_item_order_the_kitchen_tiles",
    "task_item_book_the_electrician",
    "task_item_write_the_launch_post",
    "task_item_measure_the_kitchen_counter",
    "task_item_send_the_deposit_invoice",
    # projectCard(...) — the demo profile's project, named "Home renovation"
    "project_card_home_renovation",
    # noteItemByTitle(...) — a note of the demo profile
    "note_item_by_title_launch_post_outline",
    # pomodoroTaskChip(...) — from seed flows
    "pomodoro_task_chip_buy_milk",
    # savedAgendaCard(...) — used in flows
    "saved_agenda_card_work",
    "saved_agenda_card_personal",
    "saved_agenda_card_journey_view",
    "saved_agenda_card_journey_renamed",
    # agendaSection(...) — section headers used in flows
    "agenda_section_today",
    "agenda_section_no_date",
    "agenda_section_overdue",
    "agenda_section_upcoming",
    # agendaSectionToggle / agendaSectionViewAll — the large-overdue flow
    "agenda_section_toggle_overdue",
    "agenda_section_view_all_overdue",
    # "Tomorrow" — the Upcoming tab's first bucket
    "agenda_section_tomorrow",
    # byBlocked() — Statistics health drill-down
    "agenda_section_blocked",
    # byStagnant() — Statistics health drill-down
    "agenda_section_not_touched_in_a_while",
    # projectCard(...) — used in flows
    "project_card_project_alpha",
    "project_card_emoji_flow",
    "project_card_custom_emoji_flow",
    # profileItem(...) — used in profile flows
    "profile_item_personal",
    "profile_item_work",
    # Dialog.title(...) — used in flows
    "dialog_title_priority",
    "dialog_title_discard",
    "dialog_title_delete",
    "dialog_title_delete_view",
    "dialog_title_archive",
    # Note items — desktop/seed
    "note_item_by_title_meeting_notes",
    "note_item_by_title_link_source",
    # agendaSectionTemplate(...)
    "agenda_section_template_by_tag",
    "agenda_section_template_due_date",
    # agendaSelectorOption(...)
    "agenda_selector_option_work",
    # Calendar day cells (hard-coded expanded form)
    "calendar_day_2026_09_15",
    # genUi(...)
    "genui_whatsnew",
    # Menu item slug — "Quick Search" slug = "quick_search"
    "menu_quick_search",
    # Calendar sync provider segments
    "calendar_sync_provider_google_calendar",
    "calendar_sync_provider_system_calendar",
    # Settings tabs (settingsTab function — slug of the tab name)
    "settings_tab_backup",
    "settings_tab_account",
    "settings_tab_aiprovider",
    "settings_tab_calendar",
    "settings_tab_files",
    "settings_tab_taggroups",
    "settings_tab_tags",
    "settings_tab_workschedule",
    "settings_tab_interface",
    "settings_tab_sync",
    "settings_tab_agenda",
    "settings_tab_notifications",
    # Note filter chips (noteFilterChip function — slug of filter name)
    "note_filter_chip_all",
    "note_filter_chip_archived",
    "note_filter_chip_pinned",
    # Theme-mode segmented buttons (themeModeButton function — slug of mode name)
    "settings_theme_mode_system",
    "settings_theme_mode_light",
    "settings_theme_mode_dark",
    # Menu items (menuItem function — slug of the label)
    "menu_notes",
    "menu_search",
    "menu_statistics",
    # Task actions (taskAction function)
    "task_action_archive",
    "task_action_mark_as_completed",
    "task_action_open",
    # Calendar view mode tabs (calendarViewMode function)
    "calendar_view_mode_day",
    # The tag is spelled from the enum constant's name, `FOUR_DAYS`, not from
    # the label the app shows ("4 days"). The label is the app's wording; the
    # constant's name is the mode's identity.
    "calendar_view_mode_four_days",
    "calendar_view_mode_week",
    "calendar_view_mode_month",
    # calendarViewModeSelected — the mode the dropdown says is selected.
    "calendar_view_mode_selected_day",
    "calendar_view_mode_selected_four_days",
    "calendar_view_mode_selected_week",
    "calendar_view_mode_selected_month",
    # Calendar weekday headers (calendarWeekdayHeader function)
    "calendar_weekday_mon",
    "calendar_weekday_tue",
    "calendar_weekday_wed",
    "calendar_weekday_thu",
    "calendar_weekday_fri",
    "calendar_weekday_sat",
    "calendar_weekday_sun",
    # Accent color swatches — used in settings flows (blue is exercised in theme-toggle.yaml)
    "settings_accent_swatch_blue",
    "settings_accent_swatch_purple",
    "settings_accent_swatch_pink",
    "settings_accent_swatch_red",
    "settings_accent_swatch_orange",
    "settings_accent_swatch_yellow",
    "settings_accent_swatch_green",
    "settings_accent_swatch_teal",
    # Agenda selector options (agendaSelectorOption function)
    "agenda_selector_option_none",
    # Reminder offset radio rows (reminderOffsetRadioRow function — slug of label).
    # The generator is still declared in TestTags.kt, so these ids are live: an
    # entry is only reported once the generator behind it is gone.
    "reminder_offset_radio_at_due_time",
    "reminder_offset_radio_15_minutes_before",
    "reminder_offset_radio_1_hour_before",
    "reminder_offset_radio_1_day_before",
}

# ---------------------------------------------------------------------------
# Allowlist: IDs that appear in flows but are NOT in TestTags.kt yet are
# intentionally used (known gaps tracked in TAGS.md missing testTags list).
# These are NOT errors — the validator warns but does not fail on them.
# ---------------------------------------------------------------------------
ALLOWLIST: Set[str] = {
    # Seeded task titles used across multiple flows (not in TestTags as function inputs)
    "task_item_купить_молоко",  # Cyrillic seeded task (tasks/07-cyrillic-title.yaml)
    "task_item_покупки",  # Cyrillic seeded task (search/02-cyrillic.yaml)
    # Seeded task from backup round-trip
    "task_item_backuproundtriptask",
    # Seeded rows of the backup flows: the tasks, the note, the project and
    # the step the backup flows seed and then restore. Every one of them is
    # the slug of a title the flow itself seeds, so the id is what
    # TestTags.taskItem()/noteItemByTitle()/projectCard()/checklistItem()
    # stamps onto the row - the generator is live, and the slug is the flow's
    # own title.
    "task_item_backupprofiletask",
    "task_item_backupprofileblocked",
    "task_item_backupcanceltask",
    "task_item_backupdeathtask",
    "task_item_backupinvalidtask",
    "task_item_backupcontenttask",
    "note_item_by_title_backupprofilenote",
    "project_card_backupprofileproject",
    "project_card_backupdeathproject",
    "checklist_item_backupcontentstep",
    # The title of the system file picker: it belongs to the platform, not to
    # the app, and it is the only way the flow can say that the picker is on
    # the screen.
    "android:id/title",
    # Seeded note titles
    "note_item_by_title_alpha",
    "note_item_by_title_beta",
    # Seeded agenda card
    "saved_agenda_card_my_active_tasks",
    "saved_agenda_card_focus",
    # Seeded offline task
    "task_item_offline_task",
    # Dynamic task_item tags from seed data (validated at runtime, not statically)
    "task_item_attachtesttask2026",
    "task_item_deleteattachtask2026",
    "task_item_emptyurltask2026",
    "task_item_healthoverdue_task",
    "task_item_persistencetask2026",
    "task_item_pinnedtask2026",
    "task_item_pokupki",
    "task_item_rendertesttask2026",
    "task_item_saved_search_2026_alpha",
    "task_item_seed_task",
    # Seeded task titles that are now stable: the seed replaces a task with the
    # same title instead of appending one, so the title a flow seeds is the
    # title the flow can assert on — and the run id has nothing to do with it.
    "task_item_sdnodate",
    "task_item_signout_task",
    "task_item_clearsearchtask2026",
    "task_item_recoverytask2026",
    "task_item_tasknodesc2026",
    "task_item_taskwithdesc2026",
    "task_item_unpinnedtask2026",
    "task_item_anonymous_task",
    "task_item_offline_task",
    "task_item_parent_task",
    "task_item_return_to_inbox",
    "task_item_return_to_today",
    "task_item_todaytask",
    "task_item_tomorrowtask",
    "task_item_uniquesearchabletask2026",
    "task_item_worktask",
    "task_item_yesterdaytask",
    # Dynamic checklist item from seed data
    "checklist_item_milk",
    # Settings content (not yet a TestTags function)
    "settings_content_sync",
    # Note actions used in flows but not in TestTags.kt (pre-existing gap)
    "note_action_edit",
    # Add more as discovered
}

# ---------------------------------------------------------------------------
# Template variable pattern (${VAR}) used in shared sub-flows
# ---------------------------------------------------------------------------
TEMPLATE_VAR_PATTERN = re.compile(r"\$\{[A-Z_][A-Z0-9_]*\}")

# A template that is NOT the uppercase env form: `${output.stamp}` and the
# like. The uppercase form is what a flow receives through `runFlow … env:`,
# and the runner substitutes it before the flow runs. The `output.` form is
# what a flow's OWN script produced — it only exists inside the flow that
# computed it, so a selector that holds it can never resolve.
COMPUTED_VALUE_PATTERN = re.compile(r"\$\{(?![A-Z_][A-Z0-9_]*\})[^}]*\}")


# ---------------------------------------------------------------------------
# Collect all id: values from a YAML file
# ---------------------------------------------------------------------------
def collect_ids_from_file(path: Path) -> List[Tuple[str, int, str]]:
    """Return list of (id_value, line_number, flow_file) tuples."""
    ids = []
    try:
        docs = yaml.safe_load_all(path.read_text(encoding="utf-8"))
    except Exception as e:
        print(f"::error::failed to parse {path}: {e}", file=sys.stderr)
        return []

    for doc in docs:
        if not doc:
            continue
        ids.extend(_collect_ids_recursive(doc, path))

    return ids


# The keys a Maestro `inputText` command may carry besides `text`. Every one of
# them is a selector, and every one of them is dropped without a word.
INPUT_TEXT_SELECTOR_KEYS = ("id", "idRegex", "text", "textRegex", "label")


def collect_input_text_selectors(path: Path) -> List[Tuple[List[str], str]]:
    """Return the `inputText` commands in a flow that carry a selector.

    Maestro's `inputText` takes the text and types it into the *focused* field.
    A selector on the command is dropped without a word: the command log of
    Maestro 2.10 shows `inputTextCommand {text}` where the flow said
    `{id, text}`. The text therefore lands in whatever had the focus — usually
    the field above — and the flow fails on the app's behaviour instead of on
    its own mistake. On 2026-10-25 that is exactly what three auth flows did:
    the password was typed into the email field, the form stayed invalid, and
    the assertion that the error text was on the screen failed for a reason
    that had nothing to do with the app.

    The rule is about the *shape* of the command, not about the id: the id may
    be perfectly valid and still be ignored. A flow that wants to type into a
    field taps it first — `tapOn: {id: …}` then `inputText: "…"` — which is
    the pattern the rest of the tree uses.
    """
    found: List[Tuple[List[str], str]] = []
    try:
        docs = yaml.safe_load_all(path.read_text(encoding="utf-8"))
    except Exception:
        return found

    def walk(node) -> None:
        if isinstance(node, dict):
            for key, value in node.items():
                if key == "inputText" and isinstance(value, dict):
                    selectors = [k for k in INPUT_TEXT_SELECTOR_KEYS if k in value]
                    if selectors:
                        found.append((selectors, str(path)))
                walk(value)
        elif isinstance(node, list):
            for item in node:
                walk(item)

    for doc in docs:
        if doc:
            walk(doc)
    return found


def _collect_ids_recursive(node, path: Path, line_base: int = 0) -> List[Tuple[str, int, str]]:
    """Walk a YAML node and extract all id: values."""
    results = []
    if isinstance(node, dict):
        for key, value in node.items():
            if key == "id" and isinstance(value, str):
                # Get line number from YAML parse info if available
                lc = getattr(value, "__line__", None) or 0
                results.append((value, lc, str(path)))
            elif key in (
                "assertVisible",
                "tapOn",
                "extendedWaitUntil",
                "scrollUntilVisible",
                "openLink",
            ):
                # These keys hold sub-structures that may contain id:
                results.extend(_collect_ids_recursive(value, path))
            else:
                results.extend(_collect_ids_recursive(value, path))
    elif isinstance(node, list):
        for item in node:
            results.extend(_collect_ids_recursive(item, path))
    return results


# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------
def main() -> int:
    warn_mode = "--warn" in sys.argv
    if warn_mode:
        sys.argv.remove("--warn")

    flows_root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("Maestro/flows")
    if not flows_root.exists():
        print(f"::error::flows directory not found: {flows_root}", file=sys.stderr)
        return 2

    all_valid_ids = DYNAMIC_EXPANSIONS | ALLOWLIST | _parse_testtags_kt()

    errors: List[str] = []
    warnings: List[str] = []
    flows_checked = 0

    # Collect all IDs actually used in flows (excluding helpers which use ${VAR} templates)
    ids_used_in_flows: Set[str] = set()
    for flow_path in sorted(flows_root.rglob("*.yaml")):
        if "helpers" in flow_path.parts:
            continue
        flows_checked += 1
        for id_val, line_no, _ in collect_ids_from_file(flow_path):
            # A template variable (${VAR}) anywhere in the id means the concrete value
            # is resolved at runtime by Maestro — we cannot statically validate it.
            # match() only anchors at the start, so `task_item_${RUN_ID}_x` slipped
            # through and was reported as unknown; search() catches the embedded form.
            if TEMPLATE_VAR_PATTERN.search(id_val):
                continue
            location = f"{flow_path}"
            if line_no:
                location += f":{line_no}"
            computed = COMPUTED_VALUE_PATTERN.search(id_val)
            if computed:
                # The id holds a value the flow computed for itself. Maestro
                # cannot resolve it there, and the flow would wait for an
                # element that does not exist — the rule that a computed value
                # reaches a flow through `runFlow … env:` is what stops that.
                errors.append(
                    f"  {location}: a computed value cannot be an id: "
                    f"{id_val!r} — {computed.group(0)} only exists inside the "
                    "flow that computed it. Pass it to the helper instead: "
                    "`runFlow: … env: {NAME}: ${output.…}`, and let the helper "
                    "wait for ${NAME}."
                )
                continue
            ids_used_in_flows.add(id_val)
            if id_val not in all_valid_ids:
                errors.append(f"  {location}: unknown id: {id_val!r}")

        # A selector on `inputText` is ignored by Maestro, so the text goes to
        # the focused field. The flow still type-checks — the id is a real id —
        # so nothing else in this gate would say a word.
        for selectors, location in collect_input_text_selectors(flow_path):
            errors.append(
                f"  {location}: inputText carries a selector "
                f"({', '.join(selectors)}) — Maestro drops it and types into the "
                "focused field; tap the field first: tapOn: {id: …} then inputText"
            )

    # Warn about DYNAMIC_EXPANSIONS entries that are neither used by any flow nor
    # producible by any generator left in TestTags.kt.
    #
    # "Unused" alone is not "stale", and the difference cost this warning its
    # credibility: it named 28 entries, and every one of them was the output of a
    # generator that still exists (`savedAgendaCard("personal")`,
    # `calendarDay("2026-09-15")`, `genUi("whatsnew")`). They are unused because no
    # flow covers that path *yet* — a feature without a test, not a removed one.
    # Deleting them would not have cleaned anything up: a flow written next month
    # would come back "unknown id" against an id this file had deleted, because
    # flow ids are validated against this literal set and nothing expands
    # `saved_agenda_card_${...}` at validation time.
    #
    # So an entry is only reported once its generator is gone from TestTags.kt —
    # which is the event this warning was written to catch.
    live_prefixes = _live_dynamic_prefixes()
    stale_dynamic: List[str] = []
    for de_id in sorted(DYNAMIC_EXPANSIONS):
        if de_id not in ids_used_in_flows:
            # Skip seed-task entries — they are invoked via helpers, not directly.
            if de_id.startswith("task_item_") or de_id.startswith("task_checkbox_"):
                continue
            # Skip pomodoroTaskChip seed entries.
            if de_id.startswith("pomodoro_task_chip_"):
                continue
            if not _is_stale_entry(de_id, live_prefixes):
                continue
            stale_dynamic.append(de_id)

    if stale_dynamic:
        warnings.append(
            f"  DYNAMIC_EXPANSIONS has {len(stale_dynamic)} entry/entries no longer "
            "produced by any generator in TestTags.kt (possible stale):"
        )
        for sid in stale_dynamic:
            warnings.append(f"    - {sid}")
        warnings.append(
            "  Remove stale entries from DYNAMIC_EXPANSIONS when the corresponding feature is removed."
        )

    # Sort errors by file for stable output
    errors.sort()

    if errors:
        print("::group::Maestro selector validation errors")
        print(f"Failed: {len(errors)} selector problem(s) in {flows_checked} flow(s)")
        print()
        for e in errors:
            print(e)
        print("::endgroup::")
        return 1

    if warnings:
        print("::group::Maestro selector warnings")
        for w in warnings:
            print(w)
        print("::endgroup::")

    print(f"✓ All selectors valid ({flows_checked} flow(s) checked)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
