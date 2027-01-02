# CI/CD — гейты, поверхности, ожидание

Реестр гейтов, поверхности CI и ожидание прогона — здесь, а не в `AGENTS.md`:
это справка, к которой обращаются, когда прогон уже идёт, и держать её в файле,
читаемом перед каждой задачей, — значит платить за неё дважды.

Гейты объявлены в двух местах, вручную. **CI владеет своей оркестрацией**: джоб
`static` в `ci.yml` содержит по шагу на каждый гейт, и ни один шаг не зовёт
раннер. Локальный выбор проверок живёт в `hk.pkl` — по шагу `gate: <имя>` на
гейт, без профиля, то есть во всех полосах. Реестра нет и ничего не
генерируется, поэтому гейт, живущий на одной поверхности и отсутствующий на
другой, ловит ревью, а не гейт (ADR
`docs/decisions/2026-12-04-ci-declares-its-own-checks.md`). Как добавить гейт —
`docs/architecture/registering-a-gate.md`.
Джобом `CI gate` управляет `ci.yml`; это обязательный check GitHub Actions
(`github-actions`, app id 15368). Фактическое состояние GitHub: default branch —
`dev`; branch protection включена на `dev` и `main`, strict и enforce_admins.
На `dev` обязательные контексты — `CI gate` и `easement`, на `main` —
`CI gate`, `easement`, `Migrations`, `maestro-results`, `osv`, `instrumented`
(см. «Промоушен требует всех гейтов» ниже). Правило живёт на ветке:
`gh api repos/{owner}/{repo}/branches/{branch}/protection -X PUT` с
`required_status_checks='{"contexts":[...]}'`. Кто владеет
каким гейтом — раздел «Who owns which check» в
`docs/architecture/registering-a-gate.md`. Состав workflow'ев, частей A–G
мета-гейта и рецепты — скилл `singularity-todo-quality-tools`.

**Фактическое состояние проверено 2026-12-24** (#3879 и промоушен-ADR того же
дня), а не взято из
комментария: `gh api repos/gazon1/sing/branches/dev/protection` отвечает
`contexts: ["CI gate", "easement"]` (оба — app id 15368, то есть
`github-actions`), `strict: true`, `enforce_admins: true`,
`allow_force_pushes: false`, `allow_deletions: false`;
`gh api repos/gazon1/sing/branches/main/protection` отвечает
`["CI gate", "easement", "Migrations", "maestro-results", "osv",
"instrumented"]` — `Migrations` приходит из `supabase-migrations.yml` (лейн
работает только для PR `dev -> main` из этого репозитория),
`maestro-results` — из `e2e.yml`, `osv` — из `osv-scanner.yml`,
`instrumented` — из `android-device-tests.yml`. Источник всех шести
контекстов на `main` привязан к
приложению: `app_id: 15368` (`github-actions`) — до 2026-12-24
`easement` и `Migrations` были записаны без app id, то есть контекст
удовлетворял любой check run; теперь привязка такая же, как на `dev`;
`gh api repos/gazon1/sing/rulesets` отвечает `[]` — ruleset'ов нет,
merge queue не настроен. `gh api repos/gazon1/sing` отвечает
`delete_branch_on_merge: false` (автоудаление слитых веток выключено),
а `allow_merge_commit`, `allow_squash_merge` и
`allow_rebase_merge` — все `true`.

**Обязательного review нет — и это не пропуск.** У репозитория один maintainer,
поэтому ни `required_pull_request_reviews` (минимальный счётчик — 1), ни
ruleset с approve-требованием не включаются: правило self-review было бы
неисполнимо. Прямой пуш при этом всё равно закрыт: `required_status_checks`
с `strict` и `enforce_admins` отклоняет пуш прямо в `dev`/`main`
(«Required status check … is expected»), поэтому изменение ветки приходит только
через PR. Обход для аварии — только администраторский, и он требует back-merge в
`dev`; отдельного правила обхода в репозитории нет (`rulesets` — `[]`).

Пятидесятым гейтом стал структурный гейт Protobuf-контракта
(`the Protobuf contract breaks no schema`, #3754): он добавлен после замера, и
замерные числа выше — с прогона, где гейтов было сорок девять.

**Двухветочная модель.** Целевая модель — `dev` как интеграционная ветка и
default branch, `main` как production/release. Обычные изменения идут PR в `dev`;
`main` получает их через PR `dev -> main`. Аварийный hotfix прямо в `main` — узкое
исключение с обязательным back-merge в `dev`. Обязательный approval не требуется:
у репозитория один maintainer, и правило self-review было бы невозможно исполнить.

**Метод слияния у PR'а разный.** Обычные feature-PR в `dev` идут squash'ем
(subject коммита берётся из заголовка PR — поэтому заголовок и проверяется).
Промоция `dev -> main` идёт **merge-коммитом**: только он сохраняет tip
`dev` предком `main`, и только тогда следующая промоция несёт лишь то,
что добавили в `dev` после предыдущей, а релиз-ноты не повторяют старую
работу. Репозиторийные переключатели всех трёх методов не меняются — это свойство
промоции, а не репозитория; выбор делает рецепт
(`just release-promote-merge`), и он никогда не передаёт `--squash`,
`--rebase` или `--delete-branch`. Контракт, команда оператора и
эквивалент в UI — `docs/how-to/release.md`, раздел «The promotion: dev into
main».

**Маршрутизация CI по событиям.**

`changes` и `ci-gate` запускаются на каждом событии. В `changes` больше нет
catch-all фильтра `all: '**'` и output `all`: path filters снова решают, какие
пути действительно запускают `static` и Android-компиляцию. `quick` существует
только для PR в `dev`, `tests` и `detekt` — только для полного контура и
trunk-путей, `concurrency` пропускается на `dev` PR, `preview-storage` запускается
на каждом событии (это медленный класс хранилища картинок: он доказывает
гарантии файловой системы, и PR не должен ломать их незамеченными), а
`publish-allure` — только для schedule и manual dispatch. Проверка ADR-корпуса идёт шагом внутри `static`
(`adr status vocabulary holds`), отдельного `adr-gate` job больше нет.

| событие | population | что запускается |
|---|---|---|
| PR в `dev` | `fast` | `quick`; `pr-title` (заголовок PR должен быть Conventional Commit — squash-merge берёт subject коммита из заголовка); path-filtered `static` для `scripts`/`gates` и отдельно для `release_policy` (корпус release-тулчейна: `package.json`, `package-lock.json`, `.releaserc.json`, `mise.toml` — он не входит в `scripts`/`gates`, а проверка release policy живёт внутри `static`); path-filtered компиляция Android (free leg) только для изменений Android/shared; `preview-storage`; `changes`/`ci-gate`; `tests`, `detekt`, `concurrency`, coverage и Allure пропущены. Исключение — PR, меняющий СБОРКУ (`gradle/**`, wrapper, build-скрипты): он дополнительно запускает `toolchain` (компиляция всех модулей + detekt) и fast `tests` |
| PR `dev -> main` (и любой PR в `main`) | `full` | `static`, `tests` с slow-тестами и coverage floors, `detekt`, полный `android`, `concurrency`, `preview-storage`, `pr-title`, `changes`, `ci-gate`; `quick` и `publish-allure` пропущены |
| push в `dev` | `fast` | `static`, fast `tests` без coverage/slow, `android`, `concurrency`, `preview-storage`, `changes`, `ci-gate`; `detekt`, `quick` и `publish-allure` пропущены |
| push в `main` | `fast` | минимальный exact-SHA post-merge gate: `static`, fast `tests` без coverage/slow, `android`, `concurrency`, `preview-storage`, `changes`; `CI gate` требует success всех шести, `detekt`/`quick`/`publish-allure` пропущены |
| nightly schedule | `full` | безусловные `static`/`tests`/`detekt`/`android`/`concurrency`/`preview-storage` + `changes`/`ci-gate`; slow-тесты, coverage и публикация Allure |
| weekly schedule | `full` | тот же полный набор без Gradle/Robolectric-кэшей: холодный прогон проверяет свежий Gradle home |
| `workflow_dispatch` | явно выбранный | те же безусловные jobs, `concurrency`, `preview-storage` и `publish-allure`; default `full`; `cold_cache=true` отключает Gradle/Robolectric-кэши; синтаксис имени и точное наличие ключа проверяются общим reader'ом `config/test-populations.properties` |
| PR `dev` -> `main` — миграции | — | отдельный workflow `supabase-migrations.yml`: миграции, применённые к настоящему PostgreSQL. Тяжёлый лейн (2.9 GB образ, пять контейнеров) — единственное место, где он живёт; он блокирующий (`Migrations` в branch protection `main`) |

**Тяжёлый лейн миграций живёт отдельно.** Набор `:integration-tests:test`
(применяет миграции репозитория к настоящему PostgreSQL в контейнере) — не
часть ни одного из обычных лейнов: ни PR в `dev`, ни push в `dev`, ни
nightly, ни ручной запуск его не запускают. Он живёт в отдельном workflow
`supabase-migrations.yml` и запускается ровно на одном событии — PR в `main`,
пришедшем из `dev`.

**Лейн работает ДО мержа и блокирует его.** Он срабатывает на
`opened`/`synchronize`/`reopened`/`ready_for_review`, спрашивает
`head.ref == 'dev' AND head.repo.full_name == 'gazon1/sing'` и чекаутит
merge-ref — то самое дерево, которое даст мерж. Гейт `Migrations` входит в
branch protection ветки `main`, поэтому GitHub отказывает в мержах, пока лейн
красный: битая миграция не попадает в `main`, и откат не нужен. ADR
`docs/decisions/2026-12-18-the-migration-suite-guards-the-merge.md`.

**Лейн спрашивает не только имя ветки, но и то, чья она.** Имя `dev` может
носить и форк этого репозитория, а PR из форка — это не мерж `dev` этого
репозитория, а чужое изменение под тем же именем. Такой PR джобу не
запускает, а пропущенный check не мешает его мержу.

**Гейт настроен, и первоначальное включение — это последовательность.**
Требование branch protection — факт о репозитории, и он читается, а не
предполагается: `gh api repos/gazon1/sing/branches/main/protection` отвечает
`["CI gate", "easement", "Migrations"]` (`strict: true`,
`enforce_admins: true`), для `dev` — `["CI gate", "easement"]`, а
`gh api repos/gazon1/sing/rulesets` отвечает `[]`. Требование, о котором никто
не сообщил, — это не открытые ворота, а закрытые: GitHub держит мерж в
состоянии «Expected — Waiting for status to be reported», пока check run не
придёт. Поэтому одного workflow недостаточно — branch protection читает check
run.

Workflow не обязан ждать `main`: файлы workflow для события `pull_request`
GitHub берёт из merge ref самого PR, поэтому workflow, пришедший вместе с
веткой, запускается. Доказательство — в этом репозитории:
`.github/workflows/pr-title.yml` принёс PR #3674, и его первый прогон
(2026-12-17, run 49976514082) случился, когда файла ещё не было на `dev` — он
пришёл туда 2026-12-20.

Поэтому последовательность первоначального включения:

1. workflow оказывается на `dev` — он приходит с этим изменением;
2. открывается PR `dev` → `main`; merge ref несёт workflow, и лейн работает
   на дереве будущего мержа;
3. имя check run читается через API и сверяется с обязательным контекстом:
   джоб назван `Migrations`, контекст — `Migrations`, но имя читается, а не
   предполагается;
4. PR в `main` с битой миграцией отказывается в мерже (образец — PR #3657,
   доказавший правило предыдущего обязательного контекста);
5. после этого гейт — гейт. До этого он настроен, и документ говорит об
   этом именно так.

Корпус миграций в `dev` не читает никто: объявления, которые PostgreSQL
принимает молча (имя индекса, объявленное дважды; сигнатура функции,
объявленная дважды внутри одного файла), ловит сам сервер — цепочка с таким
объявлением просто не применяется, и это видно в merge-лейне. Второе мнение
на Python было бы второй копией вердикта сервера, а вердикт у корпуса один.

`TEST_POPULATION` выбирается один раз в джобе `changes`; каждый test-capable
Gradle-вызов в `tests` читает его. `quick` — отдельный сигнал для PR в `dev`:
это единственный JVM-test job на этом пути; он запускает `fast`-подмножество и
сравнивает изменение с базовой веткой PR (`SGATE_BASE_REF`). Полный набор на
`dev` PR не запускается: его несут `dev -> main`, schedule и manual dispatch.
`SGATE_BASE_REF` передаётся только шагам `detekt baseline ratchet`,
`Select the affected tests` и `the Protobuf contract breaks no schema`:
глобальная переменная workflow протекла бы в изолированные Git-тесты gate
tooling. Для `pull_request` это базовая ветка PR, для `push` — ревизия ветки
до пуша (`github.event.before`), то есть весь диапазон пуша, а не только его
последний коммит; первый пуш ветки не имеет предыдущей ревизии (all-zero SHA),
и gate-tooling трактует это как отсутствие baseline, а не как успешную
проверку. Если явно заданный base (`--base` или
`SGATE_BASE_REF`) не разрешается в merge-base, ratchet падает; fallback на `HEAD`
остаётся только для локального репозитория без запрошенного base.

`push main` — это отдельный post-merge release gate для финального squash-коммита:
PR `dev -> main` уже прогнал полный набор на своём synthetic merge SHA, а push в
`main` проверяет сам итоговый SHA быстрым населением и release-critical
компиляциями/тестами, не повторяя slow-тесты, coverage и detekt. `release.yml`
по-прежнему требует успешный `ci.yml` именно для SHA тега; проверка точного SHA не
ослабляется.

**Осознанный компромисс.** PR в `dev` не запускает полный JVM-набор и detekt:
ошибка, которую ловит только этот набор, может попасть в интеграционную ветку и
быть поймана на `dev -> main`, на weekly/nightly прогоне или на push. Это цена
быстрого `dev`; полный вердикт живёт на пути в `main` и в scheduled/manual
контуре, а не на каждом развивающем PR.

**Джоб `toolchain`: bump версии — это сборка.** PR, меняющий только сборку
(`gradle/**`, wrapper, build-скрипты), не выбирается ни одним обычным
path-фильтром: селектор затронутых тестов не находит для записи каталога
тест-класс (ответ — пустая выборка), а Android-джоб не выбран. То есть bump
версии — единственное изменение, которое доезжало до `dev` вообще без
компиляции. Джоб `toolchain` закрывает эту дыру: он компилирует
все модули (список задач читается из графа модулей сборки,
`scripts/changed-modules.py --compile-tasks`), гоняет detekt (анализатор сам
собран под конкретную версию Kotlin и отказывается работать против другой —
это и есть проверка совместимости). Джоб read-only: `detekt`-джоб правит код и пушит ветку,
а dependency-bump PR может выполняться с read-only токеном — пуш упал бы и унёс с собой
вердикт. `ci-gate` требует успеха `toolchain` там, где сборка менялась, и
разрешает skip там, где не менялась (ADR
`docs/decisions/2026-12-17-a-version-bump-is-compiled-before-it-merges.md`).

**Renovate — источник dependency PR.** `renovate.json` обновляет
Gradle catalog/wrapper, GitHub Actions, npm-зависимости release-тулчейна
(`package.json`/`package-lock.json`) и Python-зависимости `scripts/src`
(`scripts/src/pyproject.toml`; `scripts/pyproject.toml` содержит только
конфигурацию ruff и не является pep621-манифестом зависимостей). Четыре
plugin-version свойства в `gradle.properties` (AGP, KSP, Koin compiler
plugin, Kover aggregation) обновляются через узкие `custom.regex` managers с
явными Maven координатами, потому что встроенный Gradle manager Renovate не
извлекает эти свойства из `settings.gradle.kts` `pluginManagement` defaults.
Node.js/Python обновления сгруппированы отдельно от Gradle/Kotlin и друг от
друга; major-обновления отделены от non-major. Runtime-pin Node.js берётся из
`mise.toml` (mise manager), а дублирующий `engines.node` из npm отключён. Dependabot удалён, чтобы не
создавать конкурирующие PR. Запуск — через Renovate GitHub App (конфиг
`renovate.json` в корне); self-hosted workflow в репозитории не используется,
чтобы не плодить конкурирующие прогоны.
Проверка config/извлечения закреплена на Renovate CLI `43.288.0`
(real-CLI тесты + CI pre-pull image).

**Релизная бухгалтерия — не инвариант приложения.** `scripts/check-release-tags.py`
проверяет не исходники, а запись о релизах: снимок
`config/docs/releases-snapshot.json` и согласованность того, что в нём записано
(R1/R2 — ADR `docs/decisions/2026-10-16-release-gate-uses-a-snapshot-not-live-queries.md`).
Снимок — это инвентаризация всех `v*` тегов истории: у каждого тега есть явное
состояние (опубликован, черновик, релиза нет), а гейт отказывает, когда тег
истории не описан (R3/R4). Это то, что не даёт непроверенному тегу молча
стать базой расчёта версии.
Обычный PR о приложении не знает ни о каком релизе, поэтому в `ci.yml` этот шаг
условен: он выполняется, когда изменился сам снимок (`changes.outputs.release`).
Проверяется же публикуемый релиз — в `release.yml`, джоб `publish`: `--dist dist`
просит у самих файлов релиза, что манифест называет ровно то, что уходит в релиз, что
суммы это покрывают и что версия совпадает с тегом. Локально (`hk.pkl`) проверка
снимка остаётся всегда: она читает один файл и стоит меньше секунды.

**Поддерживаемые каналы обновлений.** Android-сборка распространяется через GitHub
Releases и Obtainium, Fedora — через подписанный DNF-репозиторий из ветки
`gh-pages` по HTTPS через `raw.githubusercontent.com`.
`release.yml` сначала пишет и проверяет репозиторий, затем создаёт или
переиспользует draft и публикует его последним шагом. Тот же
`pages-publish` concurrency group с `queue: max` сериализует
публикацию RPM и Allure, чтобы один деплой не затёр дерево другого. Перед публикацией
Fedora 45 в контейнере ставит предыдущий RPM, проверяет sentinel в
`~/.singularity-todo` и обновляется через HTTPS-репозиторий. Решение и операционные команды —
`docs/decisions/2026-12-06-supported-update-channels.md` и
`docs/how-to/update-channels.md`.

**Шаг с условием — то же самое, только по фильтру.** OpenSpec-валидация идёт,
когда изменился корпус `openspec/**` (или прогон на `dev`/`main`/вручную), проверка
smoke-набора — когда изменился корпус Maestro (или прогон вручную; на trunk
её проверяет сам Maestro-воркфлоу, `e2e.yml`). Фильтры считает тот же
`dorny/paths-filter`, второй реестр путей в репозитории нет.

**Что требуется для merge, а что — отдельные workflow.** `CI gate` объединяет
продуктовые проверки: static gates, JVM-набор (fast/full по событию), concurrency,
preview-storage, detekt, Android production/test compilation. Android instrumentation
(`android-device-tests.yml`) и Maestro (`e2e.yml`) — отдельные workflow: их
результаты видны в Actions, но они не входят в `CI gate`. Миграции к
настоящему PostgreSQL (`supabase-migrations.yml`) — тоже отдельный workflow, но
в отличие от двух других он блокирующий: branch protection на `main` требует
`CI gate`, `easement`, `Migrations`, `maestro-results`, `osv` и `instrumented`
(см. выше). Политику
instrumented-тира (перевод на локальный physical-device
запуск) ведёт #2834; пока hosted workflow активен, его нельзя описывать как
покрытый `CI gate`.

**Промоушен требует всех гейтов.** Мерж `dev -> main` не ограничен тремя
контекстами branch protection: `scripts/release/promote.py` читает список
обязательных контекстов ветки и требует, чтобы каждый был не просто
сообщён, а успешен, а затем требует, чтобы **все** остальные check run'ы
коммита-головы были зелёными. Лейн, у которого в branch protection есть
свой вердикт, читается через этот вердикт (`CI gate` — вердикт `ci.yml`,
`maestro-results` — вердикт `e2e.yml`); лейн без вердикта читается через
свои джобы, и все они должны быть зелёными. Пропущенный джоб зелёный
(событие сделало его неприменимым), незавершённый — нет.

**Исключений нет ни для одного лейна.** Каждый джоб читается как джоб.
Шард E2E-лейна не исключение: у него свой вердикт — шаг `The shard's
verdict` (`scripts/ci/check-maestro-shard.py`), и он читает ту же причину
из реестра (`config/docs/maestro-debt.yaml`), что и вердикт лейна
(`maestro-results`). Упавший flow внутри принятого долга — это состояние,
которым владеет репозиторий, а не сломанная сборка: шард на нём зелёный,
flow в своём отчёте всё равно красный, а вердикт лейна считает его в пол
(`config/docs/maestro-failure-floor.txt`). Причина, которой в реестре нет, и
причина, помеченная как исправленная, которая вернулась, — красные: на них
падает и шард, и вердикт лейна. ADR
`docs/decisions/2026-12-24-the-shards-verdict-is-the-registrys-verdict.md` и
ADR `docs/decisions/2026-12-24-the-promotion-refuses-every-red-job.md`.

**E2E-лейн теперь работает на каждом PR в `main`.** Раньше его `plan`-джоб
был под ярлыком `run-maestro`, и PR промоушена (`dev -> main`) ярлыка не нёс:
лейн пропускался, контекста не было, и красный E2E-прогон на смерженном
коммите не мог помешать мержу. Теперь `plan` работает на каждом событии
`pull_request`, а триггер слушает `opened`, `reopened`, `synchronize`, — вердикт
лейна есть у PR сразу, а не после просьбы. ADR
`docs/decisions/2026-12-24-a-promotion-merges-only-when-every-check-is-green.md`.

**Release-сборка — тоже полоса CI.** Free-leg джоба `android` собирает
`:androidApp:assembleRelease`. Раньше release-APK собирал только `release.yml`, то
есть на тег: регрессия, которую видит только release-сборка (правила R8 — #3851),
лежала бы в дереве до следующего тега, и первым её увидел бы тег. Debug-APK по
прежнему собирают только те workflow, которые его ИСПОЛЬЗУЮТ (`e2e.yml`,
`android-device-tests.yml`) — дублировать сборку нельзя, а release-APK не
использует никто, кроме release-пайплайна, который запускается на тег. Полоса
работает без секретов: подпись release-сборки в CI не настроена, и сборка
безвредно даёт unsigned-APK.

**Заголовок PR — часть вердикта, а не отдельный workflow.** Squash-merge берёт
subject коммита из заголовка PR, и именно заголовок читает release-policy: title
не Conventional Commit — это коммит, который не bumps версию. Проверка живёт
джобом `pr-title` в `ci.yml`, и `ci-gate` ждёт её: заголовок роняет гейт, а гейт —
то, что читает branch protection. Отдельный workflow «PR title» был отдельным
check run, а обязательных контекстов на ветке всего два (`CI gate` и `easement`) —
то есть зелёный или красный title-check ничего не говорил о возможности merge.
Джоб read-only и без секретов, поэтому он работает и для PR из fork. Чтобы
правка заголовка без push тоже пересматривалась, `ci.yml` слушает и `edited`
(ADR `docs/decisions/2026-12-18-the-pr-title-check-is-part-of-the-merge-gate.md`).

**Проверка слов на телефоне — блокирующая, а device-тир в целом — нет.** Пока
hosted device-workflow активен, он на PR в `main` гоняет два класса:
`AppStartupTest` — advisory smoke, который не блокирует мерж (эмулятор — самая
шаткая часть CI, ADR
`docs/decisions/2026-10-20-android-instrumented-smoke-on-every-pr.md`), и
`AndroidLocaleResourceTest` — проверка того, что телефон читает бандл приложения на языке
телефона. У второго класса **свой вердикт**: класс, который прогнался и упал, роняет PR
(`scripts/check-instrumented-class.py`). Класса, который не прогнался, нет в отчёте
успешного прогона — тоже провал: прогон был зелёным, а проверки не было, и проверка,
которой не было, не есть пройденная проверка. Отсутствие класса из-за упавшего девайса —
отдельное состояние `inconclusive`: не ответила машина, а не приложение, и эмулятор не должен
держать мерж (ADR
`docs/decisions/2026-10-20-android-instrumented-smoke-on-every-pr.md`); прогон, который не
начался, — провал: гейта, который не запустился, нет. Разделение нужно,
потому что это два разных вопроса: «стартует ли приложение» — вопрос про машину, «на каком
языке телефон читает бандл» — вопрос про приложение. ADR
`docs/decisions/2026-12-12-the-phone-is-asked-to-read-the-bundle-in-its-own-language.md`.

**Ждёшь CI — одной командой, а не циклом опроса:**

```bash
gh pr checks <pr> --watch --interval 60   # ждёт до конца, печатает вердикт
```

Десять `sleep 30 && gh pr checks` — это десять раундов контекста впустую, и
ровно то, что запрещает абзац про долгие запуски выше. `--watch` ждёт сам и
отдаёт финальный вердикт одной строкой.

**Лог упавшей джобы — через API, а не через `gh run view`.** На живом ране
`gh run view --log-failed` отвечает «run is still in progress» — за причиной
падения приходится ждать конца всего рана. Лог джобы доступен сразу:

```bash
gh api repos/gazon1/sing/actions/jobs/<job-id>/logs      # лог конкретной джобы
```

Номер джобы — в выводе `gh pr checks <pr>`; в URL джобы он последний.

**Один `--watch` на PR — и никаких снимков рядом с ним.** Пока идёт `--watch`,
состояние не снимают: `gh pr checks` для «как там» — это тот же цикл опроса,
только тише. Дорогой локальный прогон — тоже: `python3 -m unittest discover -s
scripts/tests` (≈2,5 мин) запускают **один раз**, пишут вывод в файл и читают
сводку по совпадениям, а не гоняют заново ради второго вопроса.

Свойства прогона — в `gradle.properties` и в `config/test-populations.properties`;
`scripts/scanning.py` — сканер тестов (классы, теги, наборы). Список гейтов —
шаги джоба `static` в `ci.yml` и шаги `gate: …` в `hk.pkl`.

## Сколько стоят пятьдесят гейтов подряд

Джоб `static` объявляет пятьдесят гейтов пятьюдесятью шагами, и `hk` гоняет их
по одному (`exclusive = true`) — вместо пула потоков с параллелизмом 8, который
был в удалённом раннере. Это измерено, а не оценено (подробности — раздел
«Performance» в ADR `docs/decisions/2026-12-04-ci-declares-its-own-checks.md`):

| | до | после |
|---|---|---|
| джоб `static` в CI | 98 с | 107 с |
| сами сорок девять шагов (замер сорока девяти) | 14 с (один шаг `sgate run-all`) | ~27 с |
| шаги подготовки (checkout, mise, toolchain, node) | 79 с | 76 с |
| сорок девять гейтов локально (замер сорока девяти) | 17 с (`just sgate run-all`, пул 8) | 97 с (`hk`, подряд) |

**В CI разница — в шуме прогона.** +9 с на джобе, чей разброс между прогонами
на `main` — от 46 с до 492 с; гейты занимают в нём ~27 с, а всё остальное —
подготовка раннера. Холодного кэша в сорока снятых прогонах не было (`mise`
11–16 с в каждом), поэтому утверждать поведение холодного старта нельзя.

**Локально разница настоящая.** Те же сорок девять гейтов подряд занимают ~97 с
против ~17 с у пула. Пользовательское время почти не изменилось (73 с против
61 с) — это признак нагрузки, которая всегда упиралась в CPU и теперь
сериализована. Цена принята: один декларативный список вместо раннера.

## Публикация Allure: отчёт не блокирует ни мерж, ни релиз

Публикация идёт в nightly и при ручном запуске (`publish-allure`). PR
`dev -> main` прогоняет полный набор и оставляет JUnit/Allure evidence в
артефактах, но не публикует Pages; push в `dev` и `main` не повторяют полный
набор и отчёт не публикуют.

Джоб `publish-allure` больше **не лист** `CI gate`: гейт его не ждёт и не судит.
Значит, всё, что публикует отчёт, стоит вне критического пути релиза: отчёт —
не вердикт о коммите, и падать из-за него нельзя.

**Публикация сносит прогон, но не гейт.** Джоб помечен `continue-on-error: true`:
он падает, падение видно в ране, но вывод рана остаётся зелёным — иначе `release.yml`
не нашёл бы успешного прогона. Гейт при этом вообще не смотрит на этот лист:
`continue-on-error` делает его зелёным для прогона, а решение оставляет за
релизной проверкой, которая читает check run'ы тегируемого коммита.

**Вердикт о коммите один.** `CI gate` — единственный источник решения
«коммит зелёный». `release.yml` проверяет его независимо, через Checks API:
check run с именем `CI gate` для **точного** SHA коммита, `filter=latest`,
`app.slug == github-actions`, `status == completed`, `conclusion == success`.
Нет такого check run'а, он не завершён, он про другого SHA или API не ответил —
значит, публикации не будет. Семантика гейта: листья — это продуктовые
проверки, а агрегация — `re-actors/alls-green` (закреплён на коммите релиза
v1.3.0); пропуски, которые событие допускает, перечислены в самом гейте
(`changes` пропустить нельзя). Подробности —
`docs/decisions/2026-12-17-the-ci-gate-is-the-only-verdict.md`.

**Отчёт собирает наш скрипт, а не стороннее действие.** `simple-elf/allure-report-action@v1.15`
был Docker-действием: раннер пересобирал образ из плавающего базового образа, а образ
скачивал Allure CLI с Maven Central без повторов — 2026-11-19 там был HTTP 429, и
джоб упал. Теперь CLI ставит `scripts/ci/allure_report_build.py`: версия и sha256
закреплены, скачивание идёт с повторами и через зеркала, распаковка проверяется на
выход за пределы каталога. Политика публикации (манифест, удержание, индексы, состояние)
осталась у `scripts/ci/allure_pages.py`; скрипт собирает только дерево отчёта и пишет
в `executor.json` тот адрес, по которому сайт действительно отвечает. Побочный эффект:
контейнера нет, `root` не оставляет файлы в дереве, и `sudo chown -R` из шага
восстановления прав исчез.

Решения: `docs/decisions/2026-11-19-the-allure-publication-does-not-block-a-merge-or-a-release.md`,
`docs/decisions/2026-11-19-the-allure-report-is-built-by-our-own-script.md`.
