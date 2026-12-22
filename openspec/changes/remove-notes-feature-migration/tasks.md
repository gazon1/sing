---
description: "Task list for removing the notes data and migrating what depends on it"
---

# Tasks: Удаление фичи Notes — перенос данных

**Input**: `openspec/changes/remove-notes-feature-migration/` — `proposal.md`,
`specs/notes/spec.md`, `specs/notes/removal/spec.md`, `design.md`.

**Prerequisites**: `openspec/specs/notes/spec.md`,
`openspec/specs/MODULE-INDEX.md`,
`docs/decisions/2026-12-18-the-backup-versions-are-named-for-their-format.md`,
`docs/decisions/2026-12-18-protobuf-backup-unknown-fields.md`.

**Результат**: данные, которыми владела фича Notes, ушли из приложения
предсказуемо: обновление проходит, синхронизация и бэкап говорят, что они
не взяли, поиск и ссылки больше не обещают удалённого.

**Организация**: задачи сгруппированы по фазам. Задача закрыта только после
того, как её проверка проходит.

## Формат: `[ID] [P?] Описание`

- **[ID]**: идентификатор задачи (`T001`, `T002`, …).
- **[P]**: задачу можно выполнять параллельно — она трогает другие файлы и
  не зависит от незакрытой задачи.
- Описание называет файл и проверку, которой задача закрывается.

Все пути — от корня репозитория.

---

## Фаза 1: Решение (вход для реализации)

**Цель**: сказать словами, что происходит с данными пользователя, прежде чем
что-то удалять.

- [ ] T001 Прочитать реализацию, а не описания: `core-database/…/Entities.kt`
  (заметка и её связи), `core-database/…/FtsEntities.kt` (индекс заметок),
  `core-domain/…/sync/DocType.kt` (тип документа), `shared/…/core/backup/`
  (payload, манифест, счётчики, миграции строк), `shared/…/proto/backup.proto`
  (поле заметок).
- [ ] T001a Прочитать решения: ADR от 2026-12-18 о версиях бэкапа, ADR от
  2026-12-18 о неизвестных полях Protobuf, ADR о формате провода
  синхронизации.
- [ ] T002 Написать ADR `docs/decisions/YYYY-MM-DD-the-notes-data-is-removed-and-the-removal-is-seen.md`:
  что удаляется, что остаётся на сервере, как выглядит откат, что делается со
  статьями о проектах и задачах. Проверка:
  `python3 scripts/refresh-decisions-digest.py`.
- [ ] T003 Проверить, что изменения ещё нет:
  `mise x node@26.13.0 -- openspec list --specs` и
  `openspec/specs/MODULE-INDEX.md`.

---

## Фаза 2: Локальная схема

**Цель**: обновление проходит на установке, где заметки есть, и уносит только
заметки.

- [ ] T004 Поднять версию схемы на 60 и объявить миграцию 59 → 60 в
  `core-database/src/commonMain/kotlin/com/singularity/todo/core/database/AppDatabase.kt`.
  Миграция ручная (таблицу нельзя убрать автомиграцией) и удаляет сначала
  `notes_fts`, потом `notes`. Проверка:
  `./gw :core-database:compileKotlinJvm`,
  `./gw :shared:jvmTest --tests com.singularity.todo.core.database.ManualMigrationRegistrationTest`.
- [ ] T005 Убрать сущности заметок и их полнотекстовый индекс из
  `core-database/…/Entities.kt` и `core-database/…/FtsEntities.kt`, убрать
  запросы к ним из `core-database/…/Daos.kt`. Проверка:
  `./gw :core-database:compileKotlinJvm`.
- [ ] T006 Обновить экспорт схемы:
  `core-database/schemas/com.singularity.todo.core.database.AppDatabase/60.json`.
  Проверка: `./gw :shared:jvmTest --tests
  com.singularity.todo.core.database.GeneratedMigrationScenarioTest`,
  `python3 scripts/check-room-schema-integrity.py`.
- [ ] T007 Добавить сценарий 59 → 60 в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/database/GeneratedMigrationScenarioTest.kt`:
  посадить заметку, задачу и проект, обновить базу, проверить, что заметки нет,
  а задача и проект на месте. Проверка: тот же тест.
- [ ] T008 Проверить, что миграция не размножилась: единственный владелец
  фикстуры — `MigrationRoundTripSupport`. Проверка:
  `./gw :shared:jvmTest --tests com.singularity.todo.arch.MigrationFixtureHasOneOwnerTest`.

---

## Фаза 3: Синхронизация

**Цель**: клиент не несёт заметки и говорит, когда встретил чужой документ.

- [ ] T009 Убрать тип документа заметок из клиентского контракта
  синхронизации (`core-domain/…/sync/DocType.kt`, `shared/…/core/sync/`):
  клиент не строит из них пакет отправки и не применяет пришедший документ.
  Проверка: `./gw :shared:jvmTest --tests
  com.singularity.todo.core.sync.DocumentMergeForEveryTypeTest`.
- [ ] T010 Считать документ о заметке в отчёте о цикле синхронизации и не
  писать его в базу. Проверка: `./gw :shared:jvmTest --tests
  com.singularity.todo.core.sync.SyncedWriteEnqueuesTest` и тест на приём
  документа неизвестного типа.
- [ ] T011 Проверить, что протокол не изменился: тип документа едет ключом,
  и старый сервер по-прежнему отдаёт заметки. Проверка:
  `./gw :shared:jvmTest --tests
  com.singularity.todo.core.sync.SyncableEntitySerializationTest`.

---

## Фаза 4: Бэкап

**Цель**: новый архив без заметок, старый архив восстанавливается и говорит,
что пропустил.

- [ ] T012 Writer payload'а перестаёт заполнять поле заметок, а счётчик в
  манифесте нового архива равен нулю:
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadProtobuf.kt`,
  `shared/…/backup/BackupDomain.kt`. Проверка: `./gw :shared:jvmTest --tests
  com.singularity.todo.core.backup.BackupPayloadProtobufTest`.
- [ ] T013 Номер поля заметок в `shared/src/commonMain/proto/backup.proto`
  остаётся занятым, а версии формата (`json_schema_version`,
  `protobuf_schema_version`) не двигаются. Проверка:
  `./gw :shared:jvmTest --tests com.singularity.todo.core.backup.BackupRulesTest`,
  `./gw :shared:jvmTest --tests com.singularity.todo.arch.BackupInventoryTest`.
- [ ] T014 Reader считает заметки в старом архиве, пропускает их и отдаёт
  число в отчёт о восстановлении:
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadProtobuf.kt`,
  `BackupResult.kt`. Проверка: новый тест восстановления архива со
  заметками — `./gw :shared:jvmTest --tests
  com.singularity.todo.core.backup.BackupRestoreSkipsNotesTest`.
- [ ] T015 Проверка счётчиков манифеста не отказывает архиву, который
  объявляет заметки: счётчик заметок выводится из сравнения
  (`BackupDomain.validateCounts`). Проверка: тест из T014 плюс
  `./gw :shared:jvmTest --tests com.singularity.todo.arch.BackupRemovalPathTest`.
- [ ] T016 JSON-цепочка миграций строк продолжает читать старые архивы:
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupMigrations.kt`.
  Проверка: `./gw :shared:jvmTest --tests
  com.singularity.todo.core.backup.BackupMigrationsTest`.

---

## Фаза 5: Поиск и ссылки

**Цель**: поиск не находит удалённого, а ссылка не обещает перехода.

- [ ] T017 Убрать раздел заметок из ответа поиска и из индекса
  (`shared/src/commonMain/kotlin/com/singularity/todo/feature/search/`).
  Проверка: `./gw :shared:jvmTest --tests
  com.singularity.todo.feature.search.SearchUseCaseTest`.
- [ ] T018 Ссылка на удалённую заметку остаётся видимой и не открывает
  ничего (`shared/src/commonMain/kotlin/com/singularity/todo/core/links/`,
  правило чтения внутренних ссылок). Проверка: `./gw :shared:jvmTest --tests
  com.singularity.todo.core.links.InternalLinksTest`.

---

## Фаза 6: Спецификация и документация

- [ ] T019 Привести `specs/notes/spec.md` (дельту) в соответствие с
  реализацией: удалённые требования сняты, новые — с поведением, которое
  получилось. Проверка:
  `mise x node@26.13.0 -- openspec validate remove-notes-feature-migration --strict`.
- [ ] T020 Внести изменения в индекс покрытия:
  `openspec/specs/MODULE-INDEX.md` — capability `notes` уходит, появляется
  `notes/removal`. Проверка:
  `python3 scripts/check-openspec-stale.py`.
- [ ] T021 Зарегистрировать изменение в `.specify/issues/`:
  `python3 scripts/openspec-import-all.py --dry-run` и затем импорт без
  `--dry-run`. Проверка: тот же скрипт без ошибок.
- [ ] T022 Обновить решения, которых касается изменение: ADR о версиях
  бэкапа получает строку о том, что номера полей не двигаются при удалении
  строк. Проверка: `python3 scripts/refresh-decisions-digest.py`,
  `python3 scripts/adr_corpus.py`.

---

## Фаза 7: Проверка

- [ ] T023 Проверить структуру всех артефактов:
  `mise x node@26.13.0 -- openspec validate --all --json --strict`.
- [ ] T024 Проверить, что требования изменения связаны с задачами и с
  деревом: `python3 scripts/check-spec-requirement-traceability.py --check`,
  `python3 scripts/check-openspec-stale.py`.
- [ ] T025 Проверить форматирование markdown:
  `rumdl check openspec/changes/remove-notes-feature-migration`.
- [ ] T026 Проверить, что изменение не задевает архитектурные границы:
  `easement check`.
- [ ] T027 Выполнить локальный гейт: `./check.sh`.
- [ ] T028 Проверить, что ничего лишнего не изменилось:
  `git diff --stat` — только файлы, названные в фазах 2–6.

---

## Вне объёма этого изменения

- Удаление интерфейса Notes и кода фичи — соседнее изменение.
- Серверная очистка заметок.
- Судьба статей о проектах и задачах — открытый вопрос в `design.md`.
