---
description: "Task list for the migration integration testing capability"
---

# Tasks: Интеграционная проверка миграций Supabase

**Input**: `openspec/changes/migration-integration-testing/` — `proposal.md`,
`specs/build/migration-integration-testing/spec.md`, `design.md`.

**Prerequisites**: `docs/decisions/2026-12-17-the-migrations-are-checked-by-postgresql.md`,
`docs/decisions/2026-12-18-the-migration-suite-guards-the-merge.md`,
`openspec/specs/MODULE-INDEX.md`.

**Результат**: контур описан как наблюдаемое поведение. Исправление реализации
evidence и уточнение границ гарантий по итогам ревью записаны в фазе 5.

**Организация**: задачи сгруппированы по фазам. Задача закрыта только после
того, как её проверка проходит.

## Формат: `[ID] [P?] Описание`

- **[ID]**: идентификатор задачи (`T001`, `T002`, …).
- **[P]**: задачу можно выполнять параллельно — она трогает другие файлы и
  не зависит от незакрытой задачи.
- Описание называет файл и проверку, которой задача закрывается.

Все пути — от корня репозитория.

---

## Фаза 1: Изучение (вход для спецификации)

**Цель**: понять, как контур устроен на самом деле, а не по описанию.

- [X] T001 Прочитать реализацию контура: `integration-tests/` (сценарии,
  окружение, надзор за процессами, правила корпуса) и
  `integration-tests/build.gradle.kts` (закрепление CLI и образа).
- [X] T002 Прочитать CI-контур:
  `.github/workflows/supabase-migrations.yml` — триггер, условие по исходной
  ветке, checkout дерева слияния, сборка доказательств.
- [X] T003 Прочитать решения: ADR от 2026-12-17 (PostgreSQL — источник
  истины, закрепление образа и CLI, границы надзора) и ADR от 2026-12-18
  (место контура в CI и блокировка слияния).
- [X] T004 Прочитать механику доказательств: `scripts/test-evidence.py`,
  `scripts/src/evidence/reporter.py`, профиль `migrations` в
  `config/test-profiles.properties`.
- [X] T005 Проверить, что специфика на это поведение не существует:
  `mise x node@26.13.0 -- openspec list --specs` и
  `openspec/specs/MODULE-INDEX.md`.

---

## Фаза 2: Спецификация наблюдаемого поведения

**Цель**: описать то, что видно снаружи, не называя классов и функций.

- [X] T006 [P] Написать `openspec/changes/migration-integration-testing/proposal.md`:
  что документируется, зачем, что остаётся за рамками, ссылки на ADR.
  Проверка: `mise x node@26.13.0 -- openspec validate --all --json --strict`.
- [X] T007 [P] Написать назначение в
  `openspec/changes/migration-integration-testing/specs/build/migration-integration-testing/spec.md`:
  что такое миграция, почему проверять её на настоящей PostgreSQL, почему
  unit-тестов недостаточно, какие ошибки находит контур, почему у него
  отдельный CI-контур.
  Проверка: `mise x node@26.13.0 -- openspec validate migration-integration-testing --strict`.
- [X] T008 [P] Написать в том же файле устройство системы: схема связей и
  таблица «компонент → за что отвечает → что получает → что выдаёт» для CI,
  тестового модуля, среды проверки, Supabase CLI, PostgreSQL, сценариев и
  evidence.
  Проверка: `mise x node@26.13.0 -- openspec validate migration-integration-testing --strict`.
- [X] T009 [P] Зафиксировать в том же файле архитектурные принципы: разделение
  ответственности, изоляция, управление ресурсами, ограниченное время,
  достоверность результата, воспроизводимость, диагностируемость,
  минимальная сложность — с примером нарушения на каждый.
  Проверка: `mise x node@26.13.0 -- openspec validate migration-integration-testing --strict`.
- [X] T010 Зафиксировать требованиями: триггер и блокировку слияния
  (`REQ-MIT-001`), состав компонентов (`REQ-MIT-002`), сценарии — чистая
  установка (`REQ-MIT-003`), обновление существующей базы (`REQ-MIT-004`),
  отказ при неверном праве (`REQ-MIT-005`), привилегии ленты синхронизации
  (`REQ-MIT-006`), бакет и его политики (`REQ-MIT-007`), правила корпуса
  (`REQ-MIT-008`), управление процессами (`REQ-MIT-009`), окружение и уборка
  (`REQ-MIT-010`), evidence (`REQ-MIT-011`), принципы как требование
  (`REQ-MIT-012`) — у каждого сценарий «Given/When/Then».
  Проверка: `mise x node@26.13.0 -- openspec validate migration-integration-testing --strict`.

---

## Фаза 3: Технический план и реестр

**Цель**: убрать детали реализации из спецификации и положить их рядом, не
переписывая обоснование решений.

- [X] T011 Написать `openspec/changes/migration-integration-testing/design.md`:
  схема контура, контракт надзора за процессами (владение, предел времени,
  вывод, прерывание, уборка, названные границы контракта), жизненный цикл
  окружения, конвейер evidence, локальный запуск против CI, рассмотренные
  варианты, риск отката.
  Проверка: `mise x node@26.13.0 -- openspec validate --all --json --strict`.
- [X] T012 Записать в `design.md` открытые вопросы: hotfix в `main` не из
  `dev`, первый реальный прогон контура, границы контракта надзора вне
  Linux, устаревшая ссылка на удалённый скрипт в ADR от 2026-12-17.
  Проверка: `mise x node@26.13.0 -- openspec validate --all --json --strict`.
- [X] T013 Зарегистрировать задачу в
  `.specify/issues/migration-integration-testing.yaml`: слаг, дата, ссылки на
  два ADR, перечень документов, которые у задачи действительно есть.
  Проверка: `python3 scripts/openspec-import-all.py --dry-run`.
- [X] T014 Внести контур в индекс покрытия:
  `openspec/specs/MODULE-INDEX.md` — строка `build/migration-integration-testing`.
  Проверка: `python3 scripts/check-doc-dead-refs.py --strict`.

---

## Фаза 4: Проверка

- [X] T015 Проверить структуру всех артефактов:
  `mise x node@26.13.0 -- openspec validate --all --json --strict`.
- [X] T016 Проверить, что ссылки в новых документах живые:
  `python3 scripts/check-doc-dead-refs.py --strict`.
- [X] T017 Проверить, что ссылки на ADR разрешаются:
  `python3 scripts/check-adr-references.py`.
- [X] T018 Проверить форматирование markdown:
  `rumdl check openspec/changes/migration-integration-testing`.
- [X] T019 Проверить, что изменение не задевает архитектурные границы:
  `easement check`.
- [X] T020 Проверить, что ничего кроме документации не изменилось:
  `git diff --stat HEAD~1` — только `openspec/`, `.specify/issues/` и `docs/decisions/`.
- [X] T021 [P] Пометить устаревшую часть ADR от 2026-12-17: баннер
  «Superseded in part» под frontmatter, который называет удалённые гейты
  корпуса и то, что не замечает никто после их удаления.
  Проверка: `python3 scripts/check-doc-dead-refs.py --strict`,
  `python3 scripts/check-adr-references.py`.

---

## Фаза 5: Исправления по итогам ревью PR #3690

- [X] T022 Исправить источник исхода evidence в
  `.github/workflows/supabase-migrations.yml` по REQ-MIT-011. Воспроизвести
  дефект и проверить все исходы и несовпадение ревизии командой
  `python3 -m unittest scripts.tests.test_check_evidence_commit`.
- [X] T023 Согласовать границу гарантий применения миграций в `design.md` и
  ADR от 2026-12-17 и 2026-12-18. Уточнить ссылки на действующие проверки
  в связанных спецификациях.
- [X] T024 Проверить обязательность `Migrations` на `main` через GitHub API.
  `gh api repos/gazon1/sing/branches/main/protection/required_status_checks`
  2026-12-18 вернул `CI gate`, `easement`, `Migrations` и `strict: true`.
- [X] T025 Выполнить локальную верификацию исправлений, включая
  `./gw :integration-tests:test -Pcoverage.enabled=false`,
  `./gw :integration-tests:detekt`, `python3 scripts/check-slow-tests-ran.py --lane merge`
  и `./check.sh`. Интеграционный прогон выполнил 46 тестов без ошибок и
  пропусков, проверка полноты подтвердила 13 slow-классов. Полный локальный
  гейт завершился сообщением `ALL CHECKS PASSED`.

## Фаза 6: Ограниченная распаковка артефакта CLI

- [X] T026 Починить распаковку архива CLI в `integration-tests/build.gradle.kts`:
  предел времени у команды распаковки, вывод в файл вместо канала,
  принудительное завершение команды, которая не уложилась в срок, промежуточная
  директория и отметка артефакта последней. Проверка:
  `./gw :integration-tests:verifySupabaseCliUnpacking`.
- [X] T027 Проверить распаковку задачей `verifySupabaseCliUnpacking`:
  команда, которая не завершается; команда, которая падает; команда, которая
  оставляет часть бинарника; архив без бинарника; архив, который
  распаковывается. Дефект воспроизведён до исправления: без предела времени
  распаковка ждала 10029 мс, а неудачная распаковка оставляла частичный бинарник.
- [X] T028 Дополнить проверку общего исполнителя команд недостающими
  поведенческими проверками: пустой ввод и отсутствие ввода.
  Проверка:
  `./gw :shared:jvmTest --tests com.singularity.todo.core.process.StandardProcessRunnerTest`.
- [X] T029 Согласовать ADR от 2026-12-19, `design.md` и спецификацию с
  реализацией. Проверка: `rumdl check`,
  `python3 scripts/check-doc-dead-refs.py --strict`.

## Вне объёма этого изменения

- Первый реальный прогон контура на pull request `dev` → `main`.

## Фаза 7: Корректировка по итогам ревью PR #3690 (вторая итерация)

- [X] T030 Разрешить конфликты ветки с `dev`: слияние `origin/dev`, четыре
  конфликта — ADR CLI (dev убрал команды `prune` и `validate` вместе со
  скриптами, на которые они опирались; конверсия `version` на
  `StandardProcessRunner` остаётся), реестр гейтов (обе стороны добавляют
  факты — остаются оба текста) и каталог `specs/001-ci-feedback-loop`, который
  dev удалил (удаление побеждает).
- [X] T031 Ограничить условие джобы миграционного лейна полной
  идентичностью источника: имя ветки `dev` И репозиторий `gazon1/sing`.
  Ветка форка с именем `dev` — это не мерж `dev` этого репозитория.
  Проверка: `actionlint .github/workflows/supabase-migrations.yml`.
- [X] T032 Привести `proposal.md` в соответствие с реальным объёмом:
  изменение приносит и описывает контур, а не только описывает его.
  Проверка: `mise x node@26.13.0 -- openspec validate --all --json --strict`.
- [X] T033 Записать в ADR от 2026-12-18 и в `docs/architecture/ci.md`
  последовательность первоначального включения гейта и проверенные факты:
  обязательный контекст `Migrations` на `main` есть
  (`gh api repos/gazon1/sing/branches/main/protection`), rulesets нет, workflow
  приходит в дерево PR вместе с веткой (доказательство — `pr-title.yml`,
  PR #3674), и до первого наблюдаемого прогона гейт настроен, а не доказан.
- [X] T034 Воспроизвести гонку отсоединённого потомка и починить её:
  потомок, который ушёл и из сессии, и из наблюдавшегося дерева, находится по
  pipe'у, который он держит, и освобождается; факт освобождения попадает в
  примечание результата. Граница контракта сужена и названа в ADR от
  2026-12-19, в `design.md` и в спецификации.
  Проверка: `./gw :integration-tests:test --tests
  com.singularity.todo.integration.LinuxProcessGroupTest`.
- [X] T035 Дополнить проверки общего исполнителя команд недостающими
  поведенческими проверками: объединение потоков, точное число отброшенных
  байтов, ограниченный поток ошибок при продолжающемся stdout, исходная
  причина таймаута. Проверка:
  `./gw :shared:jvmTest --tests com.singularity.todo.core.process.StandardProcessRunnerTest`.

## Фаза 8: Ограниченное скачивание артефакта CLI

- [X] T036 Ограничить скачивание архива CLI в
  `integration-tests/gradle/supabase-cli.gradle.kts`: предел времени на
  установление соединения и предел времени на чтение данных, загрузка во
  временный файл в staging-каталоге, проверка SHA-256 временного файла до
  публикации, перенос в целевое место только после проверки, удаление
  временного файла при любом исходе, отметка артефакта — последней.
  Проверка: `./gw :integration-tests:verifySupabaseCliFetching`.
- [X] T037 Проверить скачивание задачей `verifySupabaseCliFetching`: архив
  приходит целиком; архив не тот, что закреплён; архив предыдущего прогона
  переживает неудачную загрузку; сервер принимает соединение и молчит; сервер
  отдаёт половину архива; соединение не устанавливается; отметка артефакта не
  тронута; повторная загрузка после неудачи проходит. Серверы проверки —
  loopback, внешняя сеть не используется.
- [X] T038 Согласовать документацию изменения: фаза 8 в `tasks.md`, границы
  гарантий в ADR от 2026-12-19.
