# Implementation Plan: Релизная система Singularity Todo

**Branch**: `017-release-pipeline` | **Date**: 2026-12-18 | **Spec**: `spec.md` (feature specification)

**Input**: Feature specification from `/specs/017-release-pipeline/spec.md`

## Summary

Спецификация описывает релизную систему как требования, а не как пересказ кода.
Поэтому реализация этой «фичи» — это не новый код конвейера, а:

1. закрытие требований, помеченных в спецификации как **не реализованные** или
   **открытые** (проверка подписи MSI после подписания, реестр исторических
   тегов, документированный способ отключить автоматический релиз);
2. фиксация доказуемого соответствия «требование → где живёт → чем
   проверяется» (реестр соответствия), чтобы «действует» не оставалось
   недоказанным словом;
3. вводная часть для нового участника команды: спецификация и её место в
   существующей документации.

Архитектура конвейера не меняется: `semantic-release` остаётся единственным
владельцем версии, `ci-gate` — единственным владельцем CI-вердикта,
`.releaserc.json` — единственным местом release policy,
`scripts/release/release-versions.sh` — единственным местом платформенных
версий.

## Technical Context

**Language/Version**: YAML (GitHub Actions), Bash (`shellcheck`-чистый), Python 3
(stdlib + `pyyaml`, `click` — уже в `scripts/src`), Node 20 + `semantic-release`
(версия зафиксирована в `package-lock.json`).

**Primary Dependencies**: без новых. Используются уже установленные
`semantic-release`, `commitlint`, `apksigner`/`aapt2` (build-tools), `signtool`
/`osslsigncode` (windows-2025 runner), `apk`, `dpkg`, `rpm`, `dnf`.

**Storage**: Git-теги, GitHub Releases, `gh-pages` (дерево DNF-репозитория),
`config/docs/releases-snapshot.json` (инвентарь релизов).

**Testing**: `python3 -m unittest` (`scripts/tests/test_release_policy.py`,
`test_semantic_release_workflow.py`, `test_release_update_channels.py`,
`test_release_versions.py`, `test_pr_title_check.py`, `test_check_release_tags.py`),
`actionlint` для workflow, `rumdl` для markdown, `singularity-adr validate` для
решений.

**Target Platform**: GitHub Actions; Android + JVM Desktop — другие платформы
не публикуются.

**Project Type**: существующий KMP-монорепозиторий; релизный конвейер —
GitHub Actions поверх Gradle/Compose Multiplatform.

**Performance Goals**: не применимо — конвейер идёт один раз на релиз.

**Constraints**: не расширять `permissions`; production-секреты только в
production-окружениях (`android-signing`, `windows-signing`, `production`);

ручной запуск не получает production-доступ; существующие публичные форматы
APK/MSI/DEB/RPM и каналы обновления не меняются; `package-lock.json` не
меняется.

> Обновление 2026-12-19 (задача T029): состав релиза изменён — MSI и
> окружение `windows-signing` из конвейера убраны, публикуются APK/DEB/RPM
> (ADR `docs/decisions/2026-12-19-the-release-ships-no-windows-installer.md`).
> Остальные ограничения раздела остаются в силе.

**Scale/Scope**: 12 исторических тегов (`v0.1.0` … `v0.2.3-rc.7`), 3 опубликованных
релиза в снимке, 1 автоматический релиз как цель ближайшего шага.

## Constitution Check

| Принцип | Как учтён | Гейт |
|---|---|---|
| I. KMP Architecture | затронуты только Android + JVM Desktop | `easement check` |
| II. ADR Before Code | новое архитектурное решение не вносится; если репетиция или проверка подписи MSI потребует нового решения — отдельная ADR | `singularity-adr validate` |
| III. Validate Early and Often | каждый шаг закрывается гейтом репозитория | `singularity-adr validate`, `rumdl check` |
| IV. Immutable Historical Record | теги и опубликованные релизы не меняются; реестр только читает и фиксирует | `scripts/tests/test_check_release_tags.py` |
| V. CI Gates | правки workflow-файлов идут через существующие гейты CI | `actionlint`, `python3 -m unittest scripts.tests.test_release_*` |
| VI–VIII | не затронуты (UI, DI, OpenSpec) | — |
| IX. Acceptance Scenario Runs the Production Path | каждая закрываемая дыра проверяется на боевом пути конвейера, а не только в тесте | `scripts/tests/test_release_update_channels.py` |

Планируемая структура не нарушает конституцию: новые файлы — только
документация и тесты, новых зависимостей нет.

## Project Structure

### Documentation (this feature)

```text
specs/017-release-pipeline/
├── spec.md              # требования (создано на шаге specify)
├── plan.md              # этот файл
├── checklists/
│   └── requirements.md  # чек-лист качества спецификации
└── tasks.md             # этот список задач
```

### Source Code (repository root)

```text
.github/workflows/
├── ci.yml                # ci-gate — единственный вердикт CI
├── semantic-release.yml  # владелец версии, тега и release notes
└── release.yml           # сборка, подпись, проверка, публикация
.releaserc.json          # единственная release policy
scripts/
├── release/
│   ├── release-versions.sh          # платформенные версии и versionCode
│   ├── wait-for-release-draft.sh    # ограниченное ожидание черновика
│   └── install-and-smoke-msi.ps1    # установка и запуск MSI
├── check-release-tags.py            # гейт самосогласованности релизов
└── tests/
    ├── test_release_policy.py
    ├── test_semantic_release_workflow.py
    ├── test_release_update_channels.py
    ├── test_release_versions.py
    └── test_check_release_tags.py
config/docs/releases-snapshot.json    # инвентарь опубликованных релизов
docs/how-to/release.md               # операторская инструкция
```

**Structure Decision**: структура конвейера не меняется. Реализация фичи
добавляет реестр соответствия и проверку подписи MSI в уже существующие
файлы; новых компонентов нет.

## Complexity Tracking

Нарушений конституции нет — таблица не заполняется.
