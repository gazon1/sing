# spec-kit Guide — Workflow Automation for Singularity Todo

> spec-kit is the **primary** workflow engine for this project. It automates multi-step
> change processes: proposal → specs → design → ADR → tasks → implementation → verification.

---

## Архитектура

```
┌─────────────────────────────────────────────────────────────────┐
│                     AI Agent / Human                            │
│                                                                   │
│   Chat: /speckit-specify  /speckit-plan  /speckit-implement …  │
│   Terminal: specify workflow run openspec-change --input …      │
└──────────┬──────────────────────────────────┬──────────────────┘
           │                                  │
           ▼                                  ▼
┌──────────────────────┐           ┌─────────────────────────────┐
│  .specify/issues/    │           │   hooks (extensions.yml)    │
│  issue records        │◄──────────│   singularity-adr validate   │
│  (AI-регистратура)   │           │   refresh-decisions-digest   │
└──────────┬──────────┘           └─────────────────────────────┘
           │
           │ references
           ▼
┌──────────────────────────────────────────────────────────────────┐
│                     openspec/changes/                              │
│  proposal.md · design.md · adr.md · tasks.md · specs/            │
│                                                                   │
│  ADR-файлы НЕ здесь — они в docs/decisions/YYYY-MM-DD-<slug>.md  │
└──────────────────────────────────────────────────────────────────┘
```

**Ключевое:**

- **AI-интеграция:** `mcode` (MiniMax Code CLI) — slash-команды живут в `.minimax/skills/`
- **invoke_separator:** `-` (дефис) — `/speckit-specify`, `/speckit-plan`, etc.
- **Issue registry** (`.specify/issues/`) — **регистратура для AI-агентов**, не хранилище документов
- **OpenSpec документы** остаются в `openspec/changes/<slug>/` — никуда не перемещаются
- **ADR-файлы** — в `docs/decisions/YYYY-MM-DD-<slug>.md`
- **Hooks** — автоматически валидируют ADR-корпус и обновляют DIGEST после implement

---

## Когда что использовать

### skip workflow — direct implementation (НЕ открывать spec-kit)

Эти ситуации **не требуют** spec-kit workflow. Решения уже приняты — просто делай:

| Ситуация | Почему не нужен spec-kit |
|---|---|
| Багфикс | Понятно что чинить, спеки нет |
| Тесты | Регрессия, поведение не меняется |
| Dep update | Версия библиотеки, решения нет |
| Рефакторинг без контракта | Код换个写法, семантика та же |
| Документация | Контент, не поведение |
| Реализация готовых GH issues | Уже продумано, решения приняты — просто делай |

### spec-kit workflow — для неизвестных решений

workflow имеет смысл когда **ты или стейкхолдер не знаете «как»** — нужно пройти от «хочу X» через alternatives к решению:

| Ситуация | Workflow | Почему нужен |
|---|---|---|
| Новая фича с поведенческими изменениями | `openspec-change` | Неочевидные альтернанативы и trade-offs |
| Архитектурное изменение | `openspec-change` | Важен ADR-трек для записи решений |
| Изменение контракта между компонентами | `openspec-change` | Нужно document rationale |
| Рефакторинг с новым ADR | `adr-create` | Только запись решения, без полного spec |
| Внутренняя state machine, корутины, отмена | `engineering-sdd` | Поведение зависит от последовательности событий — нужна явная модель переходов и контрпримеры |
| Диагностика зависаний, гонок, нестабильных тестов | `engineering-sdd` | Нужно отделить факты от гипотез и спроектировать наблюдаемость |
| Синхронизация, очереди, повторы операций | `engineering-sdd` | Конкурентность и восстановление не описываются user stories |
| CI-прогон без вопросов | `adr-ci` | В CI/CD джобе |
| Несколько ADR из CSV | `adr-batch` | Bulk-миграция |
| Спека уже есть в `openspec/specs/` | `openspec-change` с `has_existing_spec=true` | calendar-sync |
| Анализ консистентности | `/speckit.analyze` | Чат-команда |

---

## Slash-команды (в чате с агентом)

Все начинаются с `/`. Работают в любой точке диалога.

| Команда | Фаза | Что делает |
|---|---|---|
| `/speckit-specify` | Requirements | Определить требования и user stories |
| `/speckit-plan` | Design | Создать технический план |
| `/speckit-tasks` | Tasks | Сгенерировать список задач |
| `/speckit-implement` | Implementation | Выполнить задачи из tasks.md |
| `/speckit-converge` | Verification | Проверить реализацию против спеки |
| `/speckit-checklist` | Gate | Quality gate — чеклист требований |
| `/speckit-analyze` | Any | Кросс-артефактная проверка консистентности |

> **Примечание:** команды используют `-` (дефис) как разделитель, а не `.` — это настроено в `integration.json` для `mcode`.

Это **bundled commands** — идут из коробки spec-kit, не требуют аргументов.

---

## Полные workflows (терминал)

### openspec-change — полный цикл

```bash
specify workflow run openspec-change \
  --input slug=my-feature,title="My Feature",has_existing_spec=false
```

**Параметры:**

| Параметр | Обязательный | Описание |
|---|---|---|
| `slug` | ✅ | Идентификатор (kebab-case, уникальный) |
| `title` | ✅ | Человеческое название |
| `has_existing_spec` | ❌ | `true` если spec уже лежит в `openspec/specs/<slug>/` |
| `ci_mode` | ❌ | `true` — пропускает интерактивные вопросы |

**Фазы и гейты:**

```
1. proposal   ── [gate: review] ──►
2. specs      ── [gate: review] ──►
3. design     ── [gate: review] ──►
4. adr        ── [gate: singularity-adr validate] ──►
5. tasks      ── [gate: singularity-adr validate] ──►
6. implement  ── [gate: singularity-adr validate + refresh DIGEST] ──►
7. converge   ── [final review]
```

После каждого `implement` автоматически:

1. `singularity-adr validate` — валидирует корпус ADR
2. `python3 scripts/refresh-decisions-digest.py` — обновляет DIGEST.md

---

### adr-create — только ADR

Для рефакторингов и архитектурных изменений без полного цикла spec → design.

```bash
specify workflow run adr-create \
  --input slug=koin-4-migration,title="Koin 4.x migration"
```

Гейт после создания ADR: `singularity-adr validate`.

---

### adr-ci — CI-валидация

Без интерактивных вопросов. Выходит с кодом 0/1.

```bash
specify workflow run adr-ci --input ci_mode=true
```

Проверяет:

- Корпус ADR валиден (`singularity-adr validate`)
- Реестр issue консистентен

---

### adr-batch — несколько ADR

```bash
# dry-run — посмотреть план
specify workflow run adr-batch --input csv_path=./adr-batch.csv,dry_run=true

# реальный запуск
specify workflow run adr-batch --input csv_path=./adr-batch.csv,dry_run=false
```

CSV-формат:

```csv
slug,title,tags
koin-4-migration,Koin 4.x migration,di,koin
room-3-migration,Room 3 migration,database,room
```

---

## Issue Registry

**Расположение:** `.specify/issues/<slug>.yaml`
**Формат:** одна запись на change

```yaml
---
version: '1.0'
type: openspec-change          # или adr-only
slug: add-log-export
date: 2026-09-15
title: add-log-export
status: accepted               # proposed | accepted | implemented | rejected
change_type: active            # active | archived | stub
speckit_imported: true
adr_refs: []                  # ссылки на ADR в docs/decisions/
tags: []
documents:                    # пути к OpenSpec-документам
  proposal: .../proposal.md
  design:    .../design.md
  adr:       .../adr.md
  tasks:     .../tasks.md
  specs_dir: .../specs/
is_stub: false                # true если нет полного набора документов
openspec_path: ...            # исходный каталог в openspec/changes/
```

**Статусы:**

| Status | Значение |
|---|---|
| `proposed` | В работе, ещё не принято |
| `accepted` | Принято, в процессе или выполнено |
| `rejected` | Отклонено |
| `implemented` | Полностью завершено |

**change_type:**

| type | Значение |
|---|---|
| `active` | Есть документы в `openspec/changes/` |
| `archived` | В `openspec/changes/.archived/` |
| `stub` | Только slug-каталог, документов нет |

---

## Bulk import

Импортирует все 633 OpenSpec change в registry.

```bash
# dry-run — показать что будет
python3 scripts/openspec-import-all.py --dry-run

# реальный импорт (idempotent)
python3 scripts/openspec-import-all.py --replace
```

При импорте:

- Для каждого `<slug>` в `openspec/changes/` создаётся/обновляется `.specify/issues/<slug>.yaml`
- Статус и `is_stub` определяются по фактическому наличию документов
- `--replace` обновляет существующие записи, `--dry-run` только показывает план

---

## Hooks (автоматизация через extensions.yml)

```yaml
hooks:
  after_tasks:
    - singularity-adr validate          # после генерации tasks
  before_implement:
    - singularity-adr validate         # перед implement
  after_implement:
    - singularity-adr validate         # после implement
    - python3 scripts/refresh-decisions-digest.py  # обновить DIGEST.md
```

Все hooks **optional=false** кроме `refresh-digest`.

---

## CI/CD интеграция

### Где прописано

- `.github/workflows/ci.yml`, джоба `static` — гейт корпуса ADR живёт
  шагом `adr status vocabulary holds` (`python3 scripts/check_adr_status.py`).
  Отдельной джобы `adr-gate` в CI больше нет: она требовала Gradle-сборки
  `:adr-cli` и глобального npm-пакета `openspec`, и падала на установке
  инструментов, а не на корпусе. Решение —
  `docs/decisions/2026-12-15-the-adr-gate-runs-as-a-python-step.md`.
- Гейты — шаги джобы `static` в `.github/workflows/ci.yml` (каждый гейт —
  отдельный шаг) и шаги `gate: …` в `hk.pkl`. Реестра нет: корпус ADR
  проверяет джоба `static`, корпус OpenSpec — её же шаг `Speckit validate`.

### Гейты ADR (в ci.yml)

| Гейт | Триггер | Что делает |
|---|---|---|
| `adr status vocabulary holds` | push/PR с ADR-путями либо `main` | словарь статусов, возраст `open`, осиротевший `superseded-by` |
| `Speckit validate` | push/PR с OpenSpec-путями либо `main` | строгая валидация корпуса OpenSpec |

Джоба `spec-create` в CI больше нет: он запускал `openspec-change` — воркфлоу с
тремя шагами-approvals, которые ждут человека, — не мог дойти до конца без
TTY, а его ошибку глотал `|| echo`. Создание change остаётся локальным шагом
воркфлоу `openspec-change`; решение — в
`docs/decisions/2026-11-09-ci-does-not-create-openspec-changes.md`.

### Гейты

Гейт объявляется дважды, вручную: шаг в джобе `static` в
`.github/workflows/ci.yml` и шаг `gate: <имя>` в `hk.pkl`. Никакого реестра и
ничего генерируемого — порядок объявления описан в
`docs/architecture/registering-a-gate.md`.

---

## Конституция

`.specify/constitutions/singularity-todo.md` — принципы проекта для spec-kit:

- Когда использовать `openspec-change` vs `adr-create`
- Когда skip workflow (багфикс, dep update, doc-only)
- Роль issue registry как AI-регистратуры
- Правила поведения при конфликтах ADR

---

## Быстрый старт для новой фичи

### 1. Чат с агентом

```
/speckit.specify
> Нужна фича X
```

Агент задаст уточняющие вопросы, создаст proposal.

### 2. План и задачи

```
/speckit.plan
> После spec в openspec/changes/my-feature/

/speckit.tasks
> После design в openspec/changes/my-feature/
```

### 3. Реализация

```
/speckit.implement
> После tasks.md в openspec/changes/my-feature/
```

Агент итеритивно выполняет задачи. После каждого implement срабатывает hook:
`singularity-adr validate` + `refresh-digest`.

### 4. Верификация

```
/speckit.converge
> Проверить что реализация соответствует spec
```

---

## Быстрый старт для ADR-only

### 1. Терминал

```bash
specify workflow run adr-create \
  --input slug=refactor-auth,title="Refactor Auth",ci_mode=false
```

Workflow создаст:

- `docs/decisions/YYYY-MM-DD-refactor-auth.md`
- `.specify/issues/refactor-auth.yaml`

### 2. Чат

Агент напишет ADR, задаст вопросы. После завершения:

- Hook: `singularity-adr validate`
- Hook: `refresh-digest`

---

## Быстрый старт для внутреннего инженерного изменения

Полное описание — [`docs/engineering-sdd.md`](engineering-sdd.md).

### 1. Терминал

```bash
specify workflow info engineering-sdd      # валидация + граф шагов, ничего не запускает

specify workflow run engineering-sdd \
  --input slug=fix-countdown-reentrancy \
  --input title="CountdownStateMachine re-entrancy" \
  --input request="The countdown silently cancels when the undo slot advances" \
  --input depth=deep \
  --input implement=false
```

**Параметры:**

| Параметр | Обязательный | Описание |
|---|---|---|
| `slug` | ✅ | kebab-case, `^[a-z0-9]+(-[a-z0-9]+)*$` — становится сегментом пути |
| `title` | ✅ | Короткое название |
| `request` | ✅ | Инженерная проблема своими словами |
| `depth` | ❌ | `quick` \| `standard` \| `deep` — **глубина документации, не корректности** |
| `implement` | ❌ | `false` — остановиться после плана, код не писать |
| `run_tests` | ❌ | `false` — тесты не запускать, всё записать как `NOT_RUN` |

**Фазы и гейты:**

```
1. explore        ──► 2. specify ──► 3. model ──► 4. verify-design
                                                    │
                                        [gate: review-spec]  ← «что должно быть истинным»
                                                    │
                                              5. plan
                                                    │
                                        [gate: review-plan]  ← «как это строим»
                                                    │
                                   if implement: 6. implement → 7. verify → 8. converge
                                                    │
                                      9. assert-artifacts → next-steps → git-status
```

Артефакты в `openspec/changes/<slug>/`: `investigation.md`, `spec.md`, `model.md`,
`verification.md`, `design.md`, `tasks.md`, `results.md`.

`model.md` обязан содержать **либо** таблицу переходов, **либо** раздел `## Not applicable` с
конкретным обоснованием. Выдуманная state machine хуже честного «модель не нужна».

`spec.md` привязывает каждый `AC-NN` к **имени теста** (`TestClass::testFunction`) — это делает
связку проверяемой, а не декларативной.

### 2. Триггер безопасности при правке workflow

Spec Kit раскрывает `{{ ... }}` в шаге `shell`, а затем выполняет результат с `shell=True`.
Любой пользовательский текст внутри блока `run:` **выполняется как shell**.

```yaml
# НЕЛЬЗЯ
run: |
  DIR="openspec/changes/{{ inputs.slug }}"   # slug со значением $(id) выполнится
```

`engineering-sdd` поэтому интерполирует `slug`/`title`/`request` **только** в `args` шагов типа
`command` (один argv-элемент, без shell), `depth` ограничен через `enum`, а `assert-artifacts` не
интерполирует ничего — он находит каталог сам и перепроверяет slug регуляркой до построения пути.

Дополнительно: `condition:` без `{{ }}` молча всегда истинно — движок не вычисляет голое выражение.

> ⚠️ **Существующие `openspec-change`, `adr-create` и `adr-batch` делают ровно наоборот**: свободный
> текст попадает в `run:`-блоки, включая неэкранированные heredoc'ы. Это отдельная задача на
> исправление; здесь зафиксировано, чтобы проблема не воспроизводилась в новых workflow.

---

## Файлы и каталоги

```
.specify/
  issues/                 # 633 записи — реестр для AI
    <slug>.yaml           # одна запись на change
  workflows/
    adr-create/           # локальный workflow
    adr-batch/
    adr-ci/
    openspec-change/      # полный 7-фазный workflow
    engineering-sdd/      # внутренние изменения: state machines, корутины, диагностика
  extensions.yml          # hooks для валидации
  constitutions/
    singularity-todo.md   # принципы проекта
  templates/              # шаблоны документов
  commands/               # slash-команды для чата

openspec/
  changes/                # документы всех changes
    <slug>/
      proposal.md
      design.md
      adr.md
      tasks.md
      specs/
    .archived/            # архивные changes
  specs/                  # capability specs

docs/decisions/           # ADR-файлы (НЕ в openspec/)
  YYYY-MM-DD-<slug>.md

scripts/
  openspec-import-all.py  # bulk import в registry
  check-speckit-issue-registry.py  # advisory gate
   refresh-decisions-digest.py   # обновление DIGEST
```

---

## Отладка

```bash
# Посмотреть все зарегистрированные workflows
specify workflow list

# Посмотреть статус конкретного issue
cat .specify/issues/<slug>.yaml

# Валидировать ADR корпус вручную
singularity-adr validate

# Проверить registry на консистентность
python3 scripts/check-speckit-issue-registry.py

# Посмотреть последние runs workflows
ls .specify/runs/
```
