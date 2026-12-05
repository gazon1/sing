# Тесты — правила и рецепты

Правила тестов — здесь, а не в `AGENTS.md`: файл, который читает каждая сессия,
должен помещаться в один проход, а правило тестов — это десятки строк, которые нужны
тогда, когда пишешь тест или разбираешь падение.

**Кто владеет сценарием.** Если сценарий проверяется в двух тирах, у него один владелец.
Таблица в [test-tier-ownership.md](test-tier-ownership.md) называет владельца, говорит
почему именно он, и что стало с копией в другом тире: удалена, оставлена осознанно (с
причиной) или отложена до следующей работы.

**Где что лежит.** Этот файл — точка входа для автора теста. Полную политику он не
переписывает, а отсылает к её владельцам: что гарантирует каждый тир —
[../testing/what-each-tier-proves.md](../testing/what-each-tier-proves.md), кто владеет
сценарием — [test-tier-ownership.md](test-tier-ownership.md), готовые хелперы и три формы
теста — скилл `singularity-todo-test-helpers`.

`commonTest` (pure Kotlin) выполняется внутри `./gradlew :shared:jvmTest` — отдельного таска нет.
`jvmTest` — Room + SQLite + Konsist arch tests. **Fake вместо моков** — двойники лежат в
`test/fakes/` (`commonMain/.../test/fakes/`): репозиторные — в `FakeRepositories.kt`,
остальные (`FakeClock`, `FakeIdGenerator`, `CommonFakes.kt`) — рядом.
Каждый тестовый класс в source set, который фильтруется по тегам, обязан иметь `@Tag`,
иначе
`-Ptest.population=fast` в CI (и `-Ptest.population=full` в ночном прогоне) молча его
исключит (`TestTagCoverageTest`). Правило действует для `commonTest`, `jvmTest`,
`desktopApp/src/jvmTest` и `mcp-server/src/test`; `androidHostTest` и приборные `androidTest` —
JUnit 4, у них
тегов нет (раздел «Хост-тесты Android — JUnit 4» ниже).
**`slow` = класс
пересекает границу процесса** (Compose-харнесс, реальный файл/БД/часы, Konsist-скан, spawn),
не «долгий». Никаких skipped: `@Disabled` или упавший assumption guard валят `check-test-runs.py`.

**У арх-гейтов свой таск — `:shared:archTest`.** Классы из `com.singularity.todo.arch`
читают всё дерево, и их Konsist-скоуп строится один раз на JVM: четыре форка построили бы
его четыре раза (≈25 с на разбор 1 238 файлов `commonMain`). Поэтому `:shared:jvmTest`
исключает `com.singularity.todo.arch.*`, а `:shared:archTest` их выполняет — в одном форке.
Разделение по пакету, файлы не переезжают: обе задачи берут одни и те же скомпилированные
классы и делят их фильтром. Входы арх-гейтов объявлены на `archTest`, а не на `jvmTest`:
гейт, который не сбрасывается изменением того, что читает, выносит вердикт о файле, который
не перечитывал.

**Локальный цикл умеет «только затронутое».** `./check.sh --affected` (или
`just tests::check-affected`) запускает тесты, которые изменение может сломать (выборка
`scripts/test-impact-map.py` — та же, что у CI-джобы «Affected tests»), и detekt только по
изменённым файлам (`scripts/lint-changed.py`). Это полоса, а не сокращённый цикл: все гейты
runs, а полный цикл по-прежнему гоняет CI. Floor прогонов к полосе не применяется — он
описывает полный набор.

Выборка остаётся своей: `docs/decisions/2026-12-04-affected-test-selection-stays-custom.md`
сравнила её с выборкой по модулям и с Develocity PTS на одних и тех же изменениях и оставила
собственную — с измерениями, а не с обещаниями.

Корни продакшн-кода читаются из одного инвентаря — `config/source-roots.tsv`
(модуль, source set, корень, деревья селектора); модули, которые селектор намеренно
не маппит, названы в `config/source-roots-excluded.tsv` — «не покрыто» это факт, а не
отсутствие. Селектор своего списка не держит, а битый инвентарь — это отказ с кодом 2,
а не пустая выборка. Инвентарь проверяет сборка: Gradle-таска `writeSourceRootsModel`
пишет модель — source set'ы каждого модуля, каталоги, из которых build их компилирует, и
производят ли они продакшн-код, — а `scripts/check-source-roots.py` судит по ней. Три
ответственности разнесены по трём файлам: `scripts/src/source_roots.py` — манифест и его
структура (формат строки, форма пути), `scripts/check-source-roots.py` — модель сборки и
сравнение с манифестом, `scripts/test-impact-map.py` — алгоритм выбора тестов. Корень
должен содержать каталоги, которые build реально компилирует: соглашение об именовании
(`<модуль>/src/<source set>`) не проверяется, фактом остаётся модель сборки. Судья
перечисляет, что пропущено, что устарело и что невалидно. Гейт живёт в CI (джоб `detekt`,
у него есть Gradle home) и в `hk.pkl`.

Инвентарь централизует корни продакшн-кода **только для селектора затронутых тестов**. Он не
заменяет и не проверяет остальные места, где те же корни повторяются: правило
`CommonMainKonsistScope`, таблицы `SourceScan`, свойства тестовых Gradle-тасок и маршрутизацию
путей в CI. Это отдельные решения, и за ними стоит #3285. Решение:
`docs/decisions/2026-12-05-the-selector-reads-its-source-roots-from-one-inventory.md`.

**Быстрая полоса — то, что агент гоняет на один issue.** `./check.sh --fast` компилирует
приложение, запускает те классы, которые изменение может сломать, линтит только изменённые
файлы и гоняет деревянные статические гейты. Пропускает она медленную половину: весь
JVM-набор, арх-гейты, ADR- и desktop-наборы, модульный detekt-обход и гейты гейтовой машинерии
(5 минут на проверку самих гейтов). Пропущенное судит не «никто»: полный цикл гоняет CI, и
merge-пайплайн гоняет его снова на ветке, которую пришлось двигать. Полный цикл —
`./check.sh` без `--fast`; ADR — `2026-11-01-the-agent-runs-the-fast-lane.md`.

**Под-тег `slow` — что именно медленно.** Медленный класс несёт второй тег из словаря:
`slow:konsist`, `slow:migration`, `slow:compose`, `slow:data`, `slow:platform`. Основной тег
(`fast`/`slow`) остаётся: CI выбирает по нему, и класс без него не попал бы ни в один прогон.
Словарь закрытый — гейт `TestTagCoverageTest` проверяет и основной тег, и под-тег.

```kotlin
// Три формы теста (singularity-todo-test-helpers skill):
val ctx = testVm(stateAccessor = { vm: MyVm -> vm.state }) { scope -> MyVm(deps, scope = scope) }
ctx.act { it.onIntent(Intent.Load) }
ctx.assertIs<UiState.Content>()
awaitState { vm.state.value is UiState.Content }   // виртуальное время, не delay()
```

**Тест VM — через харнесс** (`testVm` из `shared/src/commonTest/.../test/helpers/RunVmTest.kt`),
и это гейт: `SharedHarnessConventionsTest`, правило «runVmTest is used for ViewModel tests» —
свой scope руками = падение. (Имя правила — историческое: харнесс называется `testVm`,
и именно его надо звать.) Исключения и их причины — `EXEMPT_VM_TEST` в
`shared/src/jvmTest/.../arch/SharedHarnessConventionsTest.kt` (карта «файл → причина»;
типичная повестка: поток часов не кончается → виртуальное время не доводится до idle, scope
не может быть тестовым).

**Тестовая БД — один владелец.** Каждый JVM-тест, которому нужна настоящая база, берёт её
из `DatabaseTestFixture` (`shared/src/jvmTest/.../core/database/DatabaseTestFixture.kt`):
`onDisk()` — файл во временном каталоге, которым владеет фикстура; `inMemory()` — без
файла. `database(name)` даёт вторую базу, `path(name)` — путь, `reopen(name)` — перезапуск
поверх того же файла, `connect(name)` — сырое соединение до/после Room. `close()` закрывает
всё, что открыла фикстура. Файл на диске выбирается только там, где файл и есть предмет
теста (миграции, рестарт, WAL, «файл существует»); остальное — память. Правило
механическое: `:shared:archTest` (`DatabaseTestFixtureHasOneOwnerTest`) валит сборку, если
файл вне фикстуры открывает БД или заводит временный каталог под неё. В скан входят
`jvmTest` и `commonTest`: последний исполняется внутри `:shared:jvmTest`, и копия там была
бы той же второй жизнью БД.

**Жизненный цикл фикстуры — на движке.** Обычная (не ленивая) фикстура помечается
`@field:AutoClose` и закрывается Jupiter'ом — после тела теста, в том числе если тело
упало. Ленивая фикстура и фикстура на один метод остаются на `use { }`: ленивую
(`by lazy`) расширение закрыть не сможет, а методная и не должна жить дольше метода.

**`awaitState` будит background-scope.** Один `advanceUntilIdle()` доводит только
*foreground*-работу, поэтому VM на `VmScope.Background` (долгоживущий коллектор) не увидит
изменение, которое тест только что сделал. `awaitState` после `advanceUntilIdle()` делает
`runCurrent()`: он диспатчит то, что стоит в очереди сейчас, и не двигает часы — то есть не
запускает бесконечный таймер. Так три теста приветствия, висевшие по минуте, снова
завершаются.

**`@Tag("slow")` — тест, который локальный цикл не гоняет.** Дефолтный прогон
исключает `slow`, поэтому поломка в таком тесте видна только в CI: `McpServerEndToEndTest`
лежал сломанным в `main` несколько мержей. Полный прогон (`-Ptest.population=full`) обязан
выполнить каждый `slow`-класс — это проверяет `scripts/check-slow-tests-ran.py` (шаг CI сразу
после прогона: следующие Gradle-шаги могут перезаписать отчёт). Модули `adr-cli` и
`adr-core` тоже гоняются в CI — иначе их `slow`-классы не выполнялись бы нигде.

## Source set'ы — где что лежит

| Source set | Модуль | Что в нём | Задача |
|---|---|---|---|
| `commonTest` | `:shared` | pure-Kotlin тесты: харнесс VM (`testVm`), `awaitState`, `TestVmContext` | отдельной задачи нет — выполняется внутри `:shared:jvmTest` |
| `jvmTest` | `:shared` | Room + SQLite, фикстура БД | `:shared:jvmTest` |
| `jvmTest` → `com.singularity.todo.arch` | `:shared` | арх-гейты, Konsist-скан | `:shared:archTest` |
| `jvmTest` | `:desktopApp` | Compose Multiplatform UI-тесты (харнесс `runDesktopAppTest`) | `:desktopApp:test` |
| `test` | `:mcp-server` | MCP-сервер: CLI stdout, конфиг inspector host, end-to-end | `:mcp-server:test` |
| `androidHostTest` | `:shared` | Android-порты на JVM: Robolectric, где нужен фреймворк, и JUnit 4 — где не нужен | `:shared:testAndroidHostTest` |
| `androidTest` | `:androidApp` | приборные тесты на устройстве/эмуляторе | `:androidApp:connectedDebugAndroidTest` |
| `Maestro/flows` | — | потоки устройства | `maestro:flows` |

Арх-гейты (`com.singularity.todo.arch`) лежат в `jvmTest`, но выполняются отдельной
задачей `:shared:archTest` — абзац «У арх-гейтов свой таск» выше объясняет, почему.

**Хост-тесты Android — JUnit 4.** `androidHostTest` — единственный **хост-тестовый**
source set, где тесты написаны на JUnit 4 (`org.junit.Test`,
`@RunWith(RobolectricTestRunner::class)`):
Robolectric — это JUnit 4 runner, и Jupiter его не запускает. Классы исполняются под
**Vintage engine**, а Vintage не переносит Jupiter'овский `@Tag` на теги платформы —
поэтому `:shared:testAndroidHostTest` **исключён из фильтра по тегам**: фильтр, который
не может ничего выбрать, читается как «эти рассмотрели», а класс молча исчезает.
Остальное правило тегов на этот source set не распространяется.

Приборные тесты `androidApp/src/androidTest` — тоже JUnit 4 (там работает
instrumentation runner Android), но это другой набор: он не выполняется на JVM и
фильтр платформенных тегов к нему не относится.

## Идиомы JUnit Jupiter

Jupiter уже умеет то, что чаще всего пишут руками. Прежде чем писать свой вариант —
проверь, есть ли идиома:

| Идиома | Для чего | Правило проекта |
|---|---|---|
| `@Tag("fast")` / `@Tag("slow")` | выбор прогона | обязателен для каждого тестового класса в source set, который фильтруется по тегам (`commonTest`, `jvmTest`, `desktopApp/src/jvmTest`, `mcp-server/src/test`); в JUnit 4 source set'ах (`androidHostTest`, приборные `androidTest`) тегов нет; `slow` — «пересекает границу процесса», а не «долгий» |
| `@ParameterizedTest` | один и тот же сценарий на разных данных | один метод — много кейсов; не заводить копию метода под каждый набор |
| `@Nested` | семейство кейсов одного объекта | когда у одного класса есть «свои» сценарии, а не второй независимый класс |
| `@TempDir` | обычные временные файлы | **не** для базы: у БД свой владелец, `DatabaseTestFixture` |
| `@field:AutoClose` | closeable-поле теста | фикстура закрывается движком — в том числе когда тест **упал** |

**`@field:AutoClose` вместо пары `@BeforeTest`/`@AfterTest`.** Поле, помеченное
`@field:AutoClose`, закрывается Jupiter'ом **после каждого тестового метода** —
то есть после тела теста, и независимо от того, прошло оно или упало. Ручная пара
`@BeforeTest`/`@AfterTest` делает то же самое, но в двух местах, которые могут
разойтись (забытый teardown), и в файле, где ресурс виден тесту как поле, а не как
локальная переменная. Отсюда правило:

```kotlin
@field:AutoClose
private val fixture = DatabaseTestFixture.onDisk()   // закрывается движком
```

Ленивую фикстуру (`by lazy`) помечать нельзя: поле-делегат хранит не ресурс, а
`Lazy`-объект, и расширение закроет не то. `lateinit` закрыть можно — но только если
поле уже проинициализировано к моменту закрытия; непроинициализированное поле
`lateinit` — это `null`, и Jupiter его пропустит с предупреждением. Ленивый и «ручной»
жизненный цикл остаётся на `use { }` — как у методичных фикстур.

Граница закрытия зависит от жизненного цикла инстанса. По умолчанию он
`PER_METHOD`: у каждого метода свой инстанс, своё поле и своё закрытие — поле
закрывается **после этого метода**. При `@TestInstance(PER_CLASS)` инстанс один на
класс, и нестатическое поле закрывается только тогда, когда инстанс больше не нужен,
— после `@AfterAll`. То есть в `PER_CLASS` фикстура живёт весь класс, а в
`PER_METHOD` — ровно один метод.

**Своё JUnit-расширение — не по умолчанию.** Jupiter уже закрывает `@field:AutoClose`,
сам разбирает `@TempDir`, `@Nested` и `@ParameterizedTest`. Собственный `Extension`
оправдан, только если **одно и то же нетривиальное** (а) жизненный цикл ресурса
повторяется во многих тестах, и (б) инъекция параметров заметно повышает читаемость.
До этого — обычный хелпер в `shared/src/commonTest/.../test/helpers/`.

## Диагностика падения

Красный тест должен отвечать на вопрос «что было на экране и как далеко дошёл тест» без
открытия артефактов. Ответ — **бандл**: набор файлов, который лежит рядом с отчётом и имя
которого едет в само сообщение об ошибке.

| Продюсер | Артефакты | Куда | Кто везёт в CI |
|---|---|---|---|
| `shared` — `FailureContextExtension` | `coroutines.txt` | `shared/build/diagnostics/<TestClass>/` | `ci-evidence-<run_id>` |
| `shared` — `TestFailureDetailsWriter` | `failure-details.txt` | `shared/build/diagnostics/<TestClass>/` | `ci-evidence-<run_id>` |
| `desktopApp` — `FailureBundle` | screenshot, screen tree, steps, nodes, db-state, kermit log, coroutines | `desktopApp/build/diagnostics/<TestClass>/attempt-N/` | `ci-evidence-<run_id>` |
| `androidApp` (instrumented) — `FailureBundle` | screenshot, screen tree, steps, environment | `/data/local/tmp/singularity-diagnostics/<TestClass>/attempt-N/`, затем `androidApp/build/diagnostics/` | `android-failure-diagnostics-<run_id>` |

Правила контракта:

1. **Каждый артефакт снимается независимо.** Упавший скриншот не должен стоить шагов и
   окружения: снимок экрана — единственное, чего нельзя восстановить позже, а шаги — то, что
   отвечает на «как далеко дошёл тест».
2. **Имена артефактов едут в сообщение об ошибке.** Бандл добавляет себя в исключение как
   suppressed-exceptions, поэтому отчёт сам называет файлы, и до артефакта доходишь по отчёту.
3. **Каждая попытка — свой каталог.** `attempt-N/` перезаписывается на старте попытки: два
   ретрая не смешивают артефакты. На Android файлы лежат плоско (`<Class>-attempt-N-<name>`),
   потому что umask приложения (0077) делает созданный им подкаталог недоступным оболочке.
4. **Два `FailureBundle` — две реализации одного контракта.** Кодом они не делятся:
   `desktopApp/jvmTest` и `androidApp/androidTest` — разные модули и разные source set'ы, и
   общий код означал бы тестовую зависимость, которую тащит ещё и прод-сборка. Набор
   артефактов, независимость захвата и правило про попытки — одни и те же.
5. **Бандл исчерпанной десктопной попытки едет в Allure.** Последняя упавшая попытка
   прикрепляет существующие файлы бандла к своему тесткейсу (`image/png` — скриншоты,
   `text/plain` — остальное). Тест, прошедший на ретрае, вложений не получает; более
   ранние попытки остаются только на диске. Исключение и стек — родные для
   `allure-junit5`, второй копии не добавляется.

Диагностика падения — не только бандл: `scripts/src/traceability/junit_xml.py` читает JUnit
отчёты, а `scripts/junit-annotations.py` и `scripts/print-test-failures.py` показывают
одну и ту же сводку по ним. Формат отчёта задаёт `build.gradle.kts` (`mergeReruns`,
`exceptionFormat = FULL`), поэтому читателю не нужно знать, какой модуль отчёт породил.

### Артефакты прогона

Что CI везёт с собой и что в каждом лежит:

| Артефакт | Что внутри | Кто его читает |
|---|---|---|
| `junit-results-<run_id>-<run_attempt>` | JUnit XML всех модулей | `check-test-runs.py`, аннотации, трейсировка |
| `test-evidence-<run_id>-<run_attempt>` | индекс и манифест доказательств JVM-прогона | человек, `test-evidence.py` |
| `allure-results-<run_id>-<run_attempt>` | сырые `*-result.json` и вложения | доказательство; читает отчёт |
| `allure-report-<run_id>-<run_attempt>` | собранный HTML-отчёт | человек |
| `ci-evidence-<run_id>-<run_attempt>` | бандлы диагностики, трейсировка, kover | человек, гейты |
| `html-reports-<run_id>-<run_attempt>` | Gradle HTML-отчёты всех модулей | человек |
| `build-log-<run_id>-<run_attempt>`, `build-log-detekt-<run_id>-<run_attempt>` | полный лог Gradle | человек |
| `android-instrumentation-reports-<run_id>-<run_attempt>` | отчёты прибора и `environment.json` | человек |
| `android-evidence-<run_id>-<run_attempt>` | индекс доказательств приборного прогона | человек |
| `android-failure-diagnostics-<run_id>-<run_attempt>` | бандлы `FailureBundle` с прибора | человек |
| `maestro-junit-<suite>-<shard>-<run_id>-<run_attempt>` | отчёты потоков и `environment.json` | человек, трейсировка |
| `maestro-evidence-<suite>-<shard>-<run_id>-<run_attempt>` | индекс доказательств шарда | человек |
| `maestro-failures-<shard>-<run_id>-<run_attempt>` | скриншоты и логи Maestro при падении | человек |
| `maestro-allure-results-<suite>-<run_id>-<run_attempt>` | результаты Allure из JUnit-отчётов шардов и манифест прогона | будущая публикация; человек |
| `gate-junit-results-<run_id>-<run_attempt>` | JUnit XML гейтов | человек |

Имя артефакта несёт `run_id` **и `run_attempt`**, а в E2E — ещё и шард: два шарда одной сюиты в
одном прогоне это два артефакта, а не один, записанный дважды. `run_id` при повторном запуске
workflow **не меняется** — меняется `run_attempt`, поэтому без него две попытки одного прогона
писали бы доказательства в один артефакт, и первая попытка (обычно — упавшая) была бы
неотличима от второй.

Одно исключение — `e2e-apk`: его шарит-джоба **скачивает**, а не загружает, и сборка APK живёт в
другой джобе. Если бы имя несла попытку, повторный запуск только упавших джоб не пересобрал бы
APK — и скачивание упало бы на артефакте, которого нет. Имя стабильное: APK одного прогона один,
и пересобирать его незачем.

Доказательства собираются и загружаются **всегда** (`always()`), а не «если джоба не
отменена»: отменённый прогон — тоже прогон, и его отчёт о том, что было сделано, стоит
больше, чем отсутствие отчёта. Условие `always()` дополнено проверкой `steps.checkout.outcome
== 'success'` — после шага, который не отработал, на диске нет ни дерева, ни артефактов, и
читать нечего.

Поэтому загрузка доказательств **не падает на отсутствующем файле** (`if-no-files-found:
warn`): шаг с `always()` выполняется и тогда, когда отчёт не был написан вовсе — иначе
отменённая джоба была бы записана как ещё один провал, а не как отмена. Отсутствие отчёта
фиксируется в самих доказательствах (`missing_tasks`), а не ошибкой загрузчика. Гейт
`scripts/check-test-profiles.py` проверяет и это правило.

Отчёт Allure собирается задачей `allureReport` в корневом `build.gradle.kts`: результаты трёх
модулей сливаются в один плоский каталог (`allureMergeResults`), потому что генератор читает
ровно один каталог и не заходит в подкаталоги. Отчёт без результатов не собирается: задача
`allureRequireResults` останавливает сборку, иначе CI загрузил бы пустую страницу, которая
читается как «всё прошло». ADR —
`docs/decisions/2026-11-06-the-allure-report-is-generated-in-the-build.md`.

## Профили прогона

**Популяция — это «какие тесты», профиль — это «какие задачи».** Популяции живут в
`config/test-populations.properties` (набор JUnit-тегов), профили — в
`config/test-profiles.properties`. Профиль **ссылается** на популяцию, а не повторяет её
набор тегов: иначе словарь тегов жил бы в двух местах.

| Профиль | Задачи | Популяция | Тир |
|---|---|---|---|
| `fast` | 10 JVM-задач | `fast` | `jvm` |
| `full` | те же 10 задач | `full` | `jvm` |
| `device` | `androidApp:connectedDebugAndroidTest` | — | `android` |
| `e2e` | `maestro:flows` | — | `maestro` |
| `all` | объединение остальных (12) | — | `all` |

У `device` и `e2e` популяции нет, и это не пропуск: приборные тесты не носят `@Tag` вовсе,
а тег потока Maestro (`smoke`, `regression`) живёт в чужом пространстве имён, о котором JUnit
не знает. Популяция для них была бы именем для выборки, которую никто не реализует.

### Что профиль обещает и где его отчёты

Задача профиля и **отчёт** этой задачи — не одно и то же. У задачи есть три честных
состояния к моменту, когда строится индекс доказательств, и профиль говорит о каждом из них
отдельным списком:

| Список | Что означает | Пример |
|---|---|---|
| `reported` | задача отработала и **написала** отчёт | `shared:jvmTest` |
| `deferred` | отчёт придёт **после** индекса | `adr-cli:test`, `adr-core:jvmTest` |
| `conditional` | отчёт есть **только под частью популяций** | `mcp-server:test` под `fast` |

Списки — **разбиение**: каждая задача профиля ровно в одном из них, и это проверяет гейт.
Один список такое выразить не может, а ручные `--expect` в воркфлоу — это был ровно второй,
уезжающий от объявления список: он обещал одно, а профиль — другое. Теперь воркфлоу
`--expect` не передают вовсе (гейт это запрещает), а ожидания и глобы берутся из профиля.

`conditional` — тот список, который врёт, если его забыть: задача, которая отработала и
выбрала ноль тестов, — это не задача, которая не запускалась.

Свойство `reports` говорит, **где** лежат отчёты профиля: три тира пишут их в три разных
места (`build/test-results/`, `androidApp/build/outputs/androidTest-results/`,
`build/maestro-results/`), и репортёр, спрошенный про `device`, обязан смотреть во второе
место. Без этого `python3 scripts/test-evidence.py --profile e2e` рапортовал бы «доказательств
нет» при прогоне, где они лежат.

Правила, которые держит гейт `scripts/check-test-profiles.py`:

1. Словарь закрыт: ровно `fast`, `full`, `device`, `e2e`, `all`.
2. Задача профиля — `модуль:таск`, и модуль существует (или объявлен псевдомодулем
   `maestro`: потоки не задача Gradle).
3. `all` — ровно объединение остальных профилей.
4. `fast` и `full` отличаются **только** популяцией.
5. Профиль, который не выбирается по тегу, популяцию не объявляет.
6. Каждая тестовая задача, которую гоняет поверхность, объявлена в `all`.
7. Каждая объявленная задача кем-то гоняется.
8. Задачи профиля разбиты на `reported` / `deferred` / `conditional` — ровно по одному разу.
9. У профиля объявлен `tier`, и он один из `jvm`, `android`, `maestro`, `all`.
10. У профиля объявлены непустые `reports`-глобы.
11. В воркфлоу нет ручных `--expect`: ожидания живут в профиле.
12. Шаги доказательств выполняются на `always()` (и не под `!cancelled()`).
13. Загрузка доказательств не падает на отсутствующем файле (`if-no-files-found: warn`).

`all` — объявленный набор, а не «все XML под `build/`»: отчёт задачи, которую в этом прогоне
не запускали, — это свидетельство о другом исполнении.

## Доказательства прогона

**`scripts/test-evidence.py`** собирает из JUnit-отчётов индекс: что запускалось, чем
закончилось и где лежит бандл упавшего теста. Он пишет два файла — `index.md` (человек) и
`manifest.json` (машина) — и всегда выходит с кодом 0: это репортёр, а не гейт.

Два словаря исходов **разделены**, и это не украшение:

- **исход задачи** (`passed`, `failed`, `skipped`, `not_run`, `cancelled`, `timed_out`,
  `unknown`) — это про Gradle-задачу целиком, и он **вход**, а не вывод: его приносит
  `--task-outcome`. По одному JUnit XML нельзя отличить «задача не запускалась» от
  «задача запустилась и упала до первого теста», поэтому выводить это из XML — значит
  врать;
- **исход тесткейса** (`passed`, `failed`, `error`, `skipped`, `flaky`, `unknown`) — это
  про конкретный тест, и он читается из отчёта.

`timed_out` в CI **не выводится автоматически**: GitHub Actions не различает шаг, упавший по
своему дедлайну, и шаг, упавший по существу — у обоих `conclusion: failure`. Поэтому
воркфлоу **CI, Android и E2E** сегодня передают `failed`, а тот, кто знает о таймауте
(обёртка со своим дедлайном), передаёт `timed_out` флагом: выводить это из XML — значит
врать, а молча называть таймаут провалом — значит терять различие, ради которого словарь
и расширен. Иными словами: **репортёр `timed_out` поддерживает, а воркфлоу его пока
не определяют** — `failed` в манифесте нельзя читать как «провалился по таймауту».

Бандл упавшего теста привязывается **по имени класса** (для Maestro — по имени потока):
детерминированно и без гонок. Альтернатива — `forkEvery=1`, который ADR
`docs/decisions/2026-10-04-desktop-test-failure-diagnostics.md` уже отверг: +93 с на
22 тестах.

Что считается неполными доказательствами: задача, которой ждали, но отчёта нет
(`not_run`), и прочитанный отчёт без единого тесткейса. Оба случая репортёр помечает в
индексе, а в CI — предупреждением `::warning::`: пустой прогон и прогон, где ничего не
запустилось, читаются одинаково, и это худший вид молчания.

**Отчёт, который не прочитался, — это не отсутствующий отчёт.** Разница принципиальная:

- файла нет — задача не отработала (`missing_tasks`);
- файл есть, но XML не разбирается — задача отработала, читатель не справился
  (`unreadable`).

Оба случая неполны, но называть второе первым — значит сказать дважды, что задача ничего не
написала, и второй раз сказать неправду.

Пути в индексе — относительные репозиторию, как они лежат внутри загруженного артефакта:
путь к бандлу упавшего теста должен разрешаться внутри `ci-evidence-<run_id>-<run_attempt>`,
иначе ссылка ведёт в никуда.

Репортёр читает `config/test-profiles.properties`, когда его просят о профиле: профиль даёт и
глобы (где лежат отчёты), и список ожидаемых задач (`reported`). Явный `--expect` **важнее**
профиля и никогда с ним не сливается: задача, которую вызывающий не
обещал, не должна попадать в отчёт как «отсутствующая».

Манифест **самодостаточен**: он несёт три списка — `expected_tasks`, `deferred_tasks`,
`conditional_tasks`. Без них артефакт не объяснял бы, почему задача профиля не представлена в
отчётах, и читателю пришлось бы идти за конфигурацией в репозиторий — а артефакт, который
уехал из репозитория, такой ссылки не оставляет. `index.md` говорит то же словами: какая
задача ожидалась, чей отчёт придёт позже, а чья задача отработала и выбрала ноль тестов.

Текст отчётов — недоверенный: имя теста или сообщение об ошибке может содержать обратную
кавычку или вертикальную черту, а индекс — это markdown-таблица. Имя теста экранируется
двойной кавычкой (код-спан переживает одиночную обратную кавычку), вертикальная черта
экранируется, иначе строка получила бы лишнюю колонку.

### Метаданные окружения

Два раннера — приборный (`scripts/run-android-ui-tests.py`) и Maestro
(`scripts/src/emulator/maestro/_cli.py`) — пишут файл `environment.json` о том, на чём шёл
прогон. Файлы читают разные потребители, и манифест доказательств кладёт их рядом, поэтому
**имя поля означает ровно одно**:

| Поле | Что это |
|---|---|
| `kind` | `emulator` или `device` |
| `device` | модель устройства |
| `serial` | adb-серийник |
| `api` | уровень API |
| `commit` | коммит чекаута, в котором шёл прогон |
| `apk_filename` | **имя файла** APK (не хеш) |
| `app_version` | `versionName` приложения |
| `apk_commit_sha` | **git SHA**, из которого собран APK (не sha256) |
| `shard`, `shards` | шард прогона и число шардов |

Старое поле `apk` означало имя файла у одного раннера и SHA у другого — и потребителю,
который читает оба файла, приходилось угадывать. Схему проверяет
`scripts/tests/test_environment_metadata.py`: оба производителя против одного списка имён.

## Тесты гейт-сьюта

Сьют гейтов живёт в `scripts/tests/`, и запускается он стандартной
discovery: `python3 -m unittest discover -s scripts/tests` — так же, как в
CI и в `hk.pkl`. Отдельный раннер `python3 scripts/run-gate-tests.py` остался
у хука: он умеет выбрать модули (`--module`), которых касается пуш, и пишет
JUnit-отчёт, который читает ратчет пуша (`scripts/pre-push-ratchet.py`).
Раннер сам привязывает пакет `sgate` к своему дереву и передаёт привязку
дочерним процессам, поэтому прямой запуск тестового модуля
(`python3 scripts/tests/test_*.py`) обходит её — и измеряет не тот checkout,
который имеет в виду автор.

Правило привязки — **одно на все скрипты**: любой скрипт, который импортирует
`sgate.*`, обязан привязать пакет к своему дереву **до** импорта (`sys.path.insert`
с путём к `scripts/src`). Область правила — **весь репозиторий**, кроме
установленного пакета `scripts/src/` (его модули импортируют друг друга
абсолютными именами — они и есть пакет). Перечисление каталогов было бы
правилом, который выполняется именем каталога, а не скриптом: скрипт в
`scripts/lint/` или `infra/` импортировал бы пакет по тому, что лежит в
окружении, и никто бы об этом не сказал.

Исключение одно — пометка `# no-sgate:` в шапке, и она у тех скриптов, которые
не импортируют `sgate` вовсе: спросить, откуда взялся пакет, нельзя,
импортировав его. Правило R2.5 (привязка **после** импорта — столько же
нарушение, сколько её отсутствие) проверял `scripts/check-script-conventions.py`;
теперь это читает ревьюер.

### BAN list

| Запрещено | Почему | Альтернатива |
|---|---|---|
| `stateIn` в ViewModel | держит upstream active 5s, ломает тесты без subscriber | `MutableStateFlow + scope.launch { }.collect {}` |
| `viewModelScope` в production | tight coupling, нетестируемо | инъектированный `AutoCloseableCoroutineScope` |
| `runBlocking` в production | blocking поток, deadlock risk | `scope.launch { }` |
| `delay(N)` в тестах | реальное время, не virtual time | `advanceUntilIdle()` + debounce mocking |
| `vm.state.launchIn(scope)` | костыль вокруг `stateIn` | canonical VM pattern |

### Canonical VM pattern

```kotlin
class MyViewModel(
    private val deps: MyDeps,
    crashReporter: CrashReportingPort = NoOpCrashReportingPort(),
    scope: AutoCloseableCoroutineScope = reportingScope(crashReporter),
) : MviViewModel<UiState, MyIntent, MyEvent>(
    initialState = UiState.Loading,
    crashReporter = crashReporter,
    scope = scope,
) {
    // `addCloseable(scope)` is already called by MviViewModel's initializer — calling it
    // again here registers one scope twice, and the VmCloseable rule reports it.
    private val collected = scope.launch { deps.repo.observe().collect { updateState { it } } }

    override fun onIntent(intent: MyIntent) { … }
}
```

`AutoCloseableCoroutineScope` has no no-arg constructor: it takes a `CoroutineContext`, and a
scope without a failure handler escalates every unhandled collector failure to the platform's
uncaught-exception handler (process death on Android). `reportingScope(crashReporter)` is the
production spelling; a test passes `testScope(this)`.

Подробности: `singularity-todo-testable-vm`, `singularity-todo-vm-migration-playbook`.

### Testing notes

**`kotlin.test.assertTrue` does NOT accept a lambda as message** — use `assertTrue(condition, "description")`.
**`import kotlin.io.path.*` is caught by ktlint's `standard:no-wildcard-imports`** — use explicit imports
(`kotlin.io.path.exists`, `kotlin.io.path.readText`, `kotlin.io.path.isRegularFile`).
**Stale-test-classes is NOT a thing (verified 2026-10-04)** — a plain rerun after editing a test
recompiles and re-executes; `--rerun-tasks` — только отладочная костыль. ADR `2026-10-04-configuration-cache-hardening` §A3.

**Добавил `TestTag` → пересобери каталог.** `Maestro/TAGS.md` — золотой файл: его
сгенерированная часть сверяется с `TestTags.kt`, и расхождение падает в
`TestTagsCatalogJvmTest` — то есть на полном JVM-прогоне (≈40 мин). Пересборка:

```bash
./gradlew :shared:jvmTest -PupdateGoldens=true   # переписывает сгенерированную часть TAGS.md
```

Полный прогон нужен, чтобы *переписать* файл, а не чтобы *узнать*, что он
устарел: сверку делает `TestTagsCatalogJvmTest`, и он стоит в гейтах.

Тесты пишутся в `shared/src/{jvmTest,commonTest}`, двойники — в `test/fakes/`
(fake, не моки). Скилл
`singularity-todo-test-helpers` — три формы теста; `singularity-todo-testable-vm` —
харнесс ViewModel-тестов; `singularity-todo-test-flaky-prevention` — правила, по
которым тест не становится плавающим.
