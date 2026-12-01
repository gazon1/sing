# PR review — #3329: seam превью ссылок становится доменно-нейтральным

- Repository: gazon1/sing
- Target: PR #3329 — https://github.com/gazon1/sing/pull/3329
- Base → Head: main (06f2dbabee86b328a30d0e6a588bd8fb1b80a20e) → gazon1/refactor-link-preview-generalize-text-url-select (aba81674687ef899e8f042f834e5a4ff0c8d1e67)
- Reviewed at: 2026-12-01T05:29Z
- Scope: 19 changed files, 687 insertions(+), 150 deletions(-) — четыре issue (#3218, #3219, #3220, #3223): перенос текста/адреса, выделение слота жизненного цикла, вынос карточки в `core/ui/linkpreview`, перенос тумблера в настройки интерфейса; плюс один ADR и регенерированный каталог тегов.

## Verdict

APPROVE — два независимых ревью-прохода (корректность/безопасность и архитектура/границы)
по head `aba8167468` не дали ни одной BLOCKING или MAJOR находки. Единственная MINOR
(#2, доступ к `LinkPreviewCache` внутри composable-обёртки) — принятое решение: это
перенос существующей инфраструктурной интеграции из task-обёртки, а не новый доступ к
кэшу из Compose; исправление потребовало бы нового API состояния доменной модели и
вышло бы за scope четырёх issue. Находка раунда 1 (stale-guard сравнивал адрес, последний
увиденный коллектором, а не адрес, который текст называет сейчас) исправлена и закрыта
детерминированным регрессионным тестом, который проверен мутацией: со старым guard'ом
тест падает.

## Checks

| Check | Command | Result | Notes |
|---|---|---|---|
| Reviewer A — round 1, correctness / security | `chatgpt-use ask --session session-issue-3218 --timeout 1800 --no-stdin "<role A prompt>"` | PASSED | 0 BLOCKING, 0 MAJOR, 1 MINOR — stale-guard (`LinkPreviewSlot.kt`, `observedUrl`) |
| Reviewer B — round 1, architecture / scope | `chatgpt-use ask --session session-issue-3219 --timeout 1800 --no-stdin "<role B prompt>"` | PASSED | 0 BLOCKING, 0 MAJOR, 1 MINOR — тот же stale-guard, независимо сформулирован |
| Reviewer A — round 2, correctness / security | `chatgpt-use ask --session session-issue-3218 --timeout 1800 --no-stdin "<role A prompt, round 2>"` | PASSED | 0 BLOCKING, 0 MAJOR, 1 MINOR — доступ к кэшу в composable; находка раунда 1 признана закрытой |
| Reviewer B — round 2, architecture / scope | `chatgpt-use ask --session session-issue-3219 --timeout 1800 --no-stdin "<role B prompt, round 2>"` | PASSED | без замечаний: «no blocking findings, no confirmed regressions» |
| Shared tests | `./gw :shared:jvmTest` | PASSED | 5338 тестов, 0 падений (полный прогон на `aba8167468`) |
| Shared tests — контрольный поднабор | `./gw :shared:jvmTest --tests "com.singularity.todo.core.linkpreview.*" --tests "com.singularity.todo.feature.tasks.presentation.viewmodel.slot.*"` | PASSED | `LinkPreviewSlotTest` 9/0, `TaskLinkPreviewSlotTest` 9/0 |
| Мутационная проверка guard'а | старый guard восстановлен временно, тест запущен заново | PASSED | тест падает (`expected: <Loading> but was: <Ready(...)>`) — регрессия действительно ловится; после восстановления файла — зелено |
| Lint | `python3 scripts/ktlint-lint.py <changed .kt>` | PASSED | 31 замечание автоформатом, повторная проверка чистая |
| Architecture gate | `easement check` | PASSED | 0 нарушений, 3267 файлов |
| Static analysis | `./gw :shared:detekt` | FAILED | 4 предсуществующие находки в `core/ui/DraftMviViewModel.kt` (`TooGenericExceptionCaught` ×3, `NoSwallowedCancellation` ×1); присутствуют на `origin/main`, в изменённых файлах находок нет |
| Desktop tests | `./gw :desktopApp:test` | PASSED | 263 теста, 0 падений на текущем head |
| PR CI | `gh pr checks 3329` | SKIPPED | коммит несёт `[skip ci]`; пропуск — по прямому указанию автора |

## Findings

| # | Severity | Location | Problem | Impact | Evidence | Status |
|---|---|---|---|---|---|---|
| 1 | MINOR | `shared/src/commonMain/kotlin/com/singularity/todo/core/linkpreview/LinkPreviewSlot.kt` (раунд 1) | Post-refresh guard сравнивал ответ с `observedUrl` — адресом, последним увиденным коллектором потока, обновляемым асинхронно, а не с адресом, который текст называет сейчас | Текст успевает смениться с A на B, пока фетч A в полёте; guard принимал ответ A и показывал превью A при тексте с B — гарантия, которая была в task-реализации до рефакторинга, ослаблена | Оба ревьюера независимо описали одну последовательность; `TaskLinkPreviewSlot.kt` до рефакторинга проверял черновик синхронно | Fixed — `LinkPreviewSlot` получил синхронный accessor `currentUrl: () -> String?`; добавлен детерминированный тест `a late answer for an address the source already dropped is not shown`; тест проверен мутацией |
| 2 | MINOR | `shared/src/commonMain/kotlin/com/singularity/todo/core/ui/linkpreview/LinkPreview.kt` | Обёртка достаёт `LinkPreviewCache` через Koin и вызывает `cache.imagePath(...)` прямо в composable | Потребитель обёртки не может использовать её без Koin-графа приложения; презентационные тесты зависят от кэш-инфраструктуры; формально расходится с формулировкой issue #3220 | `koinInject<LinkPreviewCache>()` и `imagePath()` в теле composable | Accepted — это перенос существующей интеграции из task-обёртки `TaskLinkPreview`; `imagePath` — чистое вычисление пути, без чтения диска и сети; карточка `LinkPreviewCard` инфраструктуры не знает; исправление потребовало бы нового API состояния доменной модели — вне scope |

## Implicit decisions and trade-offs

1. **Слот получает и поток адресов, и синхронный accessor текущего адреса** — intended decision
   - Previous behavior or alternative: task-реализация выводила текущий адрес из черновика синхронно в точке проверки; альтернативы — слот сам владеет источником текста, либо состояние возвращается наружу.
   - Evidence and rationale: `LinkPreviewSlot.kt` (конструктор и `refresh()`), `TaskLinkPreviewSlot.kt` (`currentUrl = { PreviewUrls.firstIn(draftFlow.value.title.value) }`), ADR `docs/decisions/2026-12-01-the-link-preview-seam-is-domain-neutral.md`, раздел Decision.
   - Consequence: слот остаётся доменно-нейтральным (не знает ни про задачи, ни про черновики), а исходная синхронная гарантия сохранена.
   - Failure scenario or unresolved risk: будущий адаптер может дать accessor, отвечающий асинхронно или не из того же источника, что и flow, — гарантия ослабнет без явного падения. Контракт «accessor синхронен и с тем же источником» зафиксирован в KDoc и ADR.
   - Human confirmation: not needed

2. **Наблюдение адреса не вызывает сетевой запрос — обновление инициируется явно** — intended decision
   - Previous behavior or alternative: возможен был слот с автоматической загрузкой; в task-реализации загрузка шла через явный refresh-интент.
   - Evidence and rationale: `LinkPreviewSlot.kt` — коллектор вызывает `observe()`, загрузка только в `refresh()`; `TaskLinkPreviewSlot.kt` сохраняет refresh-интент.
   - Consequence: перекомпозиция и переподписка на поток сами по себе не порождают сетевых запросов.
   - Failure scenario or unresolved risk: потребитель, забудший вызвать `refresh`, увидит бесконечный Loading при отсутствии кэшированного превью.
   - Human confirmation: not needed

3. **Карточка и обёртка вынесены в `core/ui/linkpreview` и не знают ни одного типа задачи** — intended decision
   - Previous behavior or alternative: `feature/tasks/presentation/components/detail/TaskLinkPreview.kt` оставалась task-specific; альтернатива — оставить всё в feature и только переименовать.
   - Evidence and rationale: `core/ui/linkpreview/LinkPreview.kt`, `core/ui/linkpreview/LinkPreviewCard.kt`, ADR, issue #3220.
   - Consequence: UI переиспользуем; низкоуровневая карточка принимает `onOpen` и не зависит от кэша.
   - Failure scenario or unresolved risk: обёртка остаётся привязанной к Koin-графу приложения (находка #2, принята).
   - Human confirmation: not needed

4. **Тумблер переехал в общий раздел интерфейса, ключ хранения и bundle-поле не тронуты** — intended decision
   - Previous behavior or alternative: перенос с переименованием ключа (`LINK_PREVIEWS_ENABLED` → новый) или с миграцией хранимого значения.
   - Evidence and rationale: `InterfaceSettingsScreen.kt` (новая секция Links), `TasksSettingsScreen.kt`, ADR, issue #3223.
   - Consequence: сохранённое пользователем значение остаётся валидным, миграция не требуется; настройку нужно заново найти в новой вкладке.
   - Failure scenario or unresolved risk: discoverability настройки снизилась.
   - Human confirmation: not needed

5. **Теги тестов потеряли префикс задачи (`TASK_LINK_PREVIEW*` → `LINK_PREVIEW*`), каталог регенерирован** — intended decision
   - Previous behavior or alternative: сохранить старые имена тегов ради совместимости существующих сценариев.
   - Evidence and rationale: `core/ui/TestTags.kt`, `Maestro/TAGS.md`, `desktopApp/src/jvmTest/.../TaskDetailLinkPreviewFlowTest.kt`.
   - Consequence: имена тегов отражают принадлежность к общему UI-слою, а не к задачам; затронутый десктопный сценарий обновлён.
   - Failure scenario or unresolved risk: внешние потребители старых имён тегов (вне репозитория) сломаются.
   - Human confirmation: not needed

## Acceptance criteria

| Criterion | Status | Evidence |
|---|---|---|
| #3218 — текст→адрес работает по тексту, а не по заголовку, `TextLinkDetector` остаётся источником истины | MET | `core/linkpreview/PreviewUrls.kt` (`firstIn`), `PreviewUrlsTest.kt` |
| #3219 — жизненный цикл observe/refresh/hide вынесен в доменно-нейтральный слот, task-часть осталась адаптером | MET | `core/linkpreview/LinkPreviewSlot.kt`, `feature/tasks/.../slot/TaskLinkPreviewSlot.kt`, `LinkPreviewSlotTest.kt` (9 тестов) |
| #3220 — карточка и обёртка в `core/ui/linkpreview`, без упоминания типов задач, теги переименованы, каталог регенерирован | MET | `core/ui/linkpreview/{LinkPreview,LinkPreviewCard}.kt`, `core/ui/TestTags.kt`, `Maestro/TAGS.md` |
| #3223 — тумблер в общем интерфейсе, значение хранения и bundle-поле не тронуты | MET | `InterfaceSettingsScreen.kt`, `TasksSettingsScreen.kt`, ADR (ключ `LINK_PREVIEWS_ENABLED`, `SettingsBundle.Tasks.linkPreviewsEnabled` сохранены) |
| Stale-guard не показывает превью адреса, который текст уже не называет | MET | `LinkPreviewSlotTest.kt` — `a late answer for an address the source already dropped is not shown`; проверено мутацией (тест падает на старом guard'е) |

## Not verified

- PR CI — коммит содержит `[skip ci]`, прогон CI не выполнялся (по прямому указанию автора: все CI/CD/pre-commit/pre-push проверки пропущены).
- Полный `./gw :shared:jvmTest` на текущем head прогонялся до amend'а с тем же содержимым кода; агрегат по XML — 5338 тестов, 0 падений. После amend'а контрольный прогон по затронутым пакетам — `LinkPreviewSlotTest` 9/0 и `TaskLinkPreviewSlotTest` 9/0.
- Android-эмулятор и Maestro-сценарии на устройстве не запускались: изменения не трогают Android-специфичный код, но фактический UI на устройстве не наблюдался.
- Multi-profile сценарий: настройка переехала между вкладками настроек, per-profile изоляция сохранённого значения не проверялась отдельно (ключ хранения не менялся).

## Reviewers

| Role | Provider | Verdict | Notes |
|---|---|---|---|
| Correctness / security (раунды 1 и 2) | chatgpt | Round 1: 1 MINOR (исправлена) · Round 2: 1 MINOR (принята) | Round 2: 0 BLOCKING, 0 MAJOR; находка раунда 1 признана закрытой и покрытой детерминированным тестом |
| Architecture / scope (раунды 1 и 2) | chatgpt | Round 1: 1 MINOR (исправлена) · Round 2: без замечаний | Round 2: «no blocking findings, no confirmed regressions»; stale-guard отмечен как закрытый |

Сырые ответы ревьюеров: `round1-role-a-chatgpt.txt`, `round1-role-b-chatgpt.txt`,
`round2-role-a-chatgpt.txt`, `round2-role-b-chatgpt.txt` (в этом же каталоге).

## Remaining risks

- Синхронность `currentUrl` — контракт, а не механизм: адаптер, отвечающий асинхронно, снова ослабит guard. Принято; зафиксировано в KDoc слота и в ADR.
- Доступ к `LinkPreviewCache` в composable-обёртке — принято как есть (находка #2): исправление требует нового API состояния доменной модели, что выходит за scope четырёх issue.
- Discoverability перенесённого тумблера «Preview links» — пользователю нужно заново найти настройку; сохранённое значение при этом валидно.

## Follow-up improvements

| # | Priority | Recommendation | Rationale | Evidence | Benefit | Scope | Existing solution | Separate Issue/PR |
|---|---|---|---|---|---|---|---|---|
| 1 | OPTIONAL | Вынести разрешение локального пути картинки из composable в модель состояния | Позволит использовать `core/ui/linkpreview` без Koin-графа приложения и без кэш-инфраструктуры | `core/ui/linkpreview/LinkPreview.kt`, `core/linkpreview/LinkPreviewCache.kt` | Снижает связность UI-слоя с инфраструктурой кэша | Новый API состояния доменной модели + перенос вызова в адаптер | `LinkPreviewSlot` уже отдаёт состояние слота — расширить его полем пути | Да |
| 2 | OPTIONAL | Проверить per-profile изоляцию сохранённого значения тумблера после переноса вкладки | Настройка переехала между вкладками; ключ не менялся, но поведение при нескольких профилях отдельно не проверялось | `InterfaceSettingsScreen.kt`, `TasksSettingsScreen.kt` | Закрывает непроверенный сценарий | Тест настроек, без изменения кода | Существующие тесты `SettingsBundle`/`SettingsRepository` | Да |
