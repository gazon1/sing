---

description: "Task list for the reliable-sync specification: make the documented guarantees provable"
---

# Tasks: Надёжная синхронизация календаря — доведение гарантий до доказанных

**Input**: Design documents from `/specs/017-reliable-calendar-sync/`

**Prerequisites**: plan.md, spec.md, research.md

**Tests**: тестовые задачи включены — спецификация требует, чтобы каждая гарантия была доказана наблюдаемым поведением, а не наличием строки в коде.

**Organization**: задачи сгруппированы по пользовательским историям; каждая история — независимо проверяемый кусок работы.

**Что эта работа НЕ делает**: она не выбирает архитектуру для #3713 и не меняет production-код по своему усмотрению. Там, где задача требует изменения поведения, она сначала требует решения (ADR), и только потом — реализации.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: можно выполнять параллельно (разные файлы, нет зависимостей)
- **[Story]**: к какой пользовательской истории относится задача (US1…US5)
- В описании — точный путь файла

---

## Phase 1: Setup (общая обвязка документа)

**Purpose**: сделать спецификацию точкой входа, чтобы её нашли без чтения кода.

- [x] T001 [P] Добавить в `docs/architecture/sync.md` (раздел «Overview») указатель на `specs/017-reliable-calendar-sync/spec.md` одной строкой: документ объясняет гарантии синхронизации словами, источник истины о состоянии — сам этот файл.
- [x] T002 Проверить, что все ссылки из `specs/017-reliable-calendar-sync/spec.md` и `specs/017-reliable-calendar-sync/research.md` разрешаются (ADR в `docs/decisions/`, capability-спеки в `openspec/specs/`, файлы кода и тестов), и починить битые; проверить командой `LINT_BASE=origin/dev just mdcheck-changed`.
- [x] T003 [P] Добавить в проверенную концепцию `knowledge/architecture/sync.md` ссылку на спецификацию и пере-стамповать её штатным инструментом: `stamp sync --verified`.

---

## Phase 2: Foundational (блокирующие предусловия)

**Purpose**: общий инструментарий, без которого доказательства разных историй не сравнимы.

**⚠️ CRITICAL**: без этой фазы истории US1 и US4 нельзя проверять честно.

- [x] T004 Создать `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncReliabilitySeed.kt`: посев на настоящей базе (`DatabaseTestFixture.onDisk()`) двух владельцев и трёх профилей — именованного живого, именованного удалённого и профиля по умолчанию; только данные, без проверок.
- [x] T005 Создать `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncReliabilityFixture.kt`: обёртка над базой, умеющая «перезапустить процесс» (`DatabaseTestFixture.reopen`) и открыть второй независимый экземпляр базы (`DatabaseTestFixture.anotherInstance`) — инструмент для истории о перезапуске и для гонки удаления с разбором.

**Checkpoint**: посев и обёртка готовы; истории можно доказывать на настоящей базе.

---

## Phase 3: User Story 1 — Моё изменение доживает до сервера (Priority: P1) 🎯 MVP

**Goal**: доказать, что пользовательское изменение переживает сетевую ошибку, перезапуск и исчерпание попыток.

**Independent Test**: изменить документ при недоступной сети, перезапустить процесс, отправить — и убедиться, что изменение ушло; затем исчерпать бюджет попыток и убедиться, что патч оказался на стеллаже, а не исчез.

### Tests for User Story 1

- [x] T006 [P] [US1] Тест «очередь отправки переживает перезапуск процесса» в новом файле `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncOutboxRestartTest.kt`: на базе с диском (`DatabaseTestFixture.onDisk()`) изменить документ, закрыть и переоткрыть базу (`reopen`), выполнить push — патч ушёл, очередь пуста.
- [x] T007 [P] [US1] Тест «исчерпание бюджета попыток переносит патч на стеллаж вместе с владельцем и профилем» в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncOutboxExhaustionTest.kt`: сначала проверить, нет ли такого покрытия в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/PushPhaseTest.kt` и `OutboxServiceTest.kt`, и не дублировать его.
- [x] T008 [US1] Тест «отменённый push освобождает занятую строку очереди» в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/PushPhaseTest.kt`: строка не остаётся занятой после отмены, и отмена не превращается в «успешную отправку».

### Documentation for User Story 1

- [x] T009 [US1] Обновить `specs/017-reliable-calendar-sync/research.md`: перенести доказательства истории 1 из раздела «Подтверждено кодом и тестами» с указанием новых тестов.

**Checkpoint**: история 1 доказана на настоящей базе.

---

## Phase 4: User Story 2 — Я не теряю чужое изменение (Priority: P1)

**Goal**: доказать, что непрочитанное событие остаётся записанным, а его повторная доставка не создаёт второй записи.

**Independent Test**: отправить на сервер событие с нечитаемым payload, разобрать ленту на настоящей базе и проверить стеллаж, cursor и повторную доставку.

### Tests for User Story 2

- [x] T010 [P] [US2] Проверить существующее покрытие в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullDeadLetterTest.kt` («a payload that is not a document is shelved…», «a second delivery counts one more delivery…», «an account-scoped event is shelved…») и дополнить недостающее: чужое событие не должно увеличивать счётчик доставок чужой записи (`bumpInboundDelivery` идёт по ключу `pull:<owner>:…`).
- [x] T011 [P] [US2] Проверить, что повторная доставка входящего события не трогает счётчик попыток исходящего патча, в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncDeadLetterDaoStatementsTest.kt` (покрытие уже есть — «the delivery counter does not move an outbound patch»; задача — сверить и не дублировать).

### Measurement for User Story 2

- [x] T012 [US2] Измерить стоимость записи на стеллаж: для пула из 200 непрочитанных событий посчитать число SQL-запросов и время записи; результат — таблица в `specs/017-reliable-calendar-sync/research.md` (раздел «Задумано, но не доказано» → «Стоимость записи на стеллаж»).
- [x] T013 [US2] По результатам T012 записать в `specs/017-reliable-calendar-sync/spec.md` (раздел 10) вывод: оптимизировать ли дальше, и если да — то отдельной задачей, а не в этом PR.

**Checkpoint**: история 2 доказана, а её стоимость измерена.

---

## Phase 5: User Story 3 — Ошибка не выглядит как успех (Priority: P1)

**Goal**: доказать, что отмена, обычный сбой и фатальная ошибка среды различаются.

**Independent Test**: отменить разбор, устроить сетевой сбой, бросить фатальную ошибку — и сравнить результаты.

### Tests for User Story 3

- [x] T014 [P] [US3] Проверить покрытие фатальных ошибок на пути снимка профиля в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullTest.kt`: `OutOfMemoryError` из `getProfileSnapshot()` и из обработчика снимка не превращаются в `AppError`; при отсутствии — дописать.
- [x] T015 [P] [US3] Проверить покрытие отмены на полке в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullDeadLetterTest.kt` («a cancelled pull is not swallowed by the shelf») и отмены в push в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/PushPhaseTest.kt`; недостающее — дописать.
- [x] T016 [US3] Проверить, что ни один production-путь не ловит `Throwable` шире `Exception` в конвейере синхронизации: `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PushPhase.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncCoordinator.kt`; результат — вывод в `specs/017-reliable-calendar-sync/research.md`.

**Checkpoint**: история 3 доказана.

### Решение: время жизни окончательно отклонённого изменения

- [x] T048 [US3] Продуктовое решение о времени жизни изменения, которое сервер отверг окончательно (`SyncProtocol.TERMINAL_ERRORS`): изменение сохраняется на стеллаже третьим видом (`reject:`) с payload, владельцем, профилем и причиной, в очередь не возвращается, остаётся видимым (признак на документе, статус «сервер не принял изменение») до новой правки того же документа, принятой сервером. Решение — `docs/decisions/2026-12-21-a-terminally-rejected-change-is-kept-and-never-resent.md`; требование — `REQ-OS-038` в change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`.
- [x] T049 [US3] Тест на настоящей базе: окончательно отклонённое изменение сохраняется со своим владельцем, профилем, payload и причиной; не отправляется снова и не возвращается в очередь; остаётся видимым и переживает перезапуск; новая правка того же документа, принятая сервером, отказ снимает — `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncTerminalRejectionTest.kt`.
- [x] T050 [US3] Те же гарантии на второй проволоке: транспорт из #3782 (`ProtobufSyncApiClient` и настоящий контракт, подменён только сервер за проволокой) — окончательный отказ кладётся на стеллаж со своей причиной и больше не предлагается серверу, а событие неизвестного типа держит cursor перед собой и обрывает pull кодом `sync.unsupported_event` — `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncBinaryWirePushTest.kt`, `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncBinaryWirePullTest.kt`.

---

## Phase 6: User Story 4 — Удалённый профиль не получает новых записей (Priority: P2)

**Goal**: доказать границу защиты при удалении профиля и подготовить решение по #3713.

**Independent Test**: удалить профиль в двух порядках — до записи разбора и после неё — и проверить стеллаж, тень, cursor, отметку об успехе и запись пользовательского документа.

### Tests for User Story 4

- [x] T017 [P] [US4] Тест «событие времени не применяется в удалённый профиль» в новом файле `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncPullDeletedProfileApplyTest.kt`: разбор применяет документ времени в профиль, удалённый посреди разбора; путь `shared/src/commonMain/kotlin/com/singularity/todo/feature/timetracking/data/TimeTrackingRepositoryImpl.kt` (метод `upsert`) намеренно не спрашивает текущего пользователя, поэтому живость профиля не проверяется — тест должен это показать.
- [x] T018 [US4] Проверить оба порядка «запись или удаление» на настоящей базе в `shared/src/jvmTest/kotlin/com/singularity/todo/feature/profile/ProfileDeleteSyncStateTest.kt` и дополнить проверкой записи пользовательского документа (не только служебных строк).

### Decision material for User Story 4

- [x] T019 [US4] Собрать перечень всех путей записи, которые применяет разбор ленты, и отметить для каждого, проверяет ли он живость профиля: `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncDocumentWriter.kt` (список типов) и репозитории, которые он вызывает; результат — таблица в `specs/017-reliable-calendar-sync/research.md` со ссылкой на ADR `docs/decisions/2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone.md`.
- [x] T020 [US4] Подготовить материал решения по #3713 **без реализации**: три варианта (сериализация удаления и разбора для одного владельца, «поколение» профиля, проверяемое при фиксации, транзакционная проверка актуальности профиля при записи документа), их цена и критерии выбора; результат — раздел в `specs/017-reliable-calendar-sync/research.md` и обновление issue #3713.
- [x] T021 [US4] В том же решении (не отдельным) определить судьбу остаточных служебных строк удалённого профиля и уходящего аккаунта: cursor (`sync_state`), тень (`sync_shadow`), стеллаж (`sync_dead_letter`); сейчас они инертны, но остаются в базе.
- [x] T022 [US4] Оформить принятое решение отдельной правкой: ADR в `docs/decisions/` и, при изменении поведения, отдельная спецификация — эта спецификация не меняет production-код.

**Checkpoint**: граница защиты доказана, решение по #3713 подготовлено и принято отдельно.

---

## Phase 7: User Story 5 — Один цикл за раз (Priority: P2)

**Goal**: доказать, что одновременных циклов синхронизации не бывает.

**Independent Test**: несколько одновременных запросов синхронизации при работающем цикле.

### Tests for User Story 5

- [x] T023 [P] [US5] Проверить, что ни один production entry point не обходит координатор, в `shared/src/jvmTest/kotlin/com/singularity/todo/arch/SyncSingleFlightEntryPointTest.kt`; если покрытие неполно — дополнить.
- [x] T024 [US5] Проверить, что `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncCoordinatorCoalescingTest.kt` проверяет настоящий координатор, а не его копию, и что `SyncRepositoryImpl.syncOnce()` ведёт через `SyncCoordinator.request()`; результат — вывод в `specs/017-reliable-calendar-sync/research.md`.

**Checkpoint**: история 5 доказана.

---

## Phase 8: Найденные баги — план фиксов

**Goal**: дефекты, найденные при разборе, — с планом фикса, тестом, который падает до фикса, и явной границей «здесь или в отдельном change».

| Баг | Что не так | Где чинится |
|---|---|---|
| B1 | cursor и настройки стёртого аккаунта остаются в базе | здесь: T033–T035 |
| B2 | заявка локального аккаунта оставляет cursor прежнего владельца | здесь: T036–T037 |
| B3 | запись документа в удалённый профиль не защищена | здесь: T038–T040 |
| B4 | цикл сообщает об успехе, хотя изменение не ушло | change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/` (REQ-OS-033) |
| B5 | стеллаж невидим пользователю, запись не возвращается | тот же change (REQ-OS-032, REQ-OS-034) |
| B6 | остаточные служебные строки удалённого профиля | #3713: T020–T022 |

### B1 — cursor стёртого аккаунта остаётся в базе (Major)

Факт: стирание аккаунта забирает у владельца очередь, стеллаж (оба вида) и тени, но **не** `sync_state` — у DAO есть только `clearAll()` без владельца, а production-вызывающей стороны у него нет (`core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncStateEntity.kt`). Последствие: стёртый аккаунт, подключённый заново на этом же устройстве, продолжит разбор со старого cursor — события, случившиеся в его отсутствие, будут пропущены молча.

- [x] T033 [P] [US4] Падающий тест в `shared/src/jvmTest/kotlin/com/singularity/todo/feature/auth/OwnerScopedEraserTest.kt`: после стирания у владельца не остаётся ни одной строки `sync_state` (сегодня остаются). Тест обязан падать до фикса.
- [x] T034 [US4] Фикс: `SyncStateDao` получает удаление по владельцу (`DELETE … WHERE owner_id = :ownerId`), `OwnerScopedEraser` вызывает его в той же операции стирания, рядом с очередью и стеллажом; глобальный `clearAll()` остаётся там, где был.
- [x] T035 [P] [US4] Проверка на настоящей базе: подключённый заново аккаунт начинает разбор с нуля, а не со старого cursor — `shared/src/jvmTest/kotlin/com/singularity/todo/feature/auth/OwnerScopedEraserTest.kt` и `shared/src/jvmTest/kotlin/com/singularity/todo/core/database/SyncStateMigrationTest.kt`.

### B2 — cursor прежнего владельца остаётся при заявке локального аккаунта (Major)

Факт: `OwnerScopedReassigner.reassign` переносит документы, очередь, стеллаж и тени, но **не** `sync_state` (`core-database/src/commonMain/kotlin/com/singularity/todo/core/database/OwnerReassignDao.kt`). Последствие: новый владелец начинает разбор с нуля (полная перечитка истории), а прежний владелец сохраняет cursor, которому уже не принадлежит.

- [x] T036 [P] [US4] Падающий тест в `shared/src/jvmTest/kotlin/com/singularity/todo/feature/auth/LocalAccountClaimerTest.kt`: после заявки локального аккаунта у прежнего владельца не остаётся строк `sync_state`.
- [x] T037 [US4] Решение, что делать с cursor при заявке: перенести его новому владельцу (как очередь) или сбрасывать. Это разные обещания пользователю — «продолжить с места» и «начать заново», — поэтому выбор оформляется ADR (`docs/decisions/`), а не остаётся в коде.

### B3 — запись документа в удалённый профиль не защищена (Major)

Факт: путь применения документов времени намеренно не читает текущего пользователя, поэтому живость профиля не проверяется; ADR `2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone` перечисляет непокрытые пути в #3626. Последствие: разбор может записать документ в профиль, удалённый посреди разбора.

- [x] T038 [US4] Падающий тест в новом файле `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncPullDeletedProfileApplyTest.kt` (заводится в T017): разбор применяет документ времени в профиль, удалённый посреди разбора, — запись обязана быть отклонена (сегодня проходит).
- [x] T039 [US4] Фикс: путь записи проходит через тот же guard (`assertCanWrite` → `assertScopeAlive`) внутри своей транзакции; остальные пути из перечня #3626 закрываются либо каждый, либо явной записью в ADR с причиной.
- [x] T040 [P] [US4] Проверка, что незакрытых путей не осталось: сканирование production-путей записи синхронизации — `shared/src/jvmTest/kotlin/com/singularity/todo/arch/ScopedWriteQueryIsolationTest.kt` или новый тест рядом.

### B4–B6 — уже запланировано в другом месте

- [x] T041 [P] [US1] Не дублировать: связать B4 (цикл рапортует об успехе при застрявшем изменении) с change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`, требование REQ-OS-033; фикс возврата — REQ-OS-034.
- [x] T042 [P] [US2] Связать B5 (стеллаж невидим, запись не возвращается) с тем же change: REQ-OS-032 и REQ-OS-034.
- [x] T043 [P] [US4] Связать B6 (остаточные служебные строки удалённого профиля) с #3713 и задачами T020–T022.

**Checkpoint**: у каждого бага есть падающий тест, фикс и место, где он чинится; дублей между этой фазой и change нет.

---

## Phase 9: Видимость состояния синхронизации для пользователя

**Goal**: пользователь должен отличать «подожди» от «это не уйдёт никогда». Сегодня он не может: экран синхронизации показывает только статус цикла и текст последней ошибки, а цикл с исчерпанными попытками возвращает **успех** — приложение выглядит здоровым, хотя изменение лежит на стеллаже и больше не уйдёт.

**Решение принято** (ADR `docs/decisions/2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself.md`): признак «ожидает отправки» на самом элементе списка; «нет сети» и «сервер не принял моё изменение» — разные состояния; запись стеллажа возвращается в очередь автоматически, без кнопки. Реализация ведётся отдельным change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`; здесь — факты и основание.

**Independent Test**: положить изменение на стеллаж (исчерпать попытки), открыть «Настройки → Синхронизация» и ответить на вопрос «что сейчас с моим изменением?» — сегодня ответ недоступен.

### Facts first (no behaviour change)

- [x] T029 [P] [US1] Собрать факт о том, что видит пользователь: экран `shared/src/commonMain/kotlin/com/singularity/todo/feature/sync/presentation/SyncSettingsScreen.kt` (строка статуса и текст ошибки), `SyncState` (`SyncViewModel.kt`), `SyncEngineStatus` (`SyncEngine.kt`); что именно показывается, чего нет и где в базе лежат застрявшие записи (`SyncDeadLetterDao.watch()`/`getAll()` — потребителей в production-коде нет). Результат — таблица в `specs/017-reliable-calendar-sync/research.md`.
- [x] T030 [P] [US1] Закрепить текущее поведение явным тестом в новом файле `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncShelfVisibilityTest.kt`: цикл, в котором патч исчерпал попытки, возвращает успех и статус «Ожидает», а запись лежит на стеллаже и пользователю ничего не сообщает. Тест зафиксировал исходное поведение; принятый [change о пользовательской видимости](../../openspec/changes/2026-12-18-the-user-sees-what-is-stuck/proposal.md) заменяет его контрактом REQ-OS-033.

### Decision material (решение принято, реализация — в отдельном change)

- [x] T031 [US1] Решение о том, как пользователь узнаёт о застревании: выбрано (б) признак «ожидает отправки» на самом элементе списка, без экрана стеллажа и без кнопки; запись стеллажа возвращается в очередь автоматически; «нет сети» и «сервер не принял моё изменение» — разные состояния. Зафиксировано в ADR `2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself` и в разделе 10 `specs/017-reliable-calendar-sync/spec.md`.
- [x] T032 [US1] Решение оформлено отдельными артефактами: ADR `docs/decisions/2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself.md` и change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/` (proposal, design, дельта спецификации `offline-sync`, задачи). Реализация — в change, здесь только документы.

**Checkpoint**: пользовательская часть разобрана и зафиксирована; решение принято отдельно от этой спецификации.

---

## Phase 10: Polish & Cross-Cutting Concerns

**Purpose**: привести документы и гейты в состояние, соответствующее доказанному.

- [x] T025 [P] Обновить `specs/017-reliable-calendar-sync/spec.md`: перевести формулировки разделов 9 и 10 по результатам задач (что подтверждено, что осталось недоказанным, что изменилось в границах защиты).
- [x] T026 [P] Прогнать гейты: `just lint-changed`, `LINT_BASE=origin/dev just mdcheck-changed`, `easement check`, `./gw :shared:jvmTest --tests com.singularity.todo.core.sync.SyncEnginePullDeadLetterTest --tests com.singularity.todo.core.sync.SyncProfileLivenessGuardTest --tests com.singularity.todo.core.sync.SyncDeadLetterDaoStatementsTest`.
- [x] T027 [P] Обновить issue #3713 и, если появились новые, завести их на открытые вопросы из `specs/017-reliable-calendar-sync/spec.md` (раздел 10) со ссылкой на спецификацию.
- [x] T028 Собрать коммит (один коммит — одна мысль; задачи, меняющие production-код, — отдельными коммитами) и открыть PR на `dev`.

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: без зависимостей, можно начинать сразу.
- **Foundational (Phase 2)**: зависит от Setup; блокирует US1 и US4.
- **User Stories (Phase 3–7)**: зависят от Foundational; US2, US3 и US5 могут идти параллельно с US1.
- **Найденные баги (Phase 8)**: после Phase 1; B1–B3 чинятся независимо друг от друга, B4–B6 — только связывание с уже существующими артефактами.
- **Видимость (Phase 9)**: после Phase 1; не зависит от других историй, решение уже принято (ADR `2026-12-18`).
- **Polish (Phase 10)**: зависит от завершения нужных историй.

### User Story Dependencies

- **US1 (P1)**: после Phase 2. Не зависит от других историй.
- **US2 (P1)**: после Phase 1. Не зависит от других историй.
- **US3 (P1)**: после Phase 1. Не зависит от других историй.
- **US4 (P2)**: после Phase 2. T020–T022 — одно решение, задачи выполняются подряд.
- **US5 (P2)**: после Phase 1. Не зависит от других историй.

### Within Each User Story

- Тест пишется первым и должен падать до того, как задача считается выполненной.
- Задача закрывается, только когда её сценарий проходит по production-пути (конституция, принцип IX).
- Коммит после каждой задачи или логической группы.

### Parallel Opportunities

- T001, T003, T004 — параллельно.
- T006, T007 — параллельно (разные файлы).
- T010, T011 — параллельно (разные файлы).
- T014, T015 — параллельно (разные файлы).
- T017, T018 — параллельно (разные файлы).
- T023 — параллельно с US1.
- T029, T030 — параллельно (разные файлы).
- T033, T036, T038 — параллельно (три независимых бага: стирание аккаунта, заявка локального аккаунта, запись в удалённый профиль).
- T034, T039, T037 — фиксы к ним; T037 ждёт решения владельца (ADR), T034 и T039 — независимы.
- T035, T040 — проверки на настоящей базе; параллельно друг другу, но после своих фиксов.
- T041, T042, T043 — только связывание с уже существующими артефактами, дублей не создают.

---

## Parallel Example: User Story 2

```bash
Task: "Тест «чужое событие не увеличивает счётчик доставок чужой записи» в shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullDeadLetterTest.kt"
Task: "Проверка «счётчик доставок не трогает счётчик попыток исходящего патча» в shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncDeadLetterDaoStatementsTest.kt"
```

---

## Implementation Strategy

### MVP First (User Story 1 Only)

1. Phase 1 — Setup.
2. Phase 2 — Foundational.
3. Phase 3 — User Story 1.
4. **СТОП и проверка**: история 1 проверяется отдельно.

### Incremental Delivery

1. Setup + Foundational → инструментарий готов.
2. US1 → проверка → коммит.
3. US2, US3, US5 → проверка → коммиты (идут параллельно).
4. US4 → проверка → коммиты; T020–T022 дают отдельное решение и отдельную ADR.
5. Найденные баги (T033–T043) → у каждого есть падающий тест и фикс; B4–B6 связаны с существующими артефактами.
6. Видимость (T029–T032) → факты собраны, решение принято отдельно.
7. Polish → документы приведены в соответствие с доказанным.

### Порядок, который стоит соблюсти

Сначала US1, US2, US3 и US5 — они доказывают уже работающие механизмы и стоят недорого. US4 — единственная история, которая может закончиться изменением архитектуры; она идёт последней, и её решение оформляется отдельно от этой спецификации.

---

## Notes

- [P] — разные файлы, нет зависимостей между задачами.
- [Story] — метка связи с историей из `spec.md`.
- Задача закрывается, только когда её сценарий проходит по production-пути, а не через тестовую заглушку (конституция, принцип IX).
- Задачи T014–T022 могут потребовать изменения production-кода; такое изменение оформляется отдельным решением с ADR и отдельной спецификацией — здесь только подготовка и доказательство.
- Измерение (T012) идёт до оптимизации: без чисел оптимизация вслепую.

## Согласование cursor с dev (#3793)

- [x] T044 Проверить HEAD, merge-base и решения dev, воспроизвести три регрессии cursor на реальной Room до исправления.
- [x] T045 Выделить исходы Corrupt и Unsupported, сохранить остановку pull и диагностику при повторной доставке, проверить восстановление и изоляцию.
- [x] T046 Согласовать FR-006/SC-002, ADR и capability-спеку с #3793.
- [x] T047 Выполнить целевые JVM/Room, компиляцию, archTest, lint, mdcheck, easement, полный check.sh, gate script tests и проверку OpenSpec.
