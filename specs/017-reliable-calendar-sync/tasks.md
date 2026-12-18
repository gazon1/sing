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

- [ ] T001 [P] Добавить в `docs/architecture/sync.md` (раздел «Overview») указатель на `specs/017-reliable-calendar-sync/spec.md` одной строкой: документ объясняет гарантии синхронизации словами, источник истины о состоянии — сам этот файл.
- [ ] T002 Проверить, что все ссылки из `specs/017-reliable-calendar-sync/spec.md` и `specs/017-reliable-calendar-sync/research.md` разрешаются (ADR в `docs/decisions/`, capability-спеки в `openspec/specs/`, файлы кода и тестов), и починить битые; проверить командой `LINT_BASE=origin/dev just mdcheck-changed`.
- [ ] T003 [P] Добавить в проверенную концепцию `knowledge/architecture/sync.md` ссылку на спецификацию и пере-стамповать её штатным инструментом: `stamp sync --verified`.

---

## Phase 2: Foundational (блокирующие предусловия)

**Purpose**: общий инструментарий, без которого доказательства разных историй не сравнимы.

**⚠️ CRITICAL**: без этой фазы истории US1 и US4 нельзя проверять честно.

- [ ] T004 Создать `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncReliabilitySeed.kt`: посев на настоящей базе (`DatabaseTestFixture.onDisk()`) двух владельцев и трёх профилей — именованного живого, именованного удалённого и профиля по умолчанию; только данные, без проверок.
- [ ] T005 Создать `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncReliabilityFixture.kt`: обёртка над базой, умеющая «перезапустить процесс» (`DatabaseTestFixture.reopen`) и открыть второй независимый экземпляр базы (`DatabaseTestFixture.anotherInstance`) — инструмент для истории о перезапуске и для гонки удаления с разбором.

**Checkpoint**: посев и обёртка готовы; истории можно доказывать на настоящей базе.

---

## Phase 3: User Story 1 — Моё изменение доживает до сервера (Priority: P1) 🎯 MVP

**Goal**: доказать, что пользовательское изменение переживает сетевую ошибку, перезапуск и исчерпание попыток.

**Independent Test**: изменить документ при недоступной сети, перезапустить процесс, отправить — и убедиться, что изменение ушло; затем исчерпать бюджет попыток и убедиться, что патч оказался на стеллаже, а не исчез.

### Tests for User Story 1

- [ ] T006 [P] [US1] Тест «очередь отправки переживает перезапуск процесса» в новом файле `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncOutboxRestartTest.kt`: на базе с диском (`DatabaseTestFixture.onDisk()`) изменить документ, закрыть и переоткрыть базу (`reopen`), выполнить push — патч ушёл, очередь пуста.
- [ ] T007 [P] [US1] Тест «исчерпание бюджета попыток переносит патч на стеллаж вместе с владельцем и профилем» в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncOutboxExhaustionTest.kt`: сначала проверить, нет ли такого покрытия в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/PushPhaseTest.kt` и `OutboxServiceTest.kt`, и не дублировать его.
- [ ] T008 [US1] Тест «отменённый push освобождает занятую строку очереди» в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/PushPhaseTest.kt`: строка не остаётся занятой после отмены, и отмена не превращается в «успешную отправку».

### Documentation for User Story 1

- [ ] T009 [US1] Обновить `specs/017-reliable-calendar-sync/research.md`: перенести доказательства истории 1 из раздела «Подтверждено кодом и тестами» с указанием новых тестов.

**Checkpoint**: история 1 доказана на настоящей базе.

---

## Phase 4: User Story 2 — Я не теряю чужое изменение (Priority: P1)

**Goal**: доказать, что непрочитанное событие остаётся записанным, а его повторная доставка не создаёт второй записи.

**Independent Test**: отправить на сервер событие с нечитаемым payload, разобрать ленту на настоящей базе и проверить стеллаж, cursor и повторную доставку.

### Tests for User Story 2

- [ ] T010 [P] [US2] Проверить существующее покрытие в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullDeadLetterTest.kt` («a payload that is not a document is shelved…», «a second delivery counts one more delivery…», «an account-scoped event is shelved…») и дополнить недостающее: чужое событие не должно увеличивать счётчик доставок чужой записи (`bumpInboundDelivery` идёт по ключу `pull:<owner>:…`).
- [ ] T011 [P] [US2] Проверить, что повторная доставка входящего события не трогает счётчик попыток исходящего патча, в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncDeadLetterDaoStatementsTest.kt` (покрытие уже есть — «the delivery counter does not move an outbound patch»; задача — сверить и не дублировать).

### Measurement for User Story 2

- [ ] T012 [US2] Измерить стоимость записи на стеллаж: для пула из 200 непрочитанных событий посчитать число SQL-запросов и время записи; результат — таблица в `specs/017-reliable-calendar-sync/research.md` (раздел «Задумано, но не доказано» → «Стоимость записи на стеллаж»).
- [ ] T013 [US2] По результатам T012 записать в `specs/017-reliable-calendar-sync/spec.md` (раздел 10) вывод: оптимизировать ли дальше, и если да — то отдельной задачей, а не в этом PR.

**Checkpoint**: история 2 доказана, а её стоимость измерена.

---

## Phase 5: User Story 3 — Ошибка не выглядит как успех (Priority: P1)

**Goal**: доказать, что отмена, обычный сбой и фатальная ошибка среды различаются.

**Independent Test**: отменить разбор, устроить сетевой сбой, бросить фатальную ошибку — и сравнить результаты.

### Tests for User Story 3

- [ ] T014 [P] [US3] Проверить покрытие фатальных ошибок на пути снимка профиля в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullTest.kt`: `OutOfMemoryError` из `getProfileSnapshot()` и из обработчика снимка не превращаются в `AppError`; при отсутствии — дописать.
- [ ] T015 [P] [US3] Проверить покрытие отмены на полке в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncEnginePullDeadLetterTest.kt` («a cancelled pull is not swallowed by the shelf») и отмены в push в `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/PushPhaseTest.kt`; недостающее — дописать.
- [ ] T016 [US3] Проверить, что ни один production-путь не ловит `Throwable` шире `Exception` в конвейере синхронизации: `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PullPhase.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/PushPhase.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncCoordinator.kt`; результат — вывод в `specs/017-reliable-calendar-sync/research.md`.

**Checkpoint**: история 3 доказана.

---

## Phase 6: User Story 4 — Удалённый профиль не получает новых записей (Priority: P2)

**Goal**: доказать границу защиты при удалении профиля и подготовить решение по #3713.

**Independent Test**: удалить профиль в двух порядках — до записи разбора и после неё — и проверить стеллаж, тень, cursor, отметку об успехе и запись пользовательского документа.

### Tests for User Story 4

- [ ] T017 [P] [US4] Тест «событие времени не применяется в удалённый профиль» в новом файле `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncPullDeletedProfileApplyTest.kt`: разбор применяет документ времени в профиль, удалённый посреди разбора; путь `shared/src/commonMain/kotlin/com/singularity/todo/feature/timetracking/data/TimeTrackingRepositoryImpl.kt` (метод `upsert`) намеренно не спрашивает текущего пользователя, поэтому живость профиля не проверяется — тест должен это показать.
- [ ] T018 [US4] Проверить оба порядка «запись или удаление» на настоящей базе в `shared/src/jvmTest/kotlin/com/singularity/todo/feature/profile/ProfileDeleteSyncStateTest.kt` и дополнить проверкой записи пользовательского документа (не только служебных строк).

### Decision material for User Story 4

- [ ] T019 [US4] Собрать перечень всех путей записи, которые применяет разбор ленты, и отметить для каждого, проверяет ли он живость профиля: `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncDocumentWriter.kt` (список типов) и репозитории, которые он вызывает; результат — таблица в `specs/017-reliable-calendar-sync/research.md` со ссылкой на ADR `docs/decisions/2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone.md`.
- [ ] T020 [US4] Подготовить материал решения по #3713 **без реализации**: три варианта (сериализация удаления и разбора для одного владельца, «поколение» профиля, проверяемое при фиксации, транзакционная проверка актуальности профиля при записи документа), их цена и критерии выбора; результат — раздел в `specs/017-reliable-calendar-sync/research.md` и обновление issue #3713.
- [ ] T021 [US4] В том же решении (не отдельным) определить судьбу остаточных служебных строк удалённого профиля и уходящего аккаунта: cursor (`sync_state`), тень (`sync_shadow`), стеллаж (`sync_dead_letter`); сейчас они инертны, но остаются в базе.
- [ ] T022 [US4] Оформить принятое решение отдельной правкой: ADR в `docs/decisions/` и, при изменении поведения, отдельная спецификация — эта спецификация не меняет production-код.

**Checkpoint**: граница защиты доказана, решение по #3713 подготовлено и принято отдельно.

---

## Phase 7: User Story 5 — Один цикл за раз (Priority: P2)

**Goal**: доказать, что одновременных циклов синхронизации не бывает.

**Independent Test**: несколько одновременных запросов синхронизации при работающем цикле.

### Tests for User Story 5

- [ ] T023 [P] [US5] Проверить, что ни один production entry point не обходит координатор, в `shared/src/jvmTest/kotlin/com/singularity/todo/arch/SyncSingleFlightEntryPointTest.kt`; если покрытие неполно — дополнить.
- [ ] T024 [US5] Проверить, что `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncCoordinatorCoalescingTest.kt` проверяет настоящий координатор, а не его копию, и что `SyncRepositoryImpl.syncOnce()` ведёт через `SyncCoordinator.request()`; результат — вывод в `specs/017-reliable-calendar-sync/research.md`.

**Checkpoint**: история 5 доказана.

---

## Phase 8: Видимость состояния синхронизации для пользователя

**Goal**: пользователь должен отличать «подожди» от «это не уйдёт никогда». Сегодня он не может: экран синхронизации показывает только статус цикла и текст последней ошибки, а цикл с исчерпанными попытками возвращает **успех** — приложение выглядит здоровым, хотя изменение лежит на стеллаже и больше не уйдёт.

**Решение принято** (ADR `docs/decisions/2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself.md`): признак «ожидает отправки» на самом элементе списка; «нет сети» и «сервер не принял моё изменение» — разные состояния; запись стеллажа возвращается в очередь автоматически, без кнопки. Реализация ведётся отдельным change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`; здесь — факты и основание.

**Independent Test**: положить изменение на стеллаж (исчерпать попытки), открыть «Настройки → Синхронизация» и ответить на вопрос «что сейчас с моим изменением?» — сегодня ответ недоступен.

### Facts first (no behaviour change)

- [ ] T029 [P] [US1] Собрать факт о том, что видит пользователь: экран `shared/src/commonMain/kotlin/com/singularity/todo/feature/sync/presentation/SyncSettingsScreen.kt` (строка статуса и текст ошибки), `SyncState` (`SyncViewModel.kt`), `SyncEngineStatus` (`SyncEngine.kt`); что именно показывается, чего нет и где в базе лежат застрявшие записи (`SyncDeadLetterDao.watch()`/`getAll()` — потребителей в production-коде нет). Результат — таблица в `specs/017-reliable-calendar-sync/research.md`.
- [ ] T030 [P] [US1] Закрепить текущее поведение явным тестом в новом файле `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncShelfVisibilityTest.kt`: цикл, в котором патч исчерпал попытки, возвращает успех и статус «Ожидает», а запись лежит на стеллаже и пользователю ничего не сообщает. Тест — база для осознанного изменения поведения, а не повод «улучшить» молча.

### Decision material (решение принято, реализация — в отдельном change)

- [x] T031 [US1] Решение о том, как пользователь узнаёт о застревании: выбрано (б) признак «ожидает отправки» на самом элементе списка, без экрана стеллажа и без кнопки; запись стеллажа возвращается в очередь автоматически; «нет сети» и «сервер не принял моё изменение» — разные состояния. Зафиксировано в ADR `2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself` и в разделе 10 `specs/017-reliable-calendar-sync/spec.md`.
- [x] T032 [US1] Решение оформлено отдельными артефактами: ADR `docs/decisions/2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself.md` и change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/` (proposal, design, дельта спецификации `offline-sync`, задачи). Реализация — в change, здесь только документы.

**Checkpoint**: пользовательская часть разобрана и зафиксирована; решение принято отдельно от этой спецификации.

---

## Phase 9: Polish & Cross-Cutting Concerns

**Purpose**: привести документы и гейты в состояние, соответствующее доказанному.

- [ ] T025 [P] Обновить `specs/017-reliable-calendar-sync/spec.md`: перевести формулировки разделов 9 и 10 по результатам задач (что подтверждено, что осталось недоказанным, что изменилось в границах защиты).
- [ ] T026 [P] Прогнать гейты: `just lint-changed`, `LINT_BASE=origin/dev just mdcheck-changed`, `easement check`, `./gw :shared:jvmTest --tests com.singularity.todo.core.sync.SyncEnginePullDeadLetterTest --tests com.singularity.todo.core.sync.SyncProfileLivenessGuardTest --tests com.singularity.todo.core.sync.SyncDeadLetterDaoStatementsTest`.
- [ ] T027 [P] Обновить issue #3713 и, если появились новые, завести их на открытые вопросы из `specs/017-reliable-calendar-sync/spec.md` (раздел 10) со ссылкой на спецификацию.
- [ ] T028 Собрать коммит (один коммит — одна мысль; задачи, меняющие production-код, — отдельными коммитами) и открыть PR на `dev`.

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: без зависимостей, можно начинать сразу.
- **Foundational (Phase 2)**: зависит от Setup; блокирует US1 и US4.
- **User Stories (Phase 3–7)**: зависят от Foundational; US2, US3 и US5 могут идти параллельно с US1.
- **Видимость (Phase 8)**: после Phase 1; не зависит от других историй, но решение должно принять владелец продукта.
- **Polish (Phase 9)**: зависит от завершения нужных историй.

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
5. Видимость (T029–T032) → факты собраны, решение принято отдельно.
6. Polish → документы приведены в соответствие с доказанным.

### Порядок, который стоит соблюсти

Сначала US1, US2, US3 и US5 — они доказывают уже работающие механизмы и стоят недорого. US4 — единственная история, которая может закончиться изменением архитектуры; она идёт последней, и её решение оформляется отдельно от этой спецификации.

---

## Notes

- [P] — разные файлы, нет зависимостей между задачами.
- [Story] — метка связи с историей из `spec.md`.
- Задача закрывается, только когда её сценарий проходит по production-пути, а не через тестовую заглушку (конституция, принцип IX).
- Задачи T014–T022 могут потребовать изменения production-кода; такое изменение оформляется отдельным решением с ADR и отдельной спецификацией — здесь только подготовка и доказательство.
- Измерение (T012) идёт до оптимизации: без чисел оптимизация вслепую.
