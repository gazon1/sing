---

description: "Task list for the AI agent architecture specification"
---

# Tasks: AI-агент в Singularity Todo (Google ADK)

**Input**: Design documents from `/specs/017-ai-agent-architecture/`

**Prerequisites**: plan.md, spec.md, checklists/requirements.md (research.md, data-model.md,
contracts/ не создавались — см. plan.md, раздел «Что сознательно не создаётся»)

**Tests**: Тестовые задачи не создаются: feature документационная, production-код не меняется
(ограничение задания), а поведение агента уже покрыто `shared/src/jvmTest/.../core/adk/AdkRuntimeTest.kt`.
Задачи ниже — **сверка** утверждений спецификации с кодом и оформление открытых вопросов.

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

- [ ] T001 Убедиться, что каталог фичи существует и содержит `spec.md`, `plan.md`, `checklists/requirements.md` в `specs/017-ai-agent-architecture/`
- [ ] T002 [P] Проверить, что `.specify/feature.json` содержит `"feature_directory": "specs/017-ai-agent-architecture"`
- [ ] T003 [P] Прогнать `bash .specify/scripts/bash/check-prerequisites.sh --json --paths-only` и убедиться, что `FEATURE_SPEC` и `TASKS` указывают на файлы этой фичи
- [ ] T004 [P] Прогнать `rumdl check specs/017-ai-agent-architecture/spec.md specs/017-ai-agent-architecture/plan.md specs/017-ai-agent-architecture/tasks.md specs/017-ai-agent-architecture/checklists/requirements.md` — ноль замечаний

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: Карта фактов: каждое утверждение спецификации должно быть либо подтверждено кодом,
либо помечено как решение, требование или открытый вопрос

**⚠️ CRITICAL**: Ни одна история не может быть закрыта, пока карта фактов не собрана — иначе
закрытие истории означало бы «документ так написал», а не «документ верен».

- [ ] T005 Составить карту «компонент → файл → статус» по `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/`, `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/`, `shared/src/commonMain/kotlin/com/singularity/todo/core/ai/`, `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/` и сверить её с разделом «Из чего состоит система» в `specs/017-ai-agent-architecture/spec.md`
- [ ] T006 Сверить границу «ADK против приложения» с `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md` и убедиться, что ни один тип ADK не протёк в `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/`, `shared/src/commonMain/kotlin/com/singularity/todo/core/ai/` и `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/`
- [ ] T007 [P] Проверить `specs/017-ai-agent-architecture/spec.md` на утверждения о несуществующих возможностях (сессия ADK между заходами, хранение данных в ADK, поддержка iOS) — перенести их в «Открытые вопросы», если они ещё не там
- [ ] T008 Проверить, что каждое содержательное утверждение в `specs/017-ai-agent-architecture/spec.md` помечено статусом «Реализовано», «Решение», «Требование» или «Открытый вопрос», и что легенда статусов есть в начале документа

**Checkpoint**: Карта фактов собрана — утверждения спецификации можно проверять по историям

---

## Phase 3: User Story 1 - Агент отвечает, опираясь на инструменты (Priority: P1) 🎯 MVP

**Goal**: Спецификация верно описывает цикл «модель → инструмент → модель», каталог инструментов
и границу раундов

**Independent Test**: Раздел «Как агент использует инструменты» и сценарии US1 сверены с
`shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt`,
`.../core/adk/AdkToolBridge.kt` и `shared/src/jvmMain/kotlin/com/singularity/todo/core/di/AiToolsModule.jvm.kt`

### Documentation for User Story 1

- [ ] T009 [P] [US1] Сверить описание цикла «модель → инструмент → модель» с `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt` (метод `runTurn`) и исправить формулировки в `specs/017-ai-agent-architecture/spec.md`
- [ ] T010 [P] [US1] Сверить примеры инструментов в таблице раздела «Как агент использует инструменты» с каталогом в `shared/src/jvmMain/kotlin/com/singularity/todo/core/di/AiToolsModule.jvm.kt` и `shared/src/androidMain/kotlin/com/singularity/todo/core/di/AiToolsModule.android.kt` — число и названия должны совпадать
- [ ] T011 [US1] Проверить, что граница раундов (4 раунда инструментов + закрывающий вызов) и её реализация (`RoundBound`, `maxSteps`, `RunConfig.maxLlmCalls`) описаны в `specs/017-ai-agent-architecture/spec.md` верно
- [ ] T012 [US1] Проверить, что формулировки об ошибках инструмента («arguments did not fit», «the tool failed») соответствуют `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkToolBridge.kt`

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

- [ ] T013 [P] [US2] Сверить маршруты MiniMax и CommandCode в таблице раздела «Как подключаются модели» с `config/app-config/parts/Llm.pkl` и `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/LlmProvider.kt`
- [ ] T014 [P] [US2] Сверить утверждение «ключ читается на каждый запрос» с `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkProvider.kt` и `shared/src/commonMain/kotlin/com/singularity/todo/core/security/ProfileAwareSecureStorage.kt`
- [ ] T015 [US2] Проверить, что поведение при пустом ключе и резервная модель при выключенном флаге описаны верно (`shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/ModelResolver.kt`)
- [ ] T016 [US2] Проверить по всему файлу `specs/017-ai-agent-architecture/spec.md`, что нигде не записано значение API-ключа — только сам факт его наличия и область его хранения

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

- [ ] T017 [P] [US3] Сверить таблицу видов ошибок с `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkFailure.kt` и `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/LlmFailure.kt`
- [ ] T018 [P] [US3] Сверить семантику отмены (отмена пробрасывается, частичный текст сохраняется, статус «прерван», а не «ошибка») с `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatViewModel.kt` и `shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/AdkTextGen.kt`
- [ ] T019 [US3] Проверить, что правило «поток без события завершения — незавершённый заход» совпадает с контрактом в `shared/src/commonMain/kotlin/com/singularity/todo/core/llm/TextGenPort.kt` и `.../core/llm/AgentEvent.kt`
- [ ] T020 [US3] Проверить, что утверждение о трёх повторах запроса присутствует в `specs/017-ai-agent-architecture/spec.md` и помечено как следствие ADK, а не как решение приложения

**Checkpoint**: История US3 подтверждена кодом, отмена и ошибки не смешаны

---

## Phase 6: User Story 4 - Разговор помнит, что было раньше (Priority: P2)

**Goal**: Спецификация верно описывает, где хранится история общения и что помнит модель

**Independent Test**: Раздел про историю сверен с
`shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/persistence/` и
`shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatTurn.kt`

### Documentation for User Story 4

- [ ] T021 [P] [US4] Сверить утверждение «история общения живёт в Room» с `shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/persistence/`
- [ ] T022 [US4] Проверить, что ограничения передаваемой истории (последние заходы, обрезка текста, «(showed a screen)») описаны в `specs/017-ai-agent-architecture/spec.md` верно (`shared/src/commonMain/kotlin/com/singularity/todo/feature/ai/chat/ChatTurn.kt`)
- [ ] T023 [US4] Проверить, что «память между заходами не хранится в ADK» присутствует в разделе «Открытые вопросы» — сессия ADK создаётся заново на каждый прогон

**Checkpoint**: История US4 подтверждена кодом, источник истины по истории назван верно

---

## Phase 7: Открытые вопросы — превратить в задачи

**Purpose**: Вопрос из «Открытых вопросов» не должен остаться только строкой в документе: у него
должен быть владелец и следующий шаг

- [ ] T024 Оформить каждый открытый вопрос из раздела «Открытые вопросы» в `specs/017-ai-agent-architecture/spec.md` как issue трекера по `docs/agents/issue-tracker.md` (`gh issue create`) со ссылкой на спецификацию
- [ ] T025 [P] Оценить вопрос о маршруте Anthropic Messages у CommandCode: если его решение меняет контракт или границу ADK — оформить ADR в `docs/decisions/`, иначе — оставить issue; ADR без необходимости не создаётся
- [ ] T026 [P] Зафиксировать приблизительность учёта токенов как известное ограничение в issue, без ADR — это не архитектурное решение
- [ ] T027 [P] Проверить статус концепта `knowledge/architecture/ai-core.md` командой `uv run --project scripts/src --group docs python scripts/documentation/check.py status ai-core`; при устаревании обновить по процедуре `stamp`
- [ ] T028 [P] Добавить в `knowledge/architecture/ai-core.md` указатель на `specs/017-ai-agent-architecture/spec.md` — чтобы читатель концепта нашёл полную картину

---

## Phase 8: Polish & Cross-Cutting Concerns

**Purpose**: Проверки, которые относятся ко всей фиче

- [ ] T029 [P] Прогнать `rumdl check` по всем изменённым `.md` фичи
- [ ] T030 Прогнать `singularity-adr validate` — корпус решений не должен пострадать (хуки `after_tasks` и `before_implement` в `.specify/extensions.yml`)
- [ ] T031 Прогнать `easement check` — 0 нарушений
- [ ] T032 Прогнать `./gw :shared:jvmTest --tests '*AdkRuntimeTest'` — поведение, описанное в спецификации, подтверждается тестом против локального Chat Completions-сервера
- [ ] T033 [P] Проверить `python3 scripts/refresh-decisions-digest.py` — запускать, только если затронут ADR из `docs/decisions/`
- [ ] T034 Закоммитить и запушить результат в ветку PR (ветка `3777-3778`, PR #3781); проверки CI, pre-commit и pre-push пропускаются по указанию владельца задачи

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: No dependencies - can start immediately
- **Foundational (Phase 2)**: Depends on Setup completion - BLOCKS all user stories
- **User Stories (Phase 3+)**: All depend on Foundational phase completion
  - User stories can then proceed in parallel (if staffed)
  - Or sequentially in priority order (P1 → P1 → P1 → P2)
- **Polish (Final Phase)**: Depends on all desired user stories being complete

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
- Тесты не пишутся: фича документационная, production-код не меняется; вместо новых тестов
  используется существующий `shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/AdkRuntimeTest.kt`
- Коммит после каждой задачи или логической группы
- Останавливаться на любом checkpoint, чтобы проверить историю отдельно
- Избегать: расплывчатых задач, конфликтов по одному файлу, зависимостей между историями
