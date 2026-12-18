# Implementation Plan: AI-агент в Singularity Todo (Google ADK)

**Branch**: `017-ai-agent-architecture` | **Date**: 2026-12-18 | **Spec**: `spec.md` (feature specification)

**Input**: Feature specification from `specs/017-ai-agent-architecture/spec.md`

## Summary

Это **документная** задача: production-код не меняется. Требуется зафиксировать архитектуру
AI-агентного рантайма (Google ADK + собственные контракты приложения) в виде спецификации
Spec Kit, чтобы устройство и причины решений были читаемы и не переписывались заново.

Основной результат: `spec.md` — спецификация архитектуры на русском языке, разделы
«Что мы создаём», «Как это работает», «Из чего состоит система», «Кто за что отвечает»,
«Как подключаются модели», «Как агент использует инструменты», «Ошибки, отмена и
безопасность», «Архитектурные правила», требования с критериями приёмки и открытые вопросы.

Дополнение актуализации: раздел «Room + Offline-first Sync» — как AI-интеграция соотносится с
существующим локальным хранилищем и синхронизацией приложения. Синхронизация в проекте уже
реализована, поэтому спецификация фиксирует границы и подтверждает механизмы, а не проектирует
их заново.

## Technical Context

**Language/Version**: Kotlin Multiplatform, commonMain + jvmAndroidMain (+ androidMain, jvmMain)

**Primary Dependencies**: Google ADK Kotlin Core 2.1.0 и его OpenAI-совместимая интеграция
2.1.0 (внешняя библиотека, только Android и JVM)

**Storage**: Room — история диалога, задачи, счётчик использования; обмен данными между
устройствами — существующий Sync Engine (Outbox, Shadow, HLC, Push/Pull, Cursor), сервер —
PostgreSQL в `infra/supabase/migrations`

**Testing**: существующий набор JVM-тестов; поведение ADK проверяется против локального
Chat Completions-сервера в `shared/src/jvmTest/.../core/adk/AdkRuntimeTest.kt`

**Target Platform**: Android и JVM Desktop. iOS вне области

**Project Type**: KMP-приложение (Compose Multiplatform, Koin, Room, Nav3)

**Performance Goals**: не меняются — спецификация фиксирует существующее поведение

**Constraints**: ADK не попадает в `commonMain`; доменные данные остаются в Room; один рантайм
агента; ключи только в защищённом хранилище

**Scale/Scope**: 44 инструмента приложения; один заход — не более пяти вызовов модели

## Constitution Check

*GATE: пройден до и после проектирования — правок не требует.*

| Принцип | Как соблюдён |
|---|---|
| I. KMP-архитектура (Android + JVM, без iOS) | ADK объявлен для JVM и Android; iOS не проектируется |
| II. ADR до кода | решение уже принято: `docs/decisions/2026-12-18-the-agent-runtime-is-google-adk.md`; новый ADR не нужен и не создаётся |
| III. Валидация часто | проверки ниже; ADR-корпус не менялся, `singularity-adr validate` остаётся зелёным |
| IV. Неизменяемая история | принятый ADR не редактировался |
| V. CI-гейты | изменение только документации; гейты CI не затрагиваются |
| VI. MVI | слой чата не меняется: ViewModel остаётся MVI, `stateIn`/`viewModelScope`/`runBlocking` не появляются |
| VII. Фейки вместо моков | тесты не переписываются; используется существующий фейк-набор |
| VIII. OpenSpec | поведение не меняется — правка только документальная, отдельный OpenSpec-ченджей не нужен |
| IX. Сценарий идёт по production-пути | спецификация описывает production-путь ADK-адаптеров, а не тестовые заглушки |
| X. Доменные данные и синхронизация | раздел «Room + Offline-first Sync» описывает production-путь существующего Sync Engine (SyncEngine, PushPhase, PullPhase), а не новый механизм; новый Sync Engine и отдельная база не создаются |

## Project Structure

### Documentation (this feature)

```text
specs/017-ai-agent-architecture/
├── spec.md              # спецификация архитектуры (/speckit-specify, уточнена /speckit-clarify)
├── plan.md              # этот файл (/speckit-plan)
└── checklists/
    └── requirements.md  # чек-лист качества спецификации (/speckit-specify)
```

### Source Code (repository root)

```text
shared/src/commonMain/kotlin/com/singularity/todo/
├── core/llm/            # контракты: TextGenPort, CompletionPort, AgentEvent, LlmFailure
├── core/ai/              # контракт инструмента AppTool, фильтры инструментов
└── feature/ai/chat/      # экран чата, ViewModel, хранение диалога

shared/src/jvmAndroidMain/kotlin/com/singularity/todo/core/adk/   # адаптеры ADK
shared/src/androidMain/kotlin/com/singularity/todo/core/di/       # DI (Android)
shared/src/jvmMain/kotlin/com/singularity/todo/core/di/           # DI (JVM)
shared/src/jvmTest/kotlin/com/singularity/todo/core/adk/          # тест против локального сервера

core-domain/src/commonMain/kotlin/com/singularity/todo/core/sync/  # контракты: DocType, Hlc
core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/ # Room: Outbox, Shadow, Cursor
shared/src/commonMain/kotlin/com/singularity/todo/core/sync/        # Sync Engine, Push/Pull, транспорт
```

**Structure Decision**: изменения ограничены каталогом `specs/017-ai-agent-architecture/`.
Код, зависимости и ADR не меняются — это задача описания, а не изменения поведения.

### Что сознательно не создаётся

- `research.md`, `data-model.md`, `contracts/`, `quickstart.md` — их содержание уже есть в
  `spec.md`: граница ответственности (таблица «Кто за что отвечает»), сущности (профиль,
  инструмент, заход, диалог) и открытые вопросы. Дублировать их отдельными файлами значило бы
  завести параллельную систему документов.
- `tasks.md` — создаётся, но задач на реализацию в нём нет: production-код не меняется, поэтому
  задачи — это сверка утверждений спецификации с кодом и оформление открытых вопросов.
- Новый ADR — решение уже принято и действует.
- Модули `:sync-contract` и `:sync-engine` — целевая модель ответственности описана в
  спецификации, но новые модули не создаются: границы уже разделены между `core-domain`,
  `core-database` и `shared`.
- Новый Sync Engine, новый транспорт и отдельная база для ADK — не создаются.

## Verification

1. Полнота: каждый раздел из заданной структуры присутствует в `spec.md`; все девять вопросов
   задания закрыты текстом спецификации.
2. Различение статусов: каждое утверждение помечено «Реализовано», «Решение», «Требование» или
   «Открытый вопрос»; выдуманных возможностей нет.
3. Сверка с кодом: имена компонентов, маршруты провайдеров, границы раундов и поведение при
   отмене сверены с `core/adk`, `core/llm`, `feature/ai/chat` и ADR.
4. Линт документации: `rumdl` по изменённым `.md` (локальный advisory-gate `hk`).
5. Архитектурный гейт: `easement check` — правок кода нет, гейт остаётся зелёным.
6. Сверка раздела «Room + Offline-first Sync» с кодом: каждый механизм в таблице указывает на
   существующий файл, утверждения об AI-данных — на существующие таблицы.
7. Противоречия вынесены в раздел «Конфликты», а не устранены молча.

## Complexity Tracking

Нарушений конституции нет; таблица не заполняется.
