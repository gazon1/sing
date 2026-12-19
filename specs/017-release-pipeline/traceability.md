# Реестр соответствия: требование → код → проверка

Реестр отвечает на один вопрос: **чем доказано** каждое требование
`specs/017-release-pipeline/spec.md`. Слово «действует» в спецификации не
остаётся недоказанным — рядом с ним стоит файл, который это делает, и тест,
который это проверяет.

- Статус берётся из спецификации и обязан совпадать с ней.
- «Где реализовано» — файл репозитория, который делает требование.
- «Чем проверяется» — существующий тест: `файл::имя_теста`.
- Требование со статусом не «действует» обязано иметь issue и признак
  закрытия в разделе «Открытые требования» (SC-007).

Файл проверяется тестом `scripts/tests/test_release_specification.py`:
соответствие реестра спецификации, существование указанных файлов и тестов,
наличие issue и признака закрытия у незакрытых требований.

## Требования

| Требование | Что это значит | Где реализовано | Чем проверяется | Статус |
|---|---|---|---|---|
| FR-001 | Ровно один компонент выбирает версию, создаёт тег, пишет notes и черновик | `.releaserc.json`; `.github/workflows/semantic-release.yml` | `scripts/tests/test_release_policy.py::test_the_release_rules_have_one_home`; `scripts/tests/test_semantic_release_workflow.py::test_the_release_step_is_the_only_thing_that_publishes` | действует |
| FR-002 | Никакой другой компонент не вычисляет версию | `scripts/release/release-versions.sh` | `scripts/tests/test_release_policy.py::test_the_release_rules_have_one_home` | действует |
| FR-003 | Политика описана в одном месте и применяется реальным инструментом | `.releaserc.json` | `scripts/tests/test_release_policy.py::test_the_release_rules_are_the_documented_ones` | действует |
| FR-004 | Решение считается из коммитов после последнего релиза; повтор того же коммита не выделяет версию | `.github/workflows/semantic-release.yml` | `scripts/tests/test_release_policy.py::test_a_retry_of_the_same_commit_does_not_allocate_another_version` | действует |
| FR-005 | Тег, черновик и опубликованный релиз — разные сущности | `.releaserc.json` | `scripts/tests/test_release_policy.py::test_the_release_is_a_draft` | действует |
| FR-006 | У каждого компонента одна ответственность, дублирования нет | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_each_signing_credential_has_an_environment_of_its_own` | действует |
| FR-007 | Проверка версии Android-файла не становится вторым источником SemVer | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_android_identity_is_read_from_the_apk` | действует |
| FR-008 | Публикация не начинается до проверок и полного набора файлов | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_the_release_is_published_only_after_the_repository_deploy` | действует |
| FR-009 | Черновик создаёт владелец версии, публикатор прикрепляет к нему файлы | `.github/workflows/semantic-release.yml`; `.github/workflows/release.yml` | `scripts/tests/test_semantic_release_workflow.py::test_the_publisher_never_creates_the_draft` | действует |
| FR-010 | Публикатор не создаёт, не удаляет и не переписывает черновик | `.github/workflows/release.yml` | `scripts/tests/test_semantic_release_workflow.py::test_the_publisher_still_never_creates_or_deletes_a_release` | действует |
| FR-011 | Публикатор ждёт черновик с ограничением по времени; отсутствие — отказ | `scripts/release/wait-for-release-draft.sh` | `scripts/tests/test_semantic_release_workflow.py::test_a_draft_that_does_not_appear_stops_the_publication` | действует |
| FR-012 | Неотличимая от отсутствия черновика ошибка API приводит к отказу | `scripts/release/wait-for-release-draft.sh` | `scripts/tests/test_semantic_release_workflow.py::test_an_api_that_cannot_answer_stops_the_publication` | действует |
| FR-013 | Файл считается проверенным по полному списку признаков | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_the_release_is_published_only_after_the_repository_deploy`; `scripts/tests/test_release_update_channels.py::test_android_identity_is_read_from_the_apk`; `scripts/tests/test_release_update_channels.py::test_the_publish_refuses_an_incomplete_or_unverified_file_set` | действует |
| FR-014 | Файл читается тем инструментом, который его создал | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_android_identity_is_read_from_the_apk` | действует |
| FR-015 | Набор прикреплённых файлов сверяется с собранными, суммы проверяются после загрузки | `.github/workflows/release.yml`; `scripts/check-release-tags.py` | `scripts/tests/test_check_release_tags.py::test_consistent_release_passes`; `scripts/tests/test_check_release_tags.py::test_artifact_without_a_checksum_is_a_finding` | действует |
| FR-016 | Файл чужой версии не прикрепляется | `scripts/check-release-tags.py` | `scripts/tests/test_check_release_tags.py::test_manifest_with_wrong_version_is_a_finding` | действует |
| FR-017 | SemVer — общая версия, платформенные значения выводятся из неё | `scripts/release/release-versions.sh` | `scripts/tests/test_release_versions.py::test_a_stable_version_maps_to_itself` | действует |
| FR-018 | Платформенные ограничения не меняют SemVer | `scripts/release/release-versions.sh` | `scripts/tests/test_release_versions.py::test_a_prerelease_keeps_its_suffix_for_msi_and_uses_a_tilde_for_linux` | действует |
| FR-019 | Идентификатор обновления Android строго растёт и повторяем для одного коммита | `scripts/release/release-versions.sh` | `scripts/tests/test_release_versions.py::test_the_same_commit_always_gets_the_same_code`; `scripts/tests/test_release_versions.py::test_a_later_commit_gets_a_higher_code` | действует |
| FR-020 | Переход «кандидат → стабильная» на одном коммите поддержан | `scripts/release/release-versions.sh` | `scripts/tests/test_release_versions.py::test_a_prerelease_and_its_final_version_may_share_a_commit`; `scripts/tests/test_release_versions.py::test_a_prerelease_and_its_final_version_from_one_commit_share_the_code` | действует |
| FR-021 | Версия — строгий SemVer 2.0.0 без метаданных | `scripts/release/release-versions.sh` | `scripts/tests/test_release_versions.py::test_a_version_that_is_not_strict_semver_is_refused`; `scripts/tests/test_release_versions.py::test_build_metadata_is_refused_outright` | действует |
| FR-022 | Тип коммита определяет размер версии, `revert` не выпускается | `.releaserc.json` | `scripts/tests/test_release_policy.py::test_the_release_rules_are_the_documented_ones`; `scripts/tests/test_release_policy.py::test_a_revert_commit_produces_no_release` | действует |
| FR-023 | Заголовок pull request проверяется существующим линтером | `.github/workflows/ci.yml` | `scripts/tests/test_pr_title_check.py::test_it_lints_the_title_and_not_the_commits` | действует |
| FR-024 | Проверка заголовка не вычисляет версию | `.github/workflows/ci.yml` | `scripts/tests/test_pr_title_check.py::test_the_title_is_linted_in_one_place_only` | действует |
| FR-025 | Проверка заголовка входит в обязательный вердикт слияния | `.github/workflows/ci.yml` | `scripts/tests/test_pr_title_check.py::test_the_gate_waits_for_the_title_check`; `scripts/tests/test_pr_title_check.py::test_the_policy_never_forgives_a_skipped_title_check_on_a_pull_request` | действует |
| FR-026 | Минимальные права, только нужные секреты | `.github/workflows/semantic-release.yml`; `.github/workflows/release.yml` | `scripts/tests/test_semantic_release_workflow.py::test_the_workflow_asks_for_no_permission_to_read_workflow_runs`; `scripts/tests/test_release_update_channels.py::test_a_secret_reaches_a_step_only_through_its_environment` | действует |
| FR-027 | Обычный CI не получает полномочий production-релиза | `.github/workflows/ci.yml` | `scripts/tests/test_semantic_release_workflow.py::test_the_caller_decides_whether_the_release_is_published` | действует |
| FR-028 | Публикует только назначенный workflow, в окружении `production` | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_only_the_job_that_signs_names_a_signing_environment`; `scripts/tests/test_release_update_channels.py::test_no_build_job_reaches_the_publishing_environment` | действует |
| FR-029 | Ручной запуск ничего не публикует и не читает production-секреты | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_a_manual_run_reads_no_signing_credential`; `scripts/tests/test_release_update_channels.py::test_a_manual_run_cannot_publish` | действует |
| FR-030 | Право создавать тег принадлежит только автоматизации релиза | `docs/how-to/release.md` | `scripts/tests/test_release_policy.py::test_the_release_rules_have_one_home` | открыто |
| FR-031 | Права в workflow — граница только вместе с тем, что шаг исполняет | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_the_manual_android_build_never_receives_the_keystore`; `scripts/tests/test_release_update_channels.py::test_a_manual_run_reads_no_signing_credential` | действует |
| FR-032 | Повторный запуск не создаёт второй релиз и не публикует неполный набор | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_the_release_is_published_only_after_the_repository_deploy`; `scripts/tests/test_semantic_release_workflow.py::test_a_retry_of_the_same_commit_does_not_release_twice` | действует |
| FR-033 | Повторный запуск меняет только собственные файлы того же тега | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_the_release_is_published_only_after_the_repository_deploy` | действует |
| FR-034 | Ошибка оставляет релиз черновиком, репозиторий пакетов откатывается | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_production_failure_restores_the_saved_tree_before_the_release_is_published`; `scripts/tests/test_release_update_channels.py::test_rollback_is_verified_over_https` | действует |
| FR-035 | Восстановление идемпотентно | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_the_release_is_published_only_after_the_repository_deploy` | действует |
| FR-036 | Восстановление, невыполнимое повторным запуском, описано и требует оператора | `docs/how-to/release.md` | `scripts/tests/test_release_update_channels.py::test_android_and_desktop_paths_are_documented` | частично |
| FR-037 | Инвентаризация исторических тегов проведена | `config/docs/releases-snapshot.json`; `scripts/check-release-tags.py` | `scripts/tests/test_check_release_tags.py::test_every_tag_of_the_history_is_described_with_a_state`; `scripts/tests/test_check_release_tags.py::test_the_committed_snapshot_passes_against_the_real_history` | действует |
| FR-038 | База первого автоматического релиза подтверждена, а не предположена | `docs/how-to/release.md` | `scripts/tests/test_release_policy.py::test_the_previous_release_is_the_highest_stable_tag`; `scripts/tests/test_release_policy.py::test_the_first_automatic_version_is_above_every_published_version` | действует |
| FR-039 | Неподтверждённый тег не становится базой молча | `scripts/check-release-tags.py`; `config/docs/releases-snapshot.json` | `scripts/tests/test_check_release_tags.py::test_a_tag_the_snapshot_does_not_describe_is_a_finding`; `scripts/tests/test_release_policy.py::test_the_snapshot_cannot_invent_history` | действует |
| FR-040 | Существующие опубликованные теги и релизы неизменны | `scripts/check-release-tags.py` | `scripts/tests/test_release_policy.py::test_every_historical_tag_is_still_there`; `scripts/tests/test_release_policy.py::test_every_historical_tag_points_into_main` | действует |
| FR-041 | Документированный способ отключить автоматический релиз | `docs/how-to/release.md` | `scripts/tests/test_release_update_channels.py::test_the_document_says_how_to_turn_the_automation_off` | действует |
| FR-042 | Релиз не содержит артефакт, который нельзя подписать | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_the_release_ships_no_windows_installer` | действует |
| FR-043 | Устаревший релиз не публикуется; актуальность переспрашивается на контрольных точках, отказ после promotion откатывает production | `.github/workflows/release.yml` | `scripts/tests/test_release_update_channels.py::test_a_release_that_a_newer_release_superseded_is_refused`; `scripts/tests/test_release_update_channels.py::test_a_superseded_release_rolls_the_production_repository_back`; `scripts/tests/test_release_update_channels.py::test_both_checkpoints_ask_the_question_and_both_refuse` | действует |

## Открытые требования

Каждое требование, которое ещё не «действует», имеет issue и признак
закрытия — наблюдаемый факт, а не намерение (SC-007).

- **FR-030** — issue #3640 — признак закрытия: `gh api repos/gazon1/sing/rulesets` показывает правило, разрешающее `v*` только установке release App; ручной тег отклоняется сервером GitHub.
- **FR-036** — issue #3640 — признак закрытия: в `docs/how-to/release.md` описана репетиция восстановления, а журнал репетиции приложен к issue с указанием тега, на котором она шла.

## Противоречия между документацией, кодом и issues

| Что | Противоречие | Где разрешается |
|---|---|---|
| Зафиксированная версия первого автоматического релиза `0.3.0` | число измерено на коммите от 2026-12-17 и описывает состояние на тот день, а не обещание | FR-038, T019 в `specs/017-release-pipeline/tasks.md` |
| Родительский issue #3584 | предлагает собственную политику меток `release:major/minor/patch`; принятая архитектура отвергла её в пользу Conventional Commits | T022 в `specs/017-release-pipeline/tasks.md` |
| #3648 (замена агрегации CI) | описанная работа выполнена (агрегатор используется, имя проверки стабильно), issue остаётся открытым | T028 в `specs/017-release-pipeline/tasks.md` |
| #3636, #3637, #3638, #3578 | работа по этим issue выполнена в PR #3674, но issue остаются открытыми: их чек-листы требуют внешних действий (правило тегов, release App, репетиция) | T028 в `specs/017-release-pipeline/tasks.md` |
| #3639 | работа выполнена целиком и не требует внешних действий — issue закрыт комментарием с разбором чек-листа | T028 в `specs/017-release-pipeline/tasks.md` |
| ~~`config/docs/releases-snapshot.json`~~ | закрыто: снимок описывает все двенадцать тегов истории с явным состоянием, гейт отказывает на неописанном теге | FR-037 — T016, T017, T018 |
| ~~Сверка подписи MSI~~ | закрыто и снято: шаг «Verify the MSI signature» проверял подпись подписанного установщика до того, как он попадёт в набор файлов релиза; установщика в релизе нет, шаг и job удалены | FR-042 — T008, T010, T011 |
| `docs/how-to/update-channels.md` (раздел о репетиции) | расхождения нет: требование «репетиция не выделяет версию на `main` и не становится вторым источником версии» совпадает с FR-036 | FR-036 — T015, T022 |
| `docs/architecture/ci.md` (описание релизного гейта) | расхождение было: гейт описан как «R1/R2», а он теперь проверяет ещё и полноту инвентаризации тегов (R3/R4) | FR-037, FR-039 — T018, T022 |

## Покрытие, найденное в существующих тестах

Некоторые требования закрыты тестами, которые писались раньше: дубль не
создавался, найденное покрытие записано здесь.

| Требование | Чем покрыто уже |
|---|---|
| FR-026, FR-028, FR-029 (границы прав и ручной запуск) | `scripts/tests/test_release_update_channels.py::test_no_build_job_reaches_the_publishing_environment`, `::test_only_the_job_that_signs_names_a_signing_environment`, `::test_the_manual_twins_name_no_environment_at_all`, `::test_a_manual_run_reads_no_signing_credential` |
| FR-042 (в релизе нет неподписываемого артефакта) | `scripts/tests/test_release_update_channels.py::test_the_release_ships_no_windows_installer` |
| FR-032, FR-033 (идемпотентность повторного запуска) | `scripts/tests/test_release_update_channels.py::test_the_release_is_published_only_after_the_repository_deploy` (`--clobber`, ни `gh release create`, ни `gh release delete`), `scripts/tests/test_semantic_release_workflow.py::test_a_published_release_stops_the_publication`, `::test_a_retry_of_the_same_commit_does_not_release_twice` |
| FR-034, FR-035 (ошибка оставляет черновик, откат репозитория) | `scripts/tests/test_release_update_channels.py::test_production_failure_restores_the_saved_tree_before_the_release_is_published`, `::test_rollback_is_verified_over_https` |
| FR-023, FR-024 (проверка заголовка) | `scripts/tests/test_pr_title_check.py::test_it_lints_the_title_and_not_the_commits`, `::test_the_title_is_linted_in_one_place_only` |

## Выполненные проверки

Коды возврата зафиксированы как они были — ни один прогон не заменён
собственной проверкой.

| Команда | Код возврата | Что показала |
|---|---|---|
| `python3 -m unittest scripts.tests.test_release_policy scripts.tests.test_semantic_release_workflow scripts.tests.test_release_update_channels scripts.tests.test_release_versions scripts.tests.test_pr_title_check scripts.tests.test_check_release_tags scripts.tests.test_release_specification` | 0 | 272 теста, `OK` (152.0 с) |
| `actionlint .github/workflows/release.yml .github/workflows/ci.yml .github/workflows/semantic-release.yml` | 0 | замечаний нет |
| `python3 -c "yaml.safe_load(...)"` по трём изменённым workflow | 0 | YAML валиден |
| `rumdl check` по 11 изменённым md (ADR, how-to, specs) | 0 | замечаний нет |
| `python3 -m unittest scripts.tests.test_check_documentation scripts.tests.test_check_doc_dead_refs scripts.tests.test_check_adr_references` | 0 | 30 тестов, `OK` |
| `python3 scripts/check-doc-dead-refs.py --strict` | 0 | 116 мёртвых ссылок — все в baseline; 0 path-drift |
| `python3 scripts/check-release-tags.py` | 0 | «OK — 9 release(s), 12 tag(s) described» |
| `bash -n scripts/release/release-versions.sh` | 0 | синтаксис в порядке; режим `100755` сохранён |
| `git diff --check` | 0 | проблем с пробелами нет |
| `easement check` | 0 | «0 violation(s), 0 stale, 0 legalized» (3713 файлов) |
| `singularity-adr validate` | 0 | 1297 решений, словарь статусов в силе |
| `python3 scripts/refresh-decisions-digest.py` | 0 | `DIGEST.md` 119 строк (бюджет 120), `DIGEST-full.md` 372 строки |
| `python3 -m unittest scripts.tests.test_release_update_channels scripts.tests.test_release_versions` | 0 | 95 тестов, `OK` (14.4 с) |

Не выполнялось: сборка и публикация APK/DEB/RPM в релизном окружении,
production-репетиция восстановления (FR-036) и проверка события push тега
на настоящем релизном App — для них нужны production-credentials и
операторские действия, которые остаются открытыми (см. «Открытые требования»).

## Что сделано с issue

Комментарий с разбором чек-листа и ссылками на FR получили шесть
issues: #3578, #3636, #3637, #3638, #3639 и #3648; каждый комментарий
начинается со слов «Status of this checklist». Закрыт #3639: работа по нему
выполнена целиком и не требует операторских действий. Остальные оставлены
открытыми — закрытие инвентаризации (#3640), создание правила тегов и release
App суть внешние действия, а не изменения репозитория.
