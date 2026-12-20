---

description: "Task list for the AI agent architecture specification"
---

# Tasks: AI-агент в Singularity Todo (Google ADK)

**Input**: Design documents from `/specs/017-ai-agent-architecture/`

**Prerequisites**: plan.md, spec.md, checklists/requirements.md (research.md, data-model.md,
contracts/ не создавались — см. plan.md, раздел «Что сознательно не создаётся»)

**Tests**: В этапах 1–8 тестовые задачи не создаются: feature документационная, production-код
не меняется (ограничение задания), а поведение агента уже покрыто
`shared/src/jvmTest/.../core/adk/AdkRuntimeTest.kt`. Задачи ниже — **сверка** утверждений
спецификации с кодом и оформление открытых вопросов.

Этап 9 — исключение: там решения открытых вопросов реализуются в production-коде, и на каждое
решение пишется тест.

Этап 10 — тоже исключение в своём роде: он не создаёт новую функциональность, а сверяет
архитектуру AI-интеграции с уже существующим локальным хранилищем и синхронизацией приложения.
Задачи этапа 10 сгруппированы по направлениям проверки (аудит, границы, AI-данные,
восстановление, интеграционные проверки).

**Organization**: Задачи сгруппированы по историям пользователя из spec.md: каждая история —
проверяемое утверждение спецификации, и закрытие задачи означает, что это утверждение
подтверждено кодом и оформлено в документе.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: Can run in parallel (different files, no dependencies)
- **[Story]**: Which user story this task belongs to (e.g., US1, US2, US3)
- Include exact file paths in descriptions

## Path Conventions

- Документы фичи: `specs/017-ai-agent-architecture/`
- Код, который является источником истины: `shared/src/commonMain/`, `shared/src/jvmAndroidMain/`,
  `shared/src/jvmMain/`, `shared/src/androidMain/`, `shared/src/jvmTest/`
- Решения: `docs/decisions/`

---

## Phase 1: Setup (Shared Infrastructure)

**Purpose**: Привести артефакты Spec Kit в состояние, из которого задачи читаются агентом

- [x] T001 Убедиться, что каталог фичи существует и содержит `spec.md`, `plan.md`, `checklists/requirements.md` в `specs/017-ai-agent-architecture/`
- [x] T002 [P] Проверить, что `.specify/feature.json` содержит `"feature_directory": "specs/017-ai-agent-architecture"`
- [x] T003 [P] Прогнать `bash .specify/scripts/bash/check-prerequisites.sh --json --paths-only` и убедиться, что `FEATURE_SPEC` и `TASKS` указывают на файлы этой фичи
- [x] T004 [P] Прогнать `rumdl check specs/017-ai-agent-architecture/spec.md specs/017-ai-agent-architecture/plan.md specs/017-ai-agent-architecture/tasks.md specs/017-ai-agent-architecture/checklists/requirements.md` — ноль замечаний

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: Карта фактов: каждое утверждение спецификации должно быть либо подтверждено кодом,
либо помечено как решение, требование или открытый вопрос

**⚠️ CRITICAL**: Ни одна история не может быть закрыта, пока карта фактов не собрана — иначе
закрытие истории означало бы «документ так написал», а не «документ верен».

- [x] T005 Составить карту «компонент → файл → статус» по `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/`, `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/`, `shared/src/commonMain/kotlin/com/singularity/todo/core/ai/`, `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/` и сверить её с разделом «Из чего состоит система» в `specs/017-ai-agent-architecture/spec.md`
- [x] T006 Сверить границу «ADK против приложения» с `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md` и убедиться, что ни один тип ADK не протёк в `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/`, `shared/src/commonMain/kotlin/com/singularity/todo/core/ai/` и `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/`
- [x] T007 [P] Проверить `specs/017-ai-agent-architecture/spec.md` на утверждения о несуществующих возможностях (сессия ADK между заходами, хранение данных в ADK, поддержка iOS) — перенести их в «Открытые вопросы», если они ещё не там
- [x] T008 Проверить, что каждое содержательное утверждение в `specs/017-ai-agent-architecture/spec.md` помечено статусом «Реализовано», «Решение», «Требование» или «Открытый вопрос», и что легенда статусов есть в начале документа

**Checkpoint**: Карта фактов собрана — утверждения спецификации можно проверять по историям

---

## Phase 3: User Story 1 - Агент отвечает, опираясь на инструменты (Priority: P1) 🎯 MVP

**Goal**: Спецификация верно описывает цикл «модель → инструмент → модель», каталог инструментов
и границу раундов

**Independent Test**: Раздел «Как агент использует инструменты» и сценарии US1 сверены с
`shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt`,
`.../core/adk/AdkToolBridge.kt` и `shared/src/jvmMain/kotlin/com/singularity/todo/core/di/AiToolsModule.jvm.kt`

### Documentation for User Story 1

- [x] T009 [P] [US1] Сверить описание цикла «модель → инструмент → модель» с `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt` (метод `runTurn`) и исправить формулировки в `specs/017-ai-agent-architecture/spec.md`
- [x] T010 [P] [US1] Сверить примеры инструментов в таблице раздела «Как агент использует инструменты» с каталогом в `shared/src/jvmMain/kotlin/com/singularity/todo/core/di/AiToolsModule.jvm.kt` и `shared/src/androidMain/kotlin/com/singularity/todo/core/di/AiToolsModule.android.kt` — число и названия должны совпадать
- [x] T011 [US1] Проверить, что граница раундов (4 раунда инструментов + закрывающий вызов) и её реализация (`RoundBound`, `maxSteps`, `RunConfig.maxLlmCalls`) описаны в `specs/017-ai-agent-architecture/spec.md` верно
- [x] T012 [US1] Проверить, что формулировки об ошибках инструмента («arguments did not fit», «the tool failed») соответствуют `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkToolBridge.kt`

**Checkpoint**: История US1 подтверждена кодом, расхождений в спецификации нет

---

## Phase 4: User Story 2 - Профиль модели определяет, кто отвечает (Priority: P1)

**Goal**: Спецификация верно описывает профили, провайдеров, ключи и момент их фиксации

**Independent Test**: Раздел «Как подключаются модели» сверен с
`shared/src/commonMain/kotlin/com/singularity/todo/core/llm/OpenAiConfig.kt`,
`shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkProvider.kt`,
`shared/src/commonMain/kotlin/com/singularity/todo/core/security/ProfileAwareSecureStorage.kt`
и `config/app-config/parts/Llm.pkl`

### Documentation for User Story 2

- [x] T013 [P] [US2] Сверить маршруты MiniMax и CommandCode в таблице раздела «Как подключаются модели» с `config/app-config/parts/Llm.pkl` и `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/LlmProvider.kt`
- [x] T014 [P] [US2] Сверить утверждение «ключ читается на каждый запрос» с `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkProvider.kt` и `shared/src/commonMain/kotlin/com/singularity/todo/core/security/ProfileAwareSecureStorage.kt`
- [x] T015 [US2] Проверить, что поведение при пустом ключе и резервная модель при выключенном флаге описаны верно (`shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/ModelResolver.kt`)
- [x] T016 [US2] Проверить по всему файлу `specs/017-ai-agent-architecture/spec.md`, что нигде не записано значение API-ключа — только сам факт его наличия и область его хранения

**Checkpoint**: История US2 подтверждена кодом, ключи в документе не раскрыты

---

## Phase 5: User Story 3 - Остановка и ошибки не выглядят как успех (Priority: P1)

**Goal**: Спецификация верно описывает отмену и различение видов ошибок

**Independent Test**: Раздел «Ошибки, отмена и безопасность» сверен с
`shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkFailure.kt`,
`shared/src/commonMain/kotlin/com/singularity/todo/core/llm/LlmFailure.kt`,
`shared/src/commonMain/kotlin/com/singularity/todo/core/llm/TextGenPort.kt` и
`shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatViewModel.kt`

### Documentation for User Story 3

- [x] T017 [P] [US3] Сверить таблицу видов ошибок с `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkFailure.kt` и `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/LlmFailure.kt`
- [x] T018 [P] [US3] Сверить семантику отмены (отмена пробрасывается, частичный текст сохраняется, статус «прерван», а не «ошибка») с `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatViewModel.kt` и `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt`
- [x] T019 [US3] Проверить, что правило «поток без события завершения — незавершённый заход» совпадает с контрактом в `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/TextGenPort.kt` и `.../core/llm/AgentEvent.kt`
- [x] T020 [US3] Проверить, что ограничение двух повторов на один вызов модели присутствует в `specs/017-ai-agent-architecture/spec.md` и помечено как политика транспорта ADK, наблюдаемая через `AdkRetryingModel`

**Checkpoint**: История US3 подтверждена кодом, отмена и ошибки не смешаны

---

## Phase 6: User Story 4 - Разговор помнит, что было раньше (Priority: P2)

**Goal**: Спецификация верно описывает, где хранится история общения и что помнит модель

**Independent Test**: Раздел про историю сверен с
`shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/persistence/` и
`shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatTurn.kt`

### Documentation for User Story 4

- [x] T021 [P] [US4] Сверить утверждение «история общения живёт в Room» с `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/persistence/`
- [x] T022 [US4] Проверить, что ограничения передаваемой истории (последние заходы, обрезка текста, «(showed a screen)») описаны в `specs/017-ai-agent-architecture/spec.md` верно (`shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatTurn.kt`)
- [x] T023 [US4] Проверить, что память между заходами описана как сессия ADK (FR-020), а расхождение
  про перенос истории между устройствами вынесено в раздел «Конфликты» (FR-015, FR-029)

**Checkpoint**: История US4 подтверждена кодом, источник истины по истории назван верно

---

## Phase 7: Открытые вопросы — превратить в задачи

**Purpose**: Вопрос из «Открытых вопросов» не должен остаться только строкой в документе: у него
должен быть владелец и следующий шаг

- [x] T024 Оформить каждый открытый вопрос из раздела «Открытые вопросы» **и каждый конфликт из
  раздела «Конфликты»** в `specs/017-ai-agent-architecture/spec.md` как issue трекера по
  `docs/agents/issue-tracker.md` (`gh issue create`) со ссылкой на спецификацию. Конфликт про
  историю диалога закрыт для текущего PR: история локальная, переносится резервной копией.
  Будущая межустройственная синхронизация требует отдельного решения. Вопросы зарегистрированы: [#3790](https://github.com/gazon1/sing/issues/3790)
  (чат), [#3788](https://github.com/gazon1/sing/issues/3788) (CommandCode),
  [#3792](https://github.com/gazon1/sing/issues/3792) (usage),
  [#3791](https://github.com/gazon1/sing/issues/3791) (повторы ADK),
  [#3793](https://github.com/gazon1/sing/issues/3793) (курсор),
  [#3796](https://github.com/gazon1/sing/issues/3796) (смешанный патч и allowlist).
- [x] T025 [P] Оценить вопрос о маршруте Anthropic Messages у CommandCode: если его решение меняет контракт или границу ADK — оформить ADR в `docs/decisions/`, иначе — оставить issue; ADR без необходимости не создаётся ([#3788](https://github.com/gazon1/sing/issues/3788))
- [x] T026 [P] Зафиксировать приблизительность учёта токенов как известное ограничение в issue [#3792](https://github.com/gazon1/sing/issues/3792), без ADR — это не архитектурное решение
- [x] T027 [P] Проверить статус концепта `knowledge/architecture/ai-core.md` командой `uv run --project scripts/src --group docs python scripts/documentation/check.py status ai-core`; при устаревании обновить по процедуре `stamp`
- [x] T028 [P] Добавить в `knowledge/architecture/ai-core.md` указатель на `specs/017-ai-agent-architecture/spec.md` — чтобы читатель концепта нашёл полную картину

---

## Phase 8: Polish & Cross-Cutting Concerns

**Purpose**: Проверки, которые относятся ко всей фиче

- [x] T029 [P] Прогнать `rumdl check` по всем изменённым `.md` фичи
- [x] T030 Прогнать `singularity-adr validate` — корпус решений не должен пострадать (хуки `after_tasks` и `before_implement` в `.specify/extensions.yml`)
- [x] T031 Прогнать `easement check` — 0 нарушений
- [x] T032 Прогнать `./gw :shared:jvmTest --tests '*AdkRuntimeTest*'` — поведение, описанное в спецификации, подтверждается тестом против локального Chat Completions-сервера
- [x] T033 [P] Проверить `python3 scripts/refresh-decisions-digest.py` — запускать, только если затронут ADR из `docs/decisions/`
- [x] T034 Закоммитить и запушить результат в ветку PR (ветка `3777-3778`, PR #3781); проверки CI, pre-commit и pre-push пропускаются по указанию владельца задачи

---

## Phase 9: Реализация решений по открытым вопросам

**Purpose**: Решения, принятые в ходе Clarify, — это не только строки в спецификации. Каждое
из них меняет код, и задача закрывается только когда код и документ говорят одно и то же.

**⚠️ CRITICAL**: Этот этап меняет production-код. Этапы 1–8 были документационными; здесь
реализуются принятые решения.

**Состояние этапа**: выполнен коммитами `952d8e0df98` и `1935c5e6db4` — адаптеры ADK, сессия
диалога, каталог моделей, видимые повторы и маршруты CommandCode в коде есть, тест
`AdkRuntimeTest` их закрывает.

### Каталог инструментов, права и ошибки — ADK

- [x] T035 Создать `AdkToolSet` (`shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkToolSet.kt`) — `Toolset` поверх прикладных `AppTool`: `getTools` отдаёт только то, что разрешено сейчас, `processLlmRequest` убирает объявления выключенных инструментов
- [x] T036 Создать `AdkToolErrorHandler` (`.../core/adk/AdkToolErrorHandler.kt`) — `OnToolErrorCallback`, который словами ADK отвечает модели: «arguments did not fit» и «the tool failed». Отмена, в том числе в цепочке причин ошибки или во время формирования диагностики, пробрасывается вызывающему коду.
- [x] T037 Перевести `AdkTextGen` на `toolsets` и `onToolErrorCallbacks`; убрать перехват сбоев из `AdkToolBridge`. Отмена потока событий ADK отменяет заход целиком, включая объединение событий с уведомлениями о повторах.
- [x] T038 Обновить ADR `docs/decisions/2026-12-18-the-tools-and-their-rights-are-adks.md` и раздел «Кто за что отвечает» в `specs/017-ai-agent-architecture/spec.md`

### Память диалога — сессия ADK

- [x] T039 Создать контракт `AgentSession` (`shared/src/commonMain/kotlin/com/singularity/todo/core/llm/contract/AgentSession.kt`) — имя диалога и слова истории
- [x] T040 Создать `AdkSessionService` (`.../core/adk/AdkSessionService.kt`) — `SessionService` в памяти, первое создание атомарно устанавливает историю; ключ учитывает владельца, удаление записи Room освобождает рабочую память, одноразовый заход держит временный store. Проверено в `AdkSessionServiceTest` и тесте наблюдения реальной Room `ChatConversationRepositoryImplTest`.
- [x] T041 Перевести `ChatTurn` и `ChatViewModel` на сессию: убрать блок «Conversation so far», передавать `AgentSession` в `TextGenPort.streamChat`
- [x] T042 Обновить ADR `docs/decisions/2026-12-18-the-conversation-memory-is-adks-session.md` и раздел «Память о диалоге» в `specs/017-ai-agent-architecture/spec.md`

### Список моделей и видимые повторы

- [x] T043 Создать `AdkModelCatalog` (`.../core/adk/AdkModelCatalog.kt`) — `GET {baseUrl}/models` тем же HTTP-клиентом, что и у приложения
- [x] T044 Удалить `OpenAiModelCatalog`, `ModelListClient`, `OpenAiTimeouts` и зависимость `openai-client`; перенастроить биндинги `ModelCatalogPort` в `AiToolsModule.jvm.kt` и `AiToolsModule.android.kt`
- [x] T045 Создать `AdkRetryingModel` (`.../core/adk/AdkRetryingModel.kt`) — наблюдение двух повторов ADK, без повторного вызова модели, с событием `AgentEvent.Retry`
- [x] T046 Показать повтор в чате: `AgentEvent.Retry` → состояние `ChatViewModel.State.retryNotice` → строка `retry N/2` в `ChatScreen.kt`
- [x] T047 Обновить ADR `docs/decisions/2026-12-18-the-model-catalogue-and-the-retries-live-next-to-the-runtime.md`

### Провайдеры и проверки

- [x] T048 Обновить `config/app-config/parts/Llm.pkl` и `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/LlmProvider.kt` на маршруты CommandCode (`/provider/v1`); выбранный идентификатор модели MiniMax / CommandCode доходит до транспорта и `CompletionPort` через production `SettingsModelResolver`.
- [x] T049 Дополнить `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/AdkRuntimeTest.kt`: фильтрация инструментов, слова ошибки инструмента, память сессии между двумя заходами, событие повтора, список моделей. Регрессионные проверки подтверждают отмену активного инструмента (Stop, отмена самой операции, обёрнутая отмена, timeout), отмену при обработке ошибки и ожидании следующего ответа модели, отсутствие повторного вызова инструмента и `TurnCompleted`, сохранение endpoint, модели и ключа при повторе. Проверены закрытие сокета при отмене SSE, несколько вызовов инструментов с независимыми статусами, отказ от пятого исполнения, числовые аргументы и ограничения схемы, корректность каталога и истории `CompletionPort`. Ограничения ADK 2.1.0 по `additionalProperties` и исходной точности целых сверх безопасного диапазона Double зафиксированы в ADR инструментов. Через `AdkCancellationAndroidTest` семь сценариев отмены, включая закрытие SSE-сокета, и обычная ошибка инструмента проверены на Android-варианте ADK в Robolectric (`./gw :shared:testAndroidHostTest --tests '*AdkCancellationAndroidTest'`); запуск на устройстве этим тестом не покрыт.
- [x] T050 Прогнать `./gw :shared:jvmTest`, `singularity-adr validate`, `easement check`, `rumdl check` и `python3 scripts/refresh-decisions-digest.py`
- [x] T051 Закоммитить и запушить в ветку `3777-3778` (PR #3781); проверки CI, pre-commit и pre-push пропускаются по указанию владельца задачи

---

---

## Phase 10: Room + Offline-first Sync (актуализация архитектуры)

**Purpose**: Согласовать архитектуру AI-интеграции с существующим локальным хранилищем и
синхронизацией приложения.

**⚠️ Важно про объём**: синхронизация в проекте **уже реализована** — Outbox, Shadow, HLC,
field-level patches, Push/Pull, идемпотентность, Cursor, повторы, разрешение конфликтов,
tombstones, dead-letter и снимок профиля существуют в коде. Поэтому здесь нет задач «создать
механизм синхронизации»: есть проверка, что границы стоят на месте, сверка документа с
кодом и оформление найденных расхождений.

**Story**: US5 — данные одинаковы на двух устройствах.

**Что вне scope PR #3781**: задачи, которым нужны правки production-кода или реальные
устройства, помечены «вне scope». Архитектурное требование при этом остаётся в спецификации.

### Группа A. Аудит и стабилизация

- [x] T052 [P] Сверить состав существующих механизмов синхронизации с кодом и зафиксировать
  в `specs/017-ai-agent-architecture/spec.md` таблицу «Механизм → зачем → состояние → где в
  коде». Проверка: каждая строка таблицы указывает на существующий файл.
- [x] T053 Проверить атомарность «данные + Outbox» в `core-database/.../core/database/UnitOfWork.kt`
  и в местах записи задач, заметок и проектов. Результат: список мест, где патч пишется в
  той же транзакции, что и данные, — или найденный дефект. Связь: FR-024.
- [x] T054 Проверить безопасность курсора: `PullPhase.kt` (`PullStep.Unappliable` не двигает
  курсор) и `SyncStateEntity.kt` (`last_lsn` — последний **применённый** LSN). Результат:
  подтверждение или дефект. Связь: FR-025, SC-010.
- [x] T055 Проверить идемпотентность в обе стороны: серверная таблица `sync_applied_patches`
  (ключ `owner_id` + `patch_id`) и разбор `PullPhase`. Результат: подтверждение, что повтор
  правки и повтор события безопасны. Связь: FR-026, SC-009.
- [x] T056 Проверить разрешение конфликтов и удаления: per-field LWW на сервере
  (`sync_apply_ops`, `sync_hlc_newer`), `deleted_at` и мягкое удаление на клиенте. Связь:
  FR-027.
- [x] T057 Исправить только те дефекты, что подтверждены кодом **и** попадают в scope PR
  #3781. Всё, что выходит за scope, — отдельный follow-up, а не расширение этого PR.

### Группа B. Архитектурные границы

- [x] T058 [P] Зафиксировать границы Sync Engine: он не управляет интерфейсом и не содержит
  доменной логики функций (проверить `SyncEngine.kt`, `PushPhase.kt`, `PullPhase.kt`,
  `SyncDocumentWriter.kt`). Связь: FR-023.
- [x] T059 [P] Зафиксировать границы Room-адаптера: `SyncDocumentWriter` плюс репозитории;
  убедиться, что правила доступа применяются и на записи.
- [x] T060 [P] Зафиксировать границы транспортного адаптера: `SyncApi`, `SyncRpc`,
  `SupabaseSyncApiClient`, `PostgrestSyncRpc` — протокол и набор вызовов не меняются.
- [x] T061 Проверить зависимости модулей: `core-domain` (контракты) → `core-database` (Room)
  → `shared` (движок и интеграция). Результат: запись в спецификации, что модули
  `:sync-contract` и `:sync-engine` не создаются — границы уже разделены по существу.
  Связь: FR-023.
- [x] T062 [P] Проверить совместимость с текущим протоколом: `SyncProtocol.kt`
  (`protocolVersion = 1`) и согласование capabilities (`2026-12-17-sync-capabilities-devices.sql`).
  Новый транспорт не вводится.

### Группа C. Интеграция AI-данных

- [x] T063 Определить и записать в спецификацию, какие AI-данные синхронизируются: история
  диалога — нет, proposals — нет, расход токенов — нет, профиль — да (область аккаунта).
  Результат: таблица «данные → где → едут ли → почему». Связь: FR-029.
- [x] T064 [P] Проверить, что `chat_conversations`, `chat_messages` и `llm_usage` остаются в
  Room и не дублируются в ADK: `AdkSessionService` — только рабочая память. Связь: FR-029.
- [x] T065 [P] Зафиксировать изоляцию credentials: ключи не попадают в Outbox, shadow, журнал
  событий и не уходят на сервер синхронизации. Связь: FR-031, FR-006.
- [x] T066 [P] Зафиксировать, что ADK не является Sync Engine, а данные приложения для
  AI-сервиса поступают через серверный слой, а не через прямой доступ к локальной Room.
  Связь: FR-030.

**Результат сверки T052–T066.** Пути таблицы механизмов в спецификации существуют.
`RoomUnitOfWork.write` вызывает `withWriteTransaction`; `TaskRepositoryImpl.create/update`,
`NotesRepositoryImpl.create/update` и `ProjectsRepositoryImpl.create/update` ставят патч
в той же транзакции через `enqueueFresh` или `syncRepository.enqueue(...).getOrThrow()`.
`PullPhase.applyPage` останавливается на `Unappliable`; версия протокола и тип
документа имеют отдельные правила пропуска (T071). Репозиторий хранит LSN в
`SyncStateEntity`. Серверная миграция `2026-10-07-sync_schema.sql` задаёт
`sync_applied_patches` с ключом владельца и патча, повтор возвращает сохранённый результат;
`sync_apply_ops` и `sync_hlc_newer` определяют per-field LWW и поле `deleted_at`.
Транспортные границы — `SyncApi`, `SyncRpc`, `SupabaseSyncApiClient`, `PostgrestSyncRpc`.
`SyncProtocol` использует версию 1; миграция `2026-12-17-sync-capabilities-devices.sql`
согласует capabilities. `DocType` и `SyncDocumentWriter.supportedTypes` не включают чат,
proposals, usage; `OpenAiConfig.resolve` читает ключ из `SecureStoragePort`.
Новая синхронизация не нужна для устранения дефектов PR. Вопросы вне scope — #3790, #3793 и #3796.

### Группа D. Восстановление и надёжность

- [x] T067 Проверить повторы и dead-letter: `PatchRetryPolicy` (откат между попытками, потолок
  попыток) и `SyncDeadLetter.kt` — патч не теряется и не удаляется молча.
- [x] T068 Проверить сценарии «приложение закрылось после отправки» и «сервер применил пакет,
  ответ не дошёл»: повтор той же правки возвращает прежний ответ и не создаёт дубликат.
  Связь: SC-009.
- [x] T069 Проверить долгий офлайн: изменения копятся в Outbox и уходят после появления сети,
  ничего не теряется.
- [x] T070 Проверить смену аккаунта: `owner_id` и `profile_id` в очереди, курсоре и shadow;
  данные прошлого пользователя не выходят под новым. Связь: FR-028, SC-011.
- [ ] T071 Проверить обработку события с неизвестной версией протокола и с неизвестным полем:
  поле не пишется (`sync_field_allowlist`). Фактически новая версия пропускается с
  диагностикой и продвижением курсора (`PullEventHandler`, `PullPhase`); согласование
  политики в [#3793](https://github.com/gazon1/sing/issues/3793). Смешанный патч с
  разрешёнными и запрещёнными полями SQL и тестовый сервер обрабатывают по-разному;
  согласование в [#3796](https://github.com/gazon1/sing/issues/3796). Связь: FR-025.
- [x] T072 Проверить tombstones: удаление на одном устройстве не восстанавливается на другом.
  Связь: FR-027.

### Группа E. Интеграционные проверки

Для проверок используется существующий двухэкземплярный desktop-харнесс
(`desktopApp/.../test/helpers/TwoInstanceHarness.kt`, `shared-test-fixtures/.../SharedSyncServer.kt`,
ADR `2026-10-29-two-instance-desktop-sync-harness.md`) — новый харнесс не создаётся.

- [x] T073 [P] Проверить сценарий «устройство без сети, потом сеть появилась» на существующем
  харнессе: изменения доезжают до второго экземпляра. Связь: SC-008.
- [x] T074 [P] Проверить сценарий «событие пришло несколько раз»: данные не портятся, курсор
  не откатывается. Связь: SC-009.
- [x] T075 [P] Проверить сценарий «два экземпляра меняют одну сущность»: побеждает правило
  per-field LWW, результат одинаков на обоих. Связь: FR-027.
- [x] T076 [P] Проверить сценарий «удаление на одном экземпляре»: на втором сущность не
  восстанавливается. Связь: FR-027.
- [x] T077 [P] Проверить сценарий «перезапуск приложения после неподтверждённого изменения»:
  изменение не теряется. Связь: FR-024, SC-009.
- [x] T078 [P] Проверить сценарий «два пользователя на одном устройстве»: данные не смешиваются.
  Связь: FR-028, SC-011.
- [ ] T079 Проверить связку Android ↔ Desktop на реальных устройствах (**вне scope PR #3781** —
  отдельный PR): в харнессе второй экземпляр — desktop, поэтому проверка «с Android на
  Desktop» требует устройства и не выполняется в этом PR. Требование FR-023 и SC-008
  остаётся в силе.
- [x] T080 [P] Прогнать проверки по изменённым документам: `rumdl check` по файлам фичи,
  `bash .specify/scripts/bash/check-prerequisites.sh --json --paths-only`,
  `singularity-adr validate`, `easement check` — все проверки изменённых документов прошли.

**Результат проверок T067–T078.** `./gw :shared:jvmTest` — 6287 тестов без
падений. `PushPhaseTest` и `SyncEnginePushTest` проверяют backoff, перенос
в dead-letter и сохранение счётчика попыток. `SharedSyncServerMergeTest` проверяет
повтор patch id, per-field LWW, изоляцию аккаунтов и tombstones.

`./gw :desktopApp:test` — 341 тест без падений. Отдельный запуск
`-Ptest.tags=slow` по пяти классам ниже — 14 тестов без падений.
Каждая проверка использует существующий `TwoInstanceHarness` и `SharedSyncServer`,
локальные базы и штатные репозитории:

| Задачи | Доказательство |
|---|---|
| T068, T069, T073, T076, T077 | `SyncOffline01ScenarioTest`: очередь, рестарт, потерянный ответ сервера, отсутствие дублей, доставка удаления |
| T074, T075 | `TwoInstanceHarnessTest`: конфликтующие патчи с заданными HLC сходятся в обоих экземплярах; повтор событий после моделируемой потери записи курсора сохраняет строки и позицию |
| T075 | `SyncIncoming01ScenarioTest`: входящие изменения сохраняются в Room, пока пользователь редактирует черновик |
| T070, T078 | `SyncProfiles01ScenarioTest`: профили и переключение аккаунта, изоляция чужих данных и курсоров |
| T072, T076 | `SyncProfileDeletionTravelsTest`: удалённый профиль исчезает во втором экземпляре |

T071 проверена по `PullEventHandlerTest`, `PullPhaseProtocolViolationTest` и
`SharedSyncServerMergeTest`; ожидаемая политика для новой версии остаётся
открытым вопросом #3793; различие в allowlist — #3796. Проверка серверных SQL-правил выполнена по исходникам
миграций; сценарии desktop используют тестовый сервер. T079 остаётся отдельной
проверкой на реальных Android и Desktop устройствах.

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: No dependencies - can start immediately
- **Foundational (Phase 2)**: Depends on Setup completion - BLOCKS all user stories
- **User Stories (Phase 3+)**: All depend on Foundational phase completion
  - User stories can then proceed in parallel (if staffed)
  - Or sequentially in priority order (P1 → P1 → P1 → P2)
- **Polish (Final Phase)**: Depends on all desired user stories being complete
- **Phase 10 (Room + Offline-first Sync)**: зависит от Phase 2 (карта фактов) и не зависит от
  остальных этапов; внутри этапа группы B → C → D идут по порядку, группа E — после них

### User Story Dependencies

- **User Story 1 (P1)**: Can start after Foundational (Phase 2) - No dependencies on other stories
- **User Story 2 (P1)**: Can start after Foundational (Phase 2) - No dependencies on other stories
- **User Story 3 (P1)**: Can start after Foundational (Phase 2) - No dependencies on other stories
- **User Story 4 (P2)**: Can start after Foundational (Phase 2) - No dependencies on other stories

### Within Each User Story

- Сверка с кодом идёт до правки документа: сначала подтверждаем факт, потом формулируем
- Документ — единственный файл правки в историях, поэтому истории US1–US4 не конфликтуют между собой
- История закрыта, когда утверждение подтверждено кодом и записано в `spec.md` без противоречий

### Parallel Opportunities

- Все Setup-задачи, помеченные [P], идут параллельно
- Все Foundational-задачи, помеченные [P], идут параллельно
- После Foundational все истории стартуют параллельно: правки всех историй — в одном файле,
  поэтому при параллельной работе правки сливаются по адресу файла
- Все задачи Phase 8, помеченные [P], идут параллельно

---

## Parallel Example: User Story 1

```bash
# Launch all verifications for User Story 1 together:
Task: "T009 [P] [US1] Сверить описание цикла «модель → инструмент → модель» ..."
Task: "T010 [P] [US1] Сверить примеры инструментов в таблице ..."
Task: "T012 [P] [US1] Проверить, что формулировки об ошибках инструмента ..."
```

---

## Implementation Strategy

### MVP First (User Story 1 Only)

1. Complete Phase 1: Setup
2. Complete Phase 2: Foundational (CRITICAL - blocks all stories)
3. Complete Phase 3: User Story 1
4. **STOP and VALIDATE**: убедиться, что цикл агента описан верно и непротиворечиво

### Incremental Delivery

1. Complete Setup + Foundational → карта фактов готова
2. Add User Story 1 → проверить → закрыть
3. Add User Story 2 → проверить → закрыть
4. Add User Story 3 → проверить → закрыть
5. Add User Story 4 → проверить → закрыть
6. Phase 7: открытые вопросы получили владельца, Phase 8: проверки пройдены

### Parallel Team Strategy

С фичей работают два человека:

- Developer A: Phase 1 + Phase 2 (карта фактов) → затем US1 и US3
- Developer B: US2 и US4 после Phase 2 → затем Phase 7

---

## Notes

- [P] tasks = different files, no dependencies
- [Story] label maps task to specific user story for traceability
- Каждая история должна быть закрыта сама по себе: утверждение спецификации либо подтверждено
  кодом, либо помечено как открытый вопрос
- **Задача закрывается только тогда, когда её проверка проходит по production-пути** — по коду,
  который приложение действительно использует, а не по тестовой заглушке (конституция IX).
- Этапы 1–8 не меняют production-код: фича на этом этапе документационная, поведение агента
  покрыто существующим `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/AdkRuntimeTest.kt`
- Этап 9 меняет production-код: он реализует решения, принятые в ходе Clarify, и требует тестов
  на каждое решение (T049)
- Этап 10 не создаёт новую функциональность: синхронизация уже реализована, поэтому задачи
  этапа — это сверка границ и оформление расхождений. Правки production-кода, которые из
  сверки вытекут, оформляются как follow-up и не расширяют PR #3781
- Коммит после каждой задачи или логической группы
- Останавливаться на любом checkpoint, чтобы проверить историю отдельно
- Избегать: расплывчатых задач, конфликтов по одному файлу, зависимостей между историями
