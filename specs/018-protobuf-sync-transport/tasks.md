---

description: "Task list for the Protobuf sync transport feature"
---

# Tasks: Бинарный (Protobuf) транспорт синхронизации

**Input**: Design documents from `specs/018-protobuf-sync-transport/`

**Prerequisites**: plan.md (обязателен), spec.md (обязателен для историй), research.md,
data-model.md, contracts/, quickstart.md

**Tests**: тесты обязательны — без них «второй провод» недоказуем. Тест пишется первым и обязан
падать до реализации.

**Формат**: `- [ ] [T001] [P?] [US?] Описание с путём к файлу`. `[P]` — задачу можно выполнять
параллельно (разные файлы, нет зависимостей). `[US]` — к какой пользовательской истории задача
относится; в фазах Setup, Foundational и Polish метки истории нет.

**Состояние**: чекбокс отражает фактическое состояние. `[x]` — работа выполнена и проверена в
PR #3782, `[ ]` — работа не выполнена (вне объёма этой функциональности). Критерий завершения
у каждой задачи — проверяемое условие, по которому работа считается законченной.

**Что не входит**: дефекты PR #3782 не исправляются этим списком — схема Protobuf, мост
значений, SQL-миграции, разбор версии протокола, HTTP-адаптер, маршруты ingress и тесты здесь
только описываются.

---

## Phase 1: Setup (общая инфраструктура)

**Цель**: завести новые модули в граф сборки и в инфраструктуру репозитория.

**Checkpoint**: модули видны сборке, инфраструктурные проверки проходят.

- [x] T001 Зарегистрировать модули `:sync-proto`, `:sync-ingress`, `:sync-integration` в `settings.gradle.kts` — критерий: `./gw :sync-proto:tasks` находит модуль, сборка проекта не ломается.
- [x] T002 [P] Задать новым модулям бюджет памяти в `config/docs/gradle-memory-budget.properties` — критерий: `python3 scripts/check-memory-budget.py` проходит.
- [x] T003 [P] Обновить списки исходников и определение изменённых модулей: `config/source-roots-excluded.tsv`, `config/source-roots-compilations.tsv`, `scripts/changed-modules.py` — критерий: `python3 scripts/check-source-roots.py` проходит, а `scripts/changed-modules.py` знает новые модули.

---

## Phase 2: Foundational (контракт — блокирует все истории)

**Цель**: описать формат сообщений один раз и получить из него типы.

**⚠️ КРИТИЧНО**: без контракта нет ни входной точки, ни клиента — обе стороны читали бы разные
схемы.

**Checkpoint**: контракт зафиксирован, типы генерируются, Buf-гейт зелёный — истории можно
начинать.

- [x] T004 Принять ADR контракта: строковый ключ типа документа, динамическое значение, присутствие значения, 64-битные числа, одна версия протокола — `docs/decisions/2026-12-18-the-sync-protobuf-contract-speaks-documents-as-values.md` — критерий: ADR принят, перечислены отвергнутые альтернативы, `singularity-adr validate` проходит.
- [x] T005 Принять ADR «второй провод — не вторая реализация»: где живёт общая логика и почему Protobuf-транспорт не может содержать своих правил — `docs/decisions/2026-12-18-the-protobuf-transport-is-a-second-wire.md` — критерий: ADR принят и `singularity-adr validate` проходит.
- [x] T006 Описать схему сообщений `proto/sync/v1/sync.proto`: push и ответ, патч, операции над полями, pull и страница, лента событий, отказ пакета, snapshot, capabilities; у каждого поля стабильный номер, номер поля не переиспользуется — критерий: `python3 scripts/check-buf-breaking.py` зелёный (формат, lint, build, breaking) и ни одно поле не меняет смысл по умолчанию.
- [x] T007 Создать модуль `:sync-proto` с генерацией Kotlin-моделей через Wire из единственной копии схемы — `sync-proto/build.gradle.kts` — критерий: `./gw :sync-proto:jvmTest` и `./gw :sync-proto:testAndroidHostTest` компилируют сгенерированные типы.
- [x] T008 [P] Написать тест моста значений: объекты остаются объектами, массивы — массивами, строки и логические значения сохраняются, `null` отличается от отсутствующего значения — `sync-proto/src/commonTest/kotlin/com/singularity/todo/sync/proto/v1/ValueJsonTest.kt` — критерий: тест написан и падает до появления моста (FR-010).
- [x] T009 Реализовать мост между JSON-представлением значения и Protobuf-значением — `sync-proto/src/commonMain/kotlin/com/singularity/todo/sync/proto/v1/ValueJson.kt` — критерий: тесты моста зелёные, `null` и отсутствие значения различимы в обе стороны, любое число переносится без потери значащих цифр, отсутствующее поле объекта остаётся отсутствующим, а отсутствующий элемент списка отвергается (FR-010).
- [x] T010 [P] Подключить Buf-гейт к обязательным проверкам репозитория — `scripts/check-buf-breaking.py`, `hk.pkl`, `.github/workflows/ci.yml` — критерий: гейт запускается и в локальном цикле проверок, и в CI.

---

## Phase 3: User Story 1 — Синхронизация по JSON (Priority: P1) 🎯 MVP

**Цель**: путь, которым сегодня пользуются пользователи, продолжает работать; аргументы сервера
собирает один общий код, а не «тот же, но отдельно».

**Independent Test**: изменить задачу по JSON — сервер применяет изменение прежним правилом,
ответ прежний. Бинарный провод для этой проверки не нужен.

### Tests for User Story 1 ⚠️

> **NOTE: Write these tests FIRST, ensure they FAIL before implementation**

- [x] T011 [P] [US1] Написать тест, что JSON-клиент собирает аргументы общим сборщиком, а не своей копией — `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncApiClientTest.kt` — критерий: тест падает, пока у клиента есть собственная сборка аргументов (FR-002).

### Implementation for User Story 1

- [x] T012 [US1] Вынести сборщики и читатели аргументов RPC в одно место — `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncRpcPayload.kt` — критерий: и JSON-клиент, и бинарный путь зовут один сборщик, второго сборщика в дереве нет (FR-002).
- [x] T013 [US1] Перевести JSON-клиент на общий сборщик, не меняя его поведение — `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SupabaseSyncApiClient.kt` — критерий: тесты JSON-клиента зелёные без изменения ожидаемых ответов, приложение по JSON работает как раньше (FR-003, SC-005).

**Checkpoint**: User Story 1 работает и проверяется отдельно — это MVP, который можно
показать и отдать в использование.

---

## Phase 4: User Story 2 — Синхронизация по Protobuf (Priority: P2)

**Цель**: бинарный провод как второй способ доставки тех же данных: бинарная входная точка и
клиент, которые не содержат собственных правил синхронизации.

**Independent Test**: один и тот же сценарий (изменение задачи) прогоняется по JSON и по
Protobuf, а ответы сравниваются. В модуле входной точки не должно быть ни одного правила
слияния.

### Tests for User Story 2 ⚠️

> **NOTE: Write these tests FIRST, ensure they FAIL before implementation**

- [x] T014 [P] [US2] Написать контрактный тест транспорта: один сценарий через оба клиента, сравнение ответов **и** аргументов, дошедших до сервера — `sync-ingress/src/test/kotlin/com/singularity/todo/sync/ingress/SyncTransportContractTest.kt` — критерий: тест падает, пока ответы или аргументы расходятся (SC-001).
- [x] T015 [P] [US2] Написать тест маршрутов входной точки: запрос без заголовка авторизации отклоняется до чтения тела — `sync-ingress/src/test/kotlin/com/singularity/todo/sync/ingress/SyncIngressRoutesTest.kt` — критерий: тест падает до реализации маршрутов (FR-005).
- [x] T016 [P] [US2] Написать тест маппинга протокольной модели в контракт и обратно — `shared/src/commonTest/kotlin/com/singularity/todo/core/sync/binary/SyncProtoMapperTest.kt` — критерий: тест падает до появления маппинга; патч, страница ленты, отказ и снимок проходят туда-обратно без потерь (FR-003).

### Implementation for User Story 2

- [x] T017 [US2] Принять ADR бинарной входной точки: почему отдельный JVM/Ktor-сервис, а не edge function и не второй путь внутри API — `docs/decisions/2026-12-18-the-binary-sync-ingress-is-a-kotlin-service.md` — критерий: ADR принят, `singularity-adr validate` проходит.
- [x] T018 [US2] Создать модуль `:sync-ingress` с маршрутами приёма бинарных запросов — `sync-ingress/build.gradle.kts`, `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/SyncIngressRoutes.kt`, `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/Main.kt` — критерий: `./gw :sync-ingress:test` зелёный, сервис поднимается и отвечает.
- [x] T019 [US2] Реализовать декодирование запроса и кодирование ответа без бизнес-логики — `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/SyncIngressCodec.kt` — критерий: в модуле нет ни слияния, ни проверок, ни идемпотентности, ни копии SQL/RPC-логики (FR-003, FR-004).
- [x] T020 [US2] Передавать заголовок авторизации вызывающей стороны дословно, не владеть сервисной учётной записью, не принимать идентификатор владельца — `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/AuthenticatedSyncRpc.kt`, `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/PostgrestAuthenticatedSyncRpc.kt` — критерий: запрос без заголовка отклоняется до чтения тела, в конфигурации нет ключа с правами администратора, ни один маршрут не принимает идентификатор владельца (FR-005).
- [x] T021 [US2] Нести отказ пакета как ответ, а не как исключение — `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/SyncIngressFailure.kt` — критерий: клиент отличает «сервер отказал» от «сервера нет», поставленное в очередь не теряется (FR-006).
- [x] T022 [US2] Реализовать маппинг протокольной модели в контракт и обратно — `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/SyncProtoMapper.kt` — критерий: тесты маппинга зелёные (FR-003).
- [x] T023 [US2] Реализовать бинарного клиента как реализацию того же интерфейса, что и JSON-клиент — `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/ProtobufSyncApiClient.kt` — критерий: движок синхронизации не отличает клиентов, JSON остаётся умолчанием, клиент не подключается к приложению (FR-001, FR-015).
- [x] T024 [US2] Сделать транспортный порт носителем байтов: ни идентификатора пользователя, ни user id в его параметрах — `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/SyncBinaryTransport.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/KtorSyncBinaryTransport.kt` — критерий: `shared/src/jvmTest/kotlin/com/singularity/todo/arch/SyncTransportIdentityTest.kt` зелёный (FR-005).
- [x] T025 [US2] Сводить отказ к той же ошибке приложения, что и у JSON-клиента — `shared/src/commonTest/kotlin/com/singularity/todo/core/sync/binary/ProtobufSyncApiClientTest.kt` — критерий: тест зелёный, текст и тип ошибки совпадают с JSON-проводом (FR-006).
- [x] T026 [P] [US2] Добавить архитектурный тест «Protobuf-типы не проникают в feature-код» — `shared/src/jvmTest/kotlin/com/singularity/todo/arch/SyncProtobufTypesStayOutOfFeaturesTest.kt` — критерий: тест зелёный и умеет падать на заведомо нарушающем примере (FR-011, SC-003).

**Checkpoint**: User Story 2 работает и проверяется отдельно — оба провода дают одинаковый
ответ на один и тот же сценарий.

---

## Phase 5: User Story 3 — Повтор, отказ и версия на обоих проводах (Priority: P3)

**Цель**: сетевая ошибка, повтор запроса и разные версии протокола не должны вести себя
по-разному в зависимости от провода.

**Independent Test**: повтор одного и того же изменения по обоим проводам, пакет с
неподдерживаемой версией по обоим проводам, запрос без версии по обоим проводам.

### Tests for User Story 3 ⚠️

> **NOTE: Write these tests FIRST, ensure they FAIL before implementation**

- [x] T027 [P] [US3] Написать тест повторного применения на обоих проводах: повтор возвращает исходный ответ, данные не меняются второй раз — `shared/src/commonTest/kotlin/com/singularity/todo/core/sync/binary/ProtobufSyncApiClientTest.kt` — критерий: тест падает, пока повтор применяется дважды (FR-007).
- [x] T028 [P] [US3] Написать серверный тест повторного применения: уже применённый патч отвечает из таблицы идемпотентности и ничего не мутирует — `infra/supabase/tests/2026-12-18-sync-protocol-compatibility.sql` — критерий: тест падает до появления серверной политики (FR-007).

### Implementation for User Story 3

- [x] T029 [US3] Проверять версию протокола на сервере до применения изменений: пакет с неподдерживаемой версией отклоняется целиком, без частичного применения; отсутствие версии обрабатывается по legacy-правилам, а явно переданная некорректная версия не считается legacy — `infra/supabase/migrations/2026-12-18-sync-protocol-compatibility.sql` — критерий: неподдерживаемая версия не оставляет следов в данных, поддерживаемая legacy-версия работает (FR-008, FR-009).
- [x] T030 [US3] Разбирать машинно-читаемый отказ версии одинаково на обоих проводах: «нужно обновление» отличается от «сервер занят» — `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncProtocol.kt` — критерий: клиент различает отказ версии и временную ошибку на обоих проводах (FR-008).
- [x] T031 [US3] Проверить на настоящей PostgreSQL, что оба провода дают одинаковый документ, событие, курсор, общий кэш идемпотентности и одинаковую изоляцию аккаунтов — `sync-integration/src/test/kotlin/com/singularity/todo/sync/integration/PostgresSyncTransportIntegrationTest.kt` — критерий: все пять проверок зелёные на базе со схемой синхронизации (FR-016, SC-002).
- [x] T032 [US3] Оставить набор против базы opt-in и вне `check`: без базы он падает, а не зеленеет молча — `sync-integration/build.gradle.kts` — критерий: без `-Psync.postgres.dsn=…` задача падает (FR-016).

**Checkpoint**: все три истории работают независимо; расхождения между проводами пойманы
заранее, а не в конфликте у пользователя.

---

## Phase 6: User Story 4 — Protobuf остаётся единственным проводом (Priority: P4)

**Цель**: конечное состояние — в приложении один клиент синхронизации, бинарный. JSON-клиент
удаляется последним шагом, когда условия готовы.

**Independent Test**: в собранном приложении нет ни JSON-клиента, ни настройки выбора
транспорта; весь трафик синхронизации идёт через Protobuf, синхронизация работает.

**Зависимость**: метрики раскатки и окно поддержки старых клиентов поставляются работой #3764 —
без них шаг удаления не выполняется.

### Implementation for User Story 4

- [x] T033 [US4] Принять ADR «Protobuf заменяет JSON в приложении»: почему удаляется клиентский JSON-провод, а серверный API остаётся — `docs/decisions/2026-12-18-the-app-syncs-over-the-binary-wire.md` — критерий: ADR принят, перечислены отвергнутые альтернативы, гейты корпуса ADR проходят. Проверено: `singularity-adr validate` проходит.
- [x] T034 [US4] Подключить бинарного клиента к приложению за настройкой, JSON оставить умолчанием — `shared/src/commonMain/kotlin/com/singularity/todo/core/di/SyncDiModule.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/RoutingSyncApiClient.kt` — критерий: настройка выбирает транспорт, по умолчанию JSON, откат — переключение настройки (FR-015). Отклонение: «настройка» — это адрес бинарного входа в конфигурации проекта; чистка адреса и есть откат.
- [x] T035 [P] [US4] Написать тест выбора транспорта и отката — `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncTransportSelectionTest.kt` — критерий: тест зелёный и падает, если настройка игнорируется или откат не работает.
- [ ] T036 [US4] Сделать Protobuf умолчанием, JSON оставить запасным путём — `shared/src/commonMain/kotlin/com/singularity/todo/core/di/SyncDiModule.kt` — критерий: по умолчанию Protobuf, JSON включается настройкой, поведение обоих путей совпадает. Не выполнено: умолчанием Protobuf можно сделать только после того, как бинарный вход развёрнут у пользователей — иначе синхронизация у пользователей без входа перестанет работать. Отложено вместе с T038.
- [x] T037 [US4] Проверить условия удаления: доля Protobuf-трафика, отсутствие падений, истёкшее окно поддержки — `scripts/check-sync-json-removal.py`, `config/sync-rollout-state.json` — критерий: несработавшее условие останавливает удаление, а не игнорируется (FR-019). Отклонение: условия проверяет гейт репозитория, а не Kotlin-файл: удаление JSON-клиента — это удаление кода, и условия должны остановить именно его. Гейт живёт в CI и в локальном наборе.
- [ ] T038 [US4] Удалить JSON-клиент и настройку выбора транспорта из приложения — `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SupabaseSyncApiClient.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/di/SyncDiModule.kt` — критерий: в приложении нет JSON-клиента и настройки транспорта, весь трафик идёт по Protobuf, синхронизация работает (FR-017, SC-006). Отложено: бинарный вход ещё нигде не развёрнут, и удаление JSON-клиента оставит пользователей без синхронизации. Условия удаления описаны в ADR `2026-12-18-the-app-syncs-over-the-binary-wire.md` и проверяются гейтом `scripts/check-sync-json-removal.py` (T037); метрики и окно поддержки — работа #3764.
- [x] T039 [US4] Проверить, что серверный API не тронут: ingress зовёт те же RPC-функции теми же аргументами, схема и RLS прежние — `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/PostgrestAuthenticatedSyncRpc.kt`, `infra/supabase/migrations/` — критерий: ingress работает без правок в SQL/RPC, старые клиенты на JSON продолжают обслуживаться (FR-018, FR-020). Эта история не меняла ни SQL, ни RLS: миграция совместимости версии протокола относится к #3760, а не к User Story 4.
- [x] T040 [US4] Описать конечное состояние в документации: один провод, сервер не изменился — `docs/architecture/sync.md` — критерий: раздел отвечает на вопрос «что осталось после удаления JSON» без чтения кода.

**Checkpoint**: в приложении остался один провод, сервер не тронут, откат на старых версиях
не нужен.

---

## Phase 7: Polish (документация, наблюдаемость, границы)

**Цель**: зафиксировать договорённости, которые иначе живут только в коде, и явно очертить
границы этой работы.

- [x] T041 [P] Описать два транспорта и границы их ответственности — `docs/architecture/sync.md` — критерий: раздел отвечает на вопрос «кто за что отвечает» без чтения кода.
- [x] T042 [P] Считать операции транспорта, не записывая payload, документы и токены — `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/SyncTransportMetrics.kt` — критерий: метрики содержат только вид транспорта, операцию и исход (FR-012, SC-004).
- [x] T043 [P] Пересобрать digest решений — `scripts/refresh-decisions-digest.py` — критерий: digest включает новые ADR.
- [x] T044 [P] Зафиксировать неподключённый бинарный клиент в baseline неподключённых поверхностей — `scripts/find-unwired-surfaces-baseline.txt` — критерий: `python3 scripts/find-unwired-surfaces.py` не даёт блокирующих замечаний.
- [x] T045 Проверить, что локальное хранилище, формат backup и набор платформ не изменились: Room не зависит от Protobuf, iOS не добавлен — `shared/src/commonMain/kotlin/com/singularity/todo/core/database/` — критерий: ни один файл хранилища не импортирует Protobuf-типы, модулей iOS в `settings.gradle.kts` нет (FR-013, FR-014).
- [x] T046 Зафиксировать в контракте правила переноса чисел и присутствия — `specs/018-protobuf-sync-transport/contracts/sync-v1.md` — критерий: контракт описывает, чем целое отличается от десятичной записи, как проверяется текст числа и что происходит с отсутствующим полем и элементом (FR-010).

---

## Phase 8: Корректирующая доработка (после ревью PR #3782)

**Цель**: два дефекта, найденные ревью: перенос числа терял цифры, а доказательство
авторизационной границы выдавало подделку за проверку.

**Checkpoint**: число переносится без потери цифр; значение, которое нельзя прочитать, отвергается на
границе; авторизация доказана настоящим сервером.

- [x] T050 Написать падающие тесты на точность чисел: `9007199254740993`, `9223372036854775808`, отрицательное целое за пределами 64-битного диапазона, `0.10000000000000001`, большое десятичное число, экспоненциальная форма, обычные целые и дробные — `sync-proto/src/commonTest/kotlin/com/singularity/todo/sync/proto/v1/ValueJsonTest.kt` — критерий: тесты падают до исправления и падают именно из-за потери цифр.
- [x] T051 Убрать дробное поле из контракта: номер `4` и имя `double_value` зарезервированы, десятичная запись числа едет в новом поле — `proto/sync/v1/sync.proto` — критерий: `python3 scripts/check-buf-breaking.py` зелёный, а смысл числа под старым номером не изменился.
- [x] T052 Переписать мост значений: число переносится точно, отсутствующее поле объекта остаётся отсутствующим, отсутствующий элемент списка отвергается, а явный `null` сохраняется — `sync-proto/src/commonMain/kotlin/com/singularity/todo/sync/proto/v1/ValueJson.kt` — критерий: тесты моста зелёные, а нечитаемое значение не превращается в данные пользователя (FR-010).
- [x] T053 Отказать нечитаемое значение на границе: запрос со сломанным значением — 400 и ничего не применено; сломанный ответ — `sync.malformed_response`, а очередь патчей не теряется — `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/SyncIngressCodec.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/ProtobufSyncApiClient.kt` — критерий: тесты ingress и клиента зелёные.
- [x] T054 Доказать авторизационную границу через настоящий PostgREST: подписанный токен, одинаковый `auth.uid()` на обоих проводах, одно и то же состояние сервера на обоих проводах, отказ по чужой подписи, отказ без личности, невидимость чужих данных, запрет назвать чужого владельца в запросе, раздельность аккаунтов по политике RLS — `sync-integration/src/test/kotlin/com/singularity/todo/sync/integration/PostgrestAuthorizationIntegrationTest.kt` — критерий: набор проходит против живого PostgREST, отказ по подписи доказан ответом 401 сервера, а `apikey` во всех запросах — publishable-ключ роли `anon` (FR-018, FR-020, FR-022).
- [x] T055 Развести два набора интеграционных проверок: SQL-инварианты и авторизация — разные задачи сборки, каждая падает без своих параметров и ни одна не пропускает молча — `sync-integration/build.gradle.kts` — критерий: `integrationTest` и `postgrestIntegrationTest` запускаются по отдельности и без параметров падают, а не зеленеют.
- [x] T056 Обновить спецификацию, контракт и решение под новое представление числа — `specs/018-protobuf-sync-transport/spec.md`, `specs/018-protobuf-sync-transport/data-model.md`, `specs/018-protobuf-sync-transport/contracts/sync-v1.md`, `specs/018-protobuf-sync-transport/research.md`, `docs/decisions/` — критерий: FR-010 требует переноса без потери цифр, контракт описывает правила чисел, решение записано и `singularity-adr validate` проходит.
- [x] T057 Отказать нечитаемое значение на маршруте: запрос, в котором значение нельзя прочитать, — 400, и база о нём не спрашивается вовсе — `sync-ingress/src/test/kotlin/com/singularity/todo/sync/ingress/SyncIngressRoutesTest.kt` — критерий: тест маршрута зелёный, а счётчик вызовов backend остаётся нулевым (FR-021).
- [x] T058 Сделать интеграционные наборы независимыми от истории базы: первичный ключ таблицы — это id сущности, поэтому строка, оставшаяся от прошлого прогона, отвергала бы запись и доказывала бы ничего — `sync-integration/src/test/kotlin/com/singularity/todo/sync/integration/PostgresSyncTransportIntegrationTest.kt`, `sync-integration/src/test/kotlin/com/singularity/todo/sync/integration/PostgrestAuthorizationIntegrationTest.kt` — критерий: оба набора проходят, когда в базе лежит строка с прежним id.

---

## Phase 9: Корректирующая доработка (вторая ревизия PR #3782)

**Цель**: ingress больше не читает тело запроса без предела и не ждёт базу без предела; патч, не
сказавший о версии протокола, остаётся таким; падение `JvmSecureStorageKeyringTest` в CI
классифицировано и устранено.

**Checkpoint**: тело больше предела — 413 и база о нём не спрашивается; база, которая молчит,
приводит к таймауту, а не к висящему запросу; версия, о которой не сказали, не подставляется;
тест keyring не зависит от глобального `user.home`.

- [x] T059 Написать падающие тесты на предел тела: тело в пределах лимита проходит, тело больше лимита с заявленной длиной и без неё — 413, а счётчик вызовов backend остаётся нулевым — `sync-ingress/src/test/kotlin/com/singularity/todo/sync/ingress/SyncIngressRoutesTest.kt` — критерий: тесты падают до исправления (body читается целиком, backend вызывается) и зеленеют после (FR-023).
- [x] T060 Ограничить чтение тела запроса: чтение по частям с остановкой на пределе, заявленная длина проверяется заранее, фактически прочитанные байты считаются всегда, тело не попадает в логи — `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/SyncIngressRoutes.kt` — критерий: предел зафиксирован в одном месте, ответ 413, база не вызвана (FR-023).
- [x] T061 Написать падающие тесты на upstream: молчащая база приводит к таймауту, запрос уходит один раз, клиент закрывается вместе с сервисом — `sync-ingress/src/test/kotlin/com/singularity/todo/sync/ingress/SyncIngressTimeoutTest.kt` — критерий: тесты падают до исправления (вызов висит) и зеленеют после (FR-024).
- [x] T062 Задать конечные таймауты upstream-клиента и закрывать клиент при остановке сервиса; повторов RPC не добавлять — `sync-ingress/src/main/kotlin/com/singularity/todo/sync/ingress/Main.kt` — критерий: у клиента есть конечные таймауты соединения, запроса и сокета, клиент закрывается при остановке, а число обращений к базе равно одному (FR-024).
- [x] T063 Сохранить отсутствие версии протокола: патч, не сказавший о версии, доходит до аргументов RPC без версии; версия, названная явно, остаётся названной — `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncProtocol.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncRpcPayload.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/SyncProtoMapper.kt` — критерий: в аргументах RPC ключ `protocolVersion` отсутствует у legacy-патча и присутствует у названной версии, а JSON-транспорт не меняется ни на байт (FR-009).
- [x] T064 Классифицировать падение `JvmSecureStorageKeyringTest` и устранить его причину: тест выводит ключ хранилища из глобального `user.home`, который меняет соседний тест в том же JVM — `shared/src/jvmTest/kotlin/com/singularity/todo/core/security/JvmSecureStorageKeyringTest.kt` — критерий: материал ключа закреплён за тестом, тест проходит и на base-коммите, и на ветке PR, а причина падения зафиксирована в отчёте.
- [x] T065 Зафиксировать решение и обновить архитектурную документацию — `docs/decisions/2026-12-19-the-ingress-bounds-the-request-and-the-upstream.md`, `docs/architecture/sync.md`, `specs/018-protobuf-sync-transport/spec.md` — критерий: решение записано, `singularity-adr validate` проходит, а документ архитектуры говорит про предел тела и таймауты.

---

## Вне объёма этой работы (не выполняется здесь)

**Цель**: зафиксировать, что дальше делается отдельно, чтобы это не сделали «по пути».

- [ ] T047 Собрать метрики раскатки: вид транспорта, доля Protobuf-трафика, версия протокола, версия приложения, набор возможностей — работа **#3764**; место появления: `shared/src/commonMain/kotlin/com/singularity/todo/core/sync/binary/SyncTransportMetrics.kt` — критерий: метрики различают трафик JSON и Protobuf и не содержат пользовательских данных.
- [ ] T048 Ввести окно поддержки старых клиентов и процедуру отката — работа **#3764**; место появления: `docs/architecture/sync.md` — критерий: окно зафиксировано, критерии измеримы, процедура отката описана.
- [ ] T049 Определить политику эволюции полей документов — работа **#3762**; место появления: новый ADR в `docs/decisions/` — критерий: ADR говорит, что Buf проверяет и что не проверяет; ломающее изменение поля ловится в CI или классифицируется как версионированная миграция.

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: без зависимостей — можно начинать сразу.
- **Foundational (Phase 2)**: зависит от Phase 1 — блокирует все истории. Без схемы сообщений
  клиент и входная точка читали бы разные форматы.
- **User Stories (Phase 3–6)**: зависят от завершения Phase 2.
  - User Story 1 (P1) — не зависит от других историй.
  - User Story 2 (P2) — зависит от User Story 1 (использует общий сборщик аргументов).
  - User Story 3 (P3) — зависит от User Story 1 и User Story 2 (проверяет оба провода).
- **User Story 4 (P4)**: зависит от User Story 2 (клиент-компонент) и от работы #3764 (метрики
  и окно поддержки — условие шага удаления).
- **Polish (Phase 7)**: зависит от завершения нужных историй.
- **Вне объёма**: выполняется отдельными работами #3764 и #3762.

### User Story Dependencies

- **User Story 1 (P1)**: начинается сразу после Foundational; проверяется отдельно — MVP.
- **User Story 2 (P2)**: начинается после User Story 1; проверяется отдельно сравнением с JSON-проводом.
- **User Story 3 (P3)**: начинается после User Story 2; проверяется отдельно повтором, отказом и версией на обоих проводах.
- **User Story 4 (P4)**: начинается после User Story 2 и после того, как работа #3764 поставит
  метрики и окно поддержки; проверяется отдельно — в приложении остался один провод.

### Within Each User Story

- Тесты пишутся первыми и обязаны падать до реализации.
- Контракт и схема идут раньше маппинга: маппинг без схемы — угадывание.
- Общий сборщик аргументов идёт раньше клиента и входной точки: иначе у каждого появится свой.
- Кодек — раньше маршрутов: маршруту без кодека нечего принимать.
- Ядро реализации — раньше интеграционных проверок.

### Parallel Opportunities

- Все задачи Setup, помеченные `[P]`, идут вместе: T002, T003.
- В Foundational параллельны: T008 (тест моста) и T010 (Buf-гейт).
- В User Story 2 параллельны тесты T014, T015, T016 и архитектурный тест T026.
- В User Story 3 параллельны тесты T027 и T028.
- В User Story 4 параллельны T033 (ADR) и T035 (тест выбора транспорта).
- В Polish параллельны T041, T042, T043, T044.
- Разные истории в целом не параллельны: каждая следующая опирается на предыдущую.

---

## Parallel Example: User Story 1

```text
Task: "T011 [P] [US1] Написать тест, что JSON-клиент собирает аргументы общим сборщиком — shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncApiClientTest.kt"

Task: "T013 [US1] Перевести JSON-клиент на общий сборщик — shared/src/commonMain/kotlin/com/singularity/todo/core/sync/SupabaseSyncApiClient.kt"
```

## Parallel Example: User Story 2

```text
Task: "T014 [P] [US2] Контрактный тест транспорта — sync-ingress/src/test/kotlin/com/singularity/todo/sync/ingress/SyncTransportContractTest.kt"
Task: "T015 [P] [US2] Тест маршрутов входной точки — sync-ingress/src/test/kotlin/com/singularity/todo/sync/ingress/SyncIngressRoutesTest.kt"
Task: "T016 [P] [US2] Тест маппинга протокольной модели — shared/src/commonTest/kotlin/com/singularity/todo/core/sync/binary/SyncProtoMapperTest.kt"
Task: "T026 [P] [US2] Архитектурный тест «Protobuf-типы не проникают в feature-код» — shared/src/jvmTest/kotlin/com/singularity/todo/arch/SyncProtobufTypesStayOutOfFeaturesTest.kt"
```

## Parallel Example: User Story 3

```text
Task: "T027 [P] [US3] Тест повторного применения на обоих проводах — shared/src/commonTest/kotlin/com/singularity/todo/core/sync/binary/ProtobufSyncApiClientTest.kt"
Task: "T028 [P] [US3] Серверный тест повторного применения — infra/supabase/tests/2026-12-18-sync-protocol-compatibility.sql"
```

## Parallel Example: User Story 4

```text
Task: "T033 [US4] Принять ADR «Protobuf заменяет JSON в приложении» — docs/decisions/"
Task: "T035 [P] [US4] Написать тест выбора транспорта и отката — shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncTransportSelectionTest.kt"
```

---

## Implementation Strategy

### MVP First (User Story 1 Only)

1. Complete Phase 1: Setup
2. Complete Phase 2: Foundational (CRITICAL — блокирует все истории)
3. Complete Phase 3: User Story 1
4. **STOP and VALIDATE**: проверить User Story 1 независимо — приложение по-прежнему
   синхронизируется по JSON, а аргументы сервера собирает один код
5. Deliver: MVP готов, бинарный провод ещё не подключён

### Incremental Delivery

1. Setup + Foundational → контракт есть, стороны могут говорить на одном формате.
2. User Story 1 → JSON работает, общие аргументы на месте (MVP).
3. User Story 2 → появляется бинарный провод, поведение не меняется.
4. User Story 3 → повтор, отказ и версия ведут себя одинаково на обоих проводах.
5. User Story 4 → переход на один провод: настройка → умолчание → удаление JSON.
6. Polish → договорённости записаны, границы работы очерчены.

### Parallel Team Strategy

С двумя исполнителями:

1. Оба проходят Setup + Foundational вместе.
2. Затем: исполнитель A — User Story 2 (входная точка и её тесты), исполнитель B — User
   Story 2 (клиент, маппинг и его тесты); T014/T015 и T016/T021 делятся по файлам.
3. User Story 3 выполняется после того, как оба провода существуют.
4. User Story 4 выполняется после #3764: без метрик и окна поддержки удаление не начинается.

---

## Notes

- `[P]` — разные файлы, нет зависимостей; `[US]` — пользовательская история из `spec.md`.
- Задачи T001–T032 и T041–T046 выполнены в PR #3782; чекбокс `[x]` фиксирует выполненное и
  проверенное.
- Задачи T033–T035, T037, T039 и T040 (User Story 4) выполнены: бинарный клиент подключён за
  адресом входа в конфигурации проекта, откат есть, условия удаления JSON проверяет гейт, сервер
  не тронут, документация описывает конечное состояние.
- Задачи T036 и T038 (User Story 4) остались незакрытыми: это сам переход на один провод. Бинарный
  вход ещё нигде не развёрнут, поэтому JSON-клиент остаётся в коде, а его удаление закрыто
  гейтом до тех пор, пока не появятся измеренные цифры (#3764).
- Задачи T047–T049 оставлены незакрытыми намеренно: метрики раскатки и окно поддержки старых
  клиентов — работа #3764, политика полей документов — работа #3762. Они не входят в эту
  функциональность и не должны попасть в неё «по пути».
- Задачи T050–T058 — корректирующая доработка после ревью PR #3782: перенос числа без потери цифр и
  доказательство авторизационной границы настоящим PostgREST. Они закрывают те два места, где
  первая версия функциональности обещала меньше, чем делала.
- FR-013 (формат хранилища и backup не меняется) и FR-014 (платформы — Android и JVM Desktop,
  без iOS) — запреты, которые проверяются ОТСУТСТВИЕМ изменений; они вынесены в задачу T045,
  а не в отдельные работы.
- Задача закрывается, только когда её сценарий проходит по production-пути (конституция IX):
  путь, до которого нельзя дойти из приложения, задачей не считается выполненным.
- Спецификация описывает целевую архитектуру. Расхождения между «как сейчас» и «как должно
  быть» перечислены в разделе «Что уже реализовано и что осталось целевым» файла `spec.md`.
