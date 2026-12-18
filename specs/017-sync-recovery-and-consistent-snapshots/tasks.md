---
description: "Task list for the sync recovery protocol and consistent snapshot boundaries"
---

# Tasks: Протокол восстановления синхронизации и согласованные границы snapshot

**Input**: Design documents from `/specs/017-sync-recovery-and-consistent-snapshots/`

**Prerequisites**: `spec.md` (обязателен), ADR
`docs/decisions/2026-12-18-the-pull-cursor-holds-at-an-event-this-build-cannot-read.md`,
`docs/decisions/2026-12-18-the-catch-up-strategy-for-a-type-the-client-gained-late.md`,
`docs/decisions/2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot.md`

**Tests**: включены. Спецификация определяет проверяемые требования (FR-001…FR-037)
и инварианты (INV-001…INV-015), а раздел «Проверка требований» сопоставляет каждое
требование с существующим автотестом. Конкурентное поведение проверяется на
настоящем PostgreSQL независимыми транзакциями, а не задержками.

**Organization**: задачи сгруппированы по user story, чтобы каждую историю можно
было реализовать, проверить и выпустить независимо.

## Формат: `[ID] [P?] [Story] Описание`

- **[P]**: можно выполнять параллельно — разные файлы, нет зависимости от незавершённой задачи
- **[Story]**: к какой user story относится задача
- Каждая задача называет точные пути файлов

## Пути

Все пути относительно корня репозитория. Клиентский код живёт в
`shared/src/commonMain/kotlin/com/singularity/todo/core/sync/`, тесты — в
`shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/`, серверные миграции — в
`infra/supabase/migrations/`, серверные регрессионные тесты — в
`infra/supabase/tests/`.

## Соответствие story ↔ слои

| Story | Приоритет | Что даёт | Чем проверяется |
|---|---|---|---|
| US1 — курсор удерживается на нечитаемом событии | P1 | новая ветка `ApplyOutcome`, остановка pull, отличимый код ошибки | `PullCursorHoldsAtUnreadableEventTest`, `ApplyOutcomeArmsTest`, `PullEventHandlerTest` |
| US2 — клиент догоняет тип, полученный позже | P1 | матрица `CATCH_UP`, snapshot с `boundaryLsn`, `Superseded` при сверке ленты | `SyncContractIsTheSourceOfTruthTest`, `ProfileSnapshotBoundaryTest`, `ProfileRecoveryAfterLegacyUpgradeTest` |
| US3 — запись и snapshot одного аккаунта одновременно | P1 | advisory-lock на аккаунт в обоих RPC, корректная граница фиксации | `infra/supabase/tests/2026-12-18-sync-profile-snapshot-boundary-regression.sql` |
| US4 — старый клиент догоняет новый аккаунт | P2 | snapshot применяется раньше ленты, восстановление удалений (tombstones) | `ProfileRecoveryAfterLegacyUpgradeTest`, `PullPhaseProfileTombstoneTest` |

**Серверная часть — не отдельная история.** US3 — это серверная половина US1 и US2:
без неё граница, которую объявляет snapshot, не является границей зафиксированных
изменений. Она идёт после клиентских историй, потому что её контракт (`boundaryLsn`)
объявляет клиент.

---

## Phase 1: Setup (общая инфраструктура)

**Цель**: ветка, три записи о решении и регистрация их в дайджесте. Каркаса кода
не требуется — модуль синхронизации и его схема уже существуют.

- [X] T001 Создать ветку `3758-3760-3761` в отдельном worktree по конвенции репозитория (`git worktree add ... -b 3758-3760-3761`); base — `dev` (`a832810ff3`)
- [X] T002 [P] Написать ADR `docs/decisions/2026-12-18-the-pull-cursor-holds-at-an-event-this-build-cannot-read.md`: курсор удерживается на событии, которое эта сборка прочитать не может; почему `Skipped` для этого случая неверен и почему отвергнут «карантин» в локальной таблице
- [X] T003 [P] Написать ADR `docs/decisions/2026-12-18-the-catch-up-strategy-for-a-type-the-client-gained-late.md`: стратегия catch-up объявляется самим типом; `AlwaysReceived` против `ServerSnapshot`; матрица живёт в коде, а не в документе
- [X] T004 [P] Написать ADR `docs/decisions/2026-12-18-the-owner-lock-serializes-sync-writes-and-the-profile-snapshot.md`: `boundaryLsn` — это commit watermark, а не максимальный номер sequence; advisory-lock берут обе стороны; отвергнуты commit-ordered LSN, блокировка только в snapshot и `FOR UPDATE`
- [X] T005 Пересобрать дайджест решений: `python3 scripts/refresh-decisions-digest.py`, и убедиться, что `check_adr_status.py` и `check-adr-references.py` проходят

**Checkpoint**: три решения записаны; реализация может идти по историям.

---

## Phase 2: Foundational (блокирующие предусловия)

**Цель**: словарь протокола, который используют все истории: новый исход
`ApplyOutcome`, матрица стратегий catch-up и форма ответа snapshot. Ни одна
история не может быть реализована раньше этого этапа.

### Словарь исходов применения

- [X] T006 Добавить ветку `data class Unsupported(val reason: String)` в `sealed interface ApplyOutcome` в `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncEngine.kt` — доставлено, но эта сборка не может прочитать; курсор не двигается
- [X] T007 Переписать контракт `ApplyOutcome.Skipped` в `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncEngine.kt`: он допустим только когда отправитель повторно пришлёт изменение (например, документ, предшествующий модели серий); `Unsupported` — противоположный смысл, и путать их нельзя

### Стратегии catch-up

- [X] T008 Добавить `enum class CatchUp { AlwaysReceived, ServerSnapshot }` в `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncContract.kt` — с объяснением в KDoc, почему стратегия объявляется типом, а не выводится по умолчанию
- [X] T009 Добавить в `SyncContract.kt` таблицу `CATCH_UP: Map<DocType, CatchUp>` (`LEGACY_CAPABILITIES` → `AlwaysReceived`, `DocType.Profile` → `ServerSnapshot`) и функцию `catchUp(docType)`; лишних типов в таблице нет, стратегии по умолчанию нет

### Форма ответа snapshot

- [X] T010 Добавить `data class ProfileSnapshot(val documents: List<JsonObject>, val boundaryLsn: Long)` в `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncProtocol.kt` — документы плюс позиция, на которой снимок сделан
- [X] T011 Изменить `suspend fun getProfileSnapshot(): List<JsonObject>` на `suspend fun getProfileSnapshot(): ProfileSnapshot` в `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncApi.kt`, оставив значение по умолчанию (`ProfileSnapshot(emptyList(), 0L)`), чтобы тестовые реализации API продолжили компилироваться
- [X] T012 Разбирать `boundaryLsn` в `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SupabaseSyncApiClient.kt`: `body.optionalLong("boundaryLsn") ?: 0L` — сервер без границы отвечает нулём, и это ничего не перекрывает (старое поведение, безопасный запасной путь)

**Checkpoint**: у протокола есть словарь; обе половины (клиентская и серверная) могут быть реализованы.

---

## Phase 3: User Story 1 — курсор удерживается на нечитаемом событии (Priority: P1) 🎯 MVP

**Цель**: событие, которое эта сборка прочитать не может, не потребляется и не
теряется; pull останавливается на нём с отличимым кодом ошибки.

- [X] T013 [US1] В `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullEventHandler.kt` вернуть `ApplyOutcome.Unsupported` вместо `Skipped` для: версии протокола выше `SyncProtocol.CURRENT_PROTOCOL_VERSION`, отсутствующего документа (`null` и `JsonNull`), payload, не являющегося `JsonObject`, и `SerializationException` при декодировании
- [X] T014 [US1] В том же файле оставить ошибки хранилища в `ApplyOutcome.Failed` — произвольные исключения хранилища нельзя объявлять `Unsupported`, иначе временная ошибка станет «клиент не умеет»
- [X] T015 [US1] Добавить `PullStep.Unsupported(reason)` и `PullStep.Superseded` в `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt`; сопоставить `ApplyOutcome.Unsupported` → `PullStep.Unsupported` в `applyEvent()`
- [X] T016 [US1] В `pullPages()` (`shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt`) остановить обработку страницы на первом `PullStep.Unsupported`: события после него не применяются, курсор остаётся на последнем подтверждённом событии
- [X] T017 [US1] В том же месте отчитаться остановку кодом `sync.unsupported_event` (`UNSUPPORTED_EVENT_CODE`) и вызвать `phases.protocolViolation(...)`, чтобы условие было видно пользователю и не совпадало с `sync.pull_stalled` (временная ошибка конкретного события)
- [X] T018 [US1] Не проглатывать `CancellationException` в `PullPhase.kt`: отмена корутины не должна превращаться в ошибку применения и двигать курсор
- [X] T019 [US1] Проверить тесты: `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/PullCursorHoldsAtUnreadableEventTest.kt` (курсор удерживается, следующий pull отдаёт то же событие, после обновления сборки событие применяется), `ApplyOutcomeArmsTest.kt`, `PullEventHandlerTest.kt`, `SyncBootstrapperDispatchTest.kt`

**Checkpoint**: нечитаемое событие не теряется и не блокирует применение более
новых событий поверх него.

---

## Phase 4: User Story 2 — клиент догоняет тип, полученный позже (Priority: P1)

**Цель**: клиент, получивший поддержку типа документа после того, как его курсор
прошёл мимо его событий, восстанавливает актуальное состояние и не применяет
устаревшие события поверх него.

- [X] T020 [US2] В `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt` хранить границу snapshot по аккаунту (`profileSnapshotBoundaryLsn: MutableMap<String, Long>`) — граница одного аккаунта не говорит ничего о событиях другого
- [X] T021 [US2] Реализовать `isSupersededBySnapshot(event, scope)` в `PullPhase.kt`: событие перекрыто, только если `SyncContract.catchUp(event.entityType) == CatchUp.ServerSnapshot` **и** `event.serverLsn <= boundary`. События типов, которых snapshot не покрывает (например, задачи), не перекрываются никогда, как бы стары они ни были
- [X] T022 [US2] Обработать `PullStep.Superseded` в `pullPages()` (`PullPhase.kt`): событие засчитывается как применённое (изменение уже в локальном хранилище — его принёс snapshot), курсор продвигается
- [X] T023 [US2] В `reconcileProfileSnapshot()` (`PullPhase.kt`) записывать `profileSnapshotBoundaryLsn[owner]` **только после** успешного применения snapshot; неудачный или прерванный snapshot не оставляет границу, и восстановление можно повторить
- [X] T024 [US2] Применять snapshot через обычный обработчик профиля (тот же `EntityApply`, что и у feed-событий), а не отдельным путём; после применения обновлять shadow (`refreshShadow`), иначе следующая локальная правка будет считаться диффом относительно состояния, которого на сервере уже нет
- [X] T025 [US2] Восстанавливать удаления: tombstone из snapshot приводит к удалению документа через тот же handler, повторное применение snapshot безопасно (идемпотентно)
- [X] T026 [US2] Обновить тестовые реализации API под новую форму ответа: `shared-test-fixtures/src/main/kotlin/com/singularity/todo/test/fakes/SharedSyncServer.kt`, `desktopApp/src/jvmTest/kotlin/com/singularity/todo/test/helpers/SwitchableSyncApiClient.kt`, `shared/src/jvmTest/kotlin/com/singularity/todo/test/fakes/InterceptableSyncApiClient.kt`
- [X] T027 [US2] Проверить тесты: `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncContractIsTheSourceOfTruthTest.kt` (у каждого syncable-типа есть стратегия, лишних нет), `SyncCapabilitiesTest.kt`, `ProfileSnapshotBoundaryTest.kt` (граница по аккаунту, событие выше границы применяется, событие task не перекрывается, неудача snapshot не оставляет границу, частично применённый snapshot повторяется)

**Checkpoint**: клиент, догоняющий тип, восстанавливает его состояние, и устаревшие
события не портят восстановленное.

---

## Phase 5: User Story 3 — запись и snapshot одного аккаунта одновременно (Priority: P1)

**Цель**: граница snapshot — настоящая граница зафиксированных изменений, а не
максимальный номер sequence.

- [X] T028 [US3] Написать `infra/supabase/migrations/2026-12-18-sync-profile-snapshot.sql` — RPC `sync_profile_snapshot()`, возвращающий профильные документы аккаунта (включая tombstones)
- [X] T029 [US3] Написать `infra/supabase/migrations/2026-12-18-sync-profile-snapshot2-boundary.sql` — то же RPC, но с `boundaryLsn` в ответе; имя выбрано так, чтобы миграция применялась **после** предыдущей и заменяла её функцию, а не затиралась ею
- [X] T030 [US3] Написать `infra/supabase/migrations/2026-12-18-sync-profile-snapshot3-owner-lock.sql`: функция `public.sync_owner_lock_key(p_owner uuid)` на `pg_catalog.hashtextextended(p_owner::text, 0)`; обе RPC берут `pg_catalog.pg_advisory_xact_lock(public.sync_owner_lock_key(v_owner))` — `sync_batch_apply()` до первой записи и до присвоения LSN, `sync_profile_snapshot()` до чтения границы и документов; `sync_profile_snapshot()` объявлена `volatile` (она ждёт блокировку и после ожидания читает актуальные данные); `SECURITY DEFINER`, `search_path`, проверка `auth.uid()` и `GRANT`/`REVOKE` сохранены; helper-функция не открыта клиентам
- [X] T031 [US3] Написать `infra/supabase/tests/2026-12-18-sync-profile-snapshot-boundary-regression.sql`: сценарии на настоящем PostgreSQL с независимыми соединениями и транзакциями — snapshot, ожидающий незавершённую запись; вторая запись того же аккаунта, ожидающая lock; наличие первой записи в snapshot после commit; порядок LSN; независимость двух аккаунтов; освобождение блокировки после завершения транзакции; tombstone в snapshot; фильтрация по capabilities ничего не удаляет; повторное чтение snapshot согласовано. Ожидание проверяется состоянием сервера (`pg_stat_activity` и `pg_locks` под ключом, который вычисляет сам сервер), а не фиксированной задержкой
- [X] T032 [US3] Написать `infra/supabase/tests/2026-12-18-sync-cursor-hold-replay-regression.sql`: сервер отдаёт событие, которое клиент прочитать не может (фильтр по версии протокола на сервере отсутствует), и отказ клиента ничего не потребляет — строка остаётся в `sync_events`, следующий pull с удержанного курсора получает то же событие снова
- [X] T033 [US3] Применить миграции к локальному Supabase/PostgreSQL и прогнать оба регрессионных файла с `ON_ERROR_STOP=1`; сверить fingerprint трёх функций (`sync_owner_lock_key`, `sync_batch_apply`, `sync_profile_snapshot`) с записями в миграции. Проверку отпечатков теперь выполняет `CleanInstallTest` (`./gw :integration-tests:test`)

**Checkpoint**: граница — это commit watermark; потерянных изменений между snapshot
и лентой больше нет.

---

## Phase 6: User Story 4 — старый клиент догоняет новый аккаунт (Priority: P2)

**Цель**: аккаунт, чьи данные клиент видел не полностью, восстанавливается целиком
и остаётся восстановимым при повторе.

- [X] T034 [US4] Выполнять snapshot **до** обработки ленты (`reconcileProfileSnapshot()` вызывается первым в `PullPhase.pullPages()`), чтобы остановка ленты на нечитаемом событии не оставляла аккаунт без профилей
- [X] T035 [US4] Проверить сквозной сценарий в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/ProfileRecoveryAfterLegacyUpgradeTest.kt`: клиент, ранее не знавший тип, получает его состояние, включая удалённые документы
- [X] T036 [US4] Проверить, что частично применённый snapshot безопасно применяется повторно, а неудачный snapshot не фиксирует границу (`ProfileSnapshotBoundaryTest.kt`)

**Checkpoint**: восстановление аккаунта безопасно и повторяемо.

---

## Phase 7: Проверка и документация

**Цель**: доказать, что поведение соответствует спецификации, и оставить описание
протокола там, где его найдёт следующий разработчик.

- [X] T037 Прогнать клиентские гейты: `./gw :shared:jvmTest`, `./gw :shared:detekt`, `./gw :desktopApp:detekt`, `easement check`
- [X] T038 Прогнать серверные проверки: оба регрессионных SQL-файла на локальном PostgreSQL с `ON_ERROR_STOP=1`, `docs/sync-server-integration-test.sql`; проверку применения миграций теперь выполняет `./gw :integration-tests:test`
- [X] T039 [P] Обновить `docs/architecture/sync.md` (описание актуального поведения) и `docs/architecture/local-stack.md` (как поднять стек и применить миграции этого репозитория)
- [X] T040 [P] Обновить `knowledge/architecture/sync.md` — концепт следит за исходниками, поэтому изменение `SyncEngine.kt` делает его устаревшим; пере-штамповать штатной командой репозитория
- [X] T041 Обновить `config/docs/adr-refs-baseline.txt`: имена новых миграций и SQL-тестов похожи на датированные slug-ы ADR и иначе считаются висячими ссылками
- [X] T042 Написать `specs/017-sync-recovery-and-consistent-snapshots/spec.md` — единая спецификация протокола (входные данные: PR #3772, issues #3760/#3761/#3772, реализация и три ADR)
- [X] T043 [P] Свести три ADR в краткие записи о решении со ссылкой на спецификацию как на источник истины, и указать спецификацию в `docs/architecture/sync.md`

**Checkpoint**: протокол описан в одном месте, поведение доказано тестами.

---

## Итог

| | |
|---|---|
| Историй | 4 (US1, US2, US3, US4) |
| Задач | 43 |
| MVP | Phase 1 – Phase 3 (US1) — курсор не теряет нечитаемое событие |
| Порядок | Phase 2 (словарь) → US1 → US2 → US3 (сервер) → US4 → проверка |

Зависимости между этапами: Phase 2 нужен всем историям; US3 объявляет контракт,
который использует US2, поэтому серверная часть идёт после клиентской. US1, US2 и
US4 независимы друг от друга по файлам и могут идти параллельно.
