# Tasks: Protobuf Backup — версионированная нагрузка и политика совместимости

**Input**: Design documents from `/specs/017-protobuf-backup/`

**Prerequisites**: plan.md (required), spec.md (required for user stories), research.md,
data-model.md, contracts/backup-archive-format.md, quickstart.md

**Tests**: тестовые задачи **обязательны** для этой фичи: критерии успеха SC-001…SC-008 в
`spec.md` требуют автоматической проверки (полный круг по всем полям DTO, снимок базы до/после
каждого отказа, сканирование исходников на границу слоя кодировки, паритет DTO ↔ схема).
Задачи тестов идут **внутри** фазы своей истории и пишутся первыми.

**Organization**: задачи сгруппированы по пользовательским историям, чтобы каждую можно было
реализовать, проверить и выпустить независимо.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: задача может идти параллельно (другой файл, нет зависимостей от незавершённых задач)
- **[Story]**: к какой пользовательской истории относится задача (US1…US8)
- в описании указан точный путь файла

**Пути проекта**: `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/` — слой формата;
`shared/src/commonMain/kotlin/com/singularity/todo/feature/backup/` — слой представления отказа;
`shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/` — тесты формата;
`shared/src/jvmTest/kotlin/com/singularity/todo/arch/` — сканирующие тесты архитектуры;
`shared/src/commonTest/kotlin/com/singularity/todo/feature/backup/` — тесты представления отказа.

---

## Phase 1: Setup (Shared Infrastructure)

**Purpose**: убедиться, что инфраструктура формата действительно та, которую описывает план
(единственный файл схемы, Wire в commonMain, версии в одном месте), и зафиксировать целевые
правила в документации до того, как начнётся изменение поведения.

- [x] T001 Проверить и привести в соответствие с планом подключение Wire: единственный файл схемы
  `shared/src/commonMain/proto/backup.proto`, `wire { sourcePath { srcDir("src/commonMain/proto") } }`,
  зависимость `wire-runtime` в `shared/build.gradle.kts`; убедиться, что второго файла схемы
  нагрузки в репозитории нет
- [x] T002 [P] Описать в `docs/architecture/backup.md` четыре независимых номера версии
  (версия формата архива, версия схемы строк, версия схемы нагрузки, версия приложения) и правило:
  версия схемы нагрузки не равна версии приложения
- [x] T003 [P] Зафиксировать целевую стратегию по неизвестным полям Protobuf (отказ по версии
  схемы нагрузки + механический паритет DTO ↔ схема; сохранение неизвестных полей не является
  целью) в `docs/architecture/backup-protobuf-audit.md`
- [x] T004 [P] Привести `docs/how-to/backup-recovery-runbook.md` в соответствие с новой
  классификацией отказов (версия формата / версия схемы строк / версия схемы нагрузки /
  кодировка / контрольная сумма / несоответствие манифеста и нагрузки / повреждение / несогласованное содержимое)

**Checkpoint**: инфраструктура и правила версионирования описаны; код не менялся.

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: закрыть те пробелы между текущей реализацией и спецификацией, которые блокируют любую
историю: сверка счётчиков манифеста с нагрузкой, паритет DTO ↔ схема, граница слоя кодировки и
адресуемость отказов.

**⚠️ CRITICAL**: ни одна пользовательская история не может быть начата, пока эта фаза не закрыта —
FR-008, FR-033, FR-039 и SC-004/SC-007/SC-008 проверяются именно этими задачами.

- [x] T005 Добавить класс отказа `BackupPayloadError.ManifestCountsMismatch` (названные ожидаемые и
  фактические счётчики по видам) в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadError.kt`
- [x] T006 Добавить сверку счётчиков манифеста с фактическим составом нагрузки в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupDomain.kt` (сравнение всех
  видов из `EntityCounts`, отказ — `BackupPayloadError.ManifestCountsMismatch`)
- [x] T007 Вызвать сверку счётчиков в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt` **после** декодирования
  и миграции, но **до** первой записи в хранилище (`unitOfWork.write`), чтобы отказ FR-008 не
  оставлял изменённых данных
- [x] T008 [P] Добавить тест паритета DTO ↔ схема в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtoDtoParityTest.kt`: ни одно поле
  DTO не остаётся без места в `shared/src/commonMain/proto/backup.proto`, ни одно поле схемы — без
  места в DTO (SC-008), присутствие `optional` различается от значения по умолчанию (FR-021)
- [x] T009 [P] Добавить сканирующий тест границы слоя кодировки в
  `shared/src/jvmTest/kotlin/com/singularity/todo/arch/BackupEncodingBoundaryTest.kt`: вне
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/` нет обращений к `com.squareup.wire`,
  к сгенерированным `BackupPayloadProto*` и к `BackupFormat.protobuf_schema_version` (SC-007)
- [x] T010 Добавить коды отказа для несогласованности манифеста и нагрузки и для неизвестной
  кодировки, неподдерживаемой версии схемы нагрузки, повреждённой нагрузки в
  `shared/src/commonMain/kotlin/com/singularity/todo/feature/backup/BackupFailure.kt`
- [x] T011 Сопоставить с кодами и понятными текстами все отказы слоя нагрузки, которые сейчас не
  имеют собственного кода (`UnsupportedPayloadSchemaVersion`, `UnknownPayloadEncoding`,
  `MalformedPayload`, `ForeignProfileOwnership`, `UnknownChatRole`, `UnknownChatStatus`,
  `InvalidChatTranscript`, `ManifestCountsMismatch`) в
  `shared/src/commonMain/kotlin/com/singularity/todo/feature/backup/BackupFailure.kt` — ни один отказ
  не должен сводиться к общему «ошибка импорта» (FR-039)

**Checkpoint**: FR-008, FR-033, FR-039 и SC-004/SC-007/SC-008 обеспечены механизмом и покрыты
проверками; истории можно начинать.

---

## Phase 3: User Story 1 — Создать новый резервный архив (Priority: P1) 🎯 MVP

**Goal**: новый экспорт пишет версионированную Protobuf-нагрузку, манифест объявляет кодировку
`protobuf` и версию схемы нагрузки, а байты нагрузки детерминированы и одинаковы на Android и
JVM Desktop.

**Independent Test**: экспорт с непустым аккаунтом → чтение манифеста архива: объявлена кодировка
`protobuf` и версия схемы нагрузки, запись нагрузки содержит двоичные байты, а не JSON-текст;
два экспорта одних и тех же строк дают побайтово одинаковую нагрузку.

### Tests for User Story 1

- [x] T012 [P] [US1] Проверить в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`, что
  манифест нового архива объявляет `payloadEncoding = "protobuf"` и ненулевую версию схемы
  нагрузки, а запись нагрузки не читается как JSON-текст
- [x] T013 [P] [US1] Проверить детерминизм байтов нагрузки в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`: два
  экспорта одних и тех же строк дают одинаковые байты нагрузки (эквивалентность Android и JVM
  Desktop обеспечивается тем, что кодек живёт в `commonMain`, и проверяется тестом границы T009)
- [x] T014 [P] [US1] Проверить в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupExportAtomicityTest.kt`, что
  неудачный экспорт (нет места, отмена) оставляет предыдущий архив целым, а полузаписанного рядом
  нет (FR-036)

### Implementation for User Story 1

- [x] T015 [US1] Убедиться, что `BackupExporter` в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupExporter.kt` сериализует
  нагрузку только через Protobuf-кодек и собирает манифест с кодировкой `protobuf` и версией схемы
  нагрузки
- [x] T016 [US1] Убедиться, что в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt` и
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupExporter.kt` не осталось пути
  записи JSON и переключателя кодировки экспорта (FR-010, FR-011)
- [x] T017 [US1] Проверить публикацию архива в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupExporter.kt`: запись во временный
  артефакт, проверка целостности и публикация только целого архива (FR-036)

**Checkpoint**: US1 работает независимо: новый архив — Protobuf, детерминированный, публикуемый
целиком.

---

## Phase 4: User Story 2 — Восстановить данные из Protobuf-архива (Priority: P1)

**Goal**: восстановление из Protobuf-архива возвращает все строки всех видов со всеми значениями,
включая связи, удаления и вложения, одной транзакцией.

**Independent Test**: экспорт → импорт в чистое хранилище → экспорт снова → сравнение всех полей
всех типов строк (SC-002), снимок базы до/посде отказа (SC-003, SC-005).

### Tests for User Story 2

- [x] T018 [P] [US2] Проверить круг DTO → Protobuf → DTO по всем полям всех видов строк в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupPayloadProtobufTest.kt`,
  включая различение «значения нет» и «значение равно умолчанию» (FR-021, FR-025)
- [x] T019 [P] [US2] Проверить полный круг «экспорт → импорт → экспорт» с равенством значений всех
  полей в `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`
  (SC-002, INV-004)
- [x] T020 [P] [US2] Добавить тест восстановления всех видов строк в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupEveryKindRestoreTest.kt` на
  существующей фикстуре `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupEveryKindFixture.kt`:
  удалённые строки не появляются, файлы вложений записаны и совпадают с объявленным (FR-019)

### Implementation for User Story 2

- [x] T021 [US2] Проверить порядок в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt`: проверки
  совместимости и целостности → декодирование → миграция → сверка счётчиков → применение строк →
  применение связей → применение удалений → применение вложений, всё внутри одной транзакции
  (FR-030, FR-031, FR-034)
- [x] T022 [US2] Проверить откат в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupRestoreRollbackTest.kt`: сбой на
  середине восстановления не оставляет частично восстановленных строк, а файлы вложений
  возвращены в прежнее состояние (FR-035, INV-006, SC-003)

**Checkpoint**: US1 и US2 работают независимо: архив, написанный этой сборкой, восстанавливается
полностью и без потерь.

---

## Phase 5: User Story 3 — Восстановить данные из архива, созданного раньше (Priority: P1)

**Goal**: JSON-архивы, написанные до перехода, продолжают читаться: манифест без поля кодировки —
legacy-манифест, манифест с `payloadEncoding = "json"` — legacy-манифест; после legacy-восстановления
новый экспорт пишется в Protobuf и несёт полные данные.

**Independent Test**: взять все существующие JSON-фикстуры, восстановить каждую и сравнить с
ожидаемыми данными (SC-001).

### Tests for User Story 3

- [x] T023 [P] [US3] Проверить в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`
  восстановление legacy-архива, чей манифест вообще не объявляет кодировку: он читается как
  JSON, а не отклоняется как неизвестный (FR-006, FR-026)
- [x] T024 [P] [US3] Проверить в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`
  восстановление legacy-архива с явным `payloadEncoding = "json"` — результат эквивалентен первому
  случаю (FR-006)
- [x] T025 [P] [US3] Проверить в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`, что
  экспорт после legacy-восстановления написан в Protobuf и содержит полные данные (FR-010)

### Implementation for User Story 3

- [x] T026 [US3] Проверить маршрутизацию чтения в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt`: отсутствие
  поля кодировки трактуется как legacy-JSON, JSON-ридер остаётся в системе (FR-027, INV-002)
- [x] T027 [US3] Проверить связь жизни JSON-ридера с
  `BackupFormat.MIN_SUPPORTED_SCHEMA_VERSION` в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupFormat.kt` и
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt`: удаление
  ридера допустимо только отдельным решением, а не следствием имплементации (FR-027, PR-006)

**Checkpoint**: US3 работает независимо: архивы, созданные до перехода, восстанавливаются.

---

## Phase 6: User Story 4 — Отказ на повреждённом архиве, без потери своих данных (Priority: P1)

**Goal**: повреждённый, подделанный или несогласованный архив отклоняется до первой записи в
хранилище, причина названа, пользовательские данные и файлы вложений не изменены.

**Independent Test**: набор битых архивов (обрезанная нагрузка, неверная контрольная сумма,
чужой манифест, несовпадение счётчиков) → каждый отказ оставляет снимок базы и каталога вложений
неизменным (SC-003, SC-005).

### Tests for User Story 4

- [x] T028 [P] [US4] Проверить отказ на обрезанной нагрузке в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`:
  причина названа, данные не изменены (FR-018)
- [x] T029 [P] [US4] Проверить отказ на несовпадении контрольной суммы в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`:
  отказ происходит до декодирования, данные не изменены (FR-016, FR-017)
- [x] T030 [P] [US4] Проверить отказ на манифесте чужого приложения в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`:
  данные не изменены (FR-030)
- [x] T031 [P] [US4] Проверить отказ на несовпадении счётчиков манифеста и нагрузки в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`:
  отказ до изменения данных, снимок базы не изменился (FR-008, INV-008)

### Implementation for User Story 4

- [x] T032 [US4] Проверить порядок отказов в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt` и
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupDomain.kt`: ни одна проверка не
  выполняется после начала записи (FR-031, SC-005, INV-005)
- [x] T033 [US4] Проверить в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupRestoreRollbackTest.kt`
  сценарий сбоя на середине восстановления: в базе не остаётся частично восстановленных строк, а
  файлы вложений возвращены в прежнее состояние (FR-034, FR-035, INV-006)

**Checkpoint**: US4 работает независимо: любой повреждённый архив отклоняется, данные целы.

---

## Phase 7: User Story 5 — Отказ на неподдерживаемой версии (Priority: P2)

**Goal**: архив, чья версия формата, схемы строк или схемы нагрузки этой сборке неизвестна,
отклоняется с называнием найденной и поддерживаемой версий, до чтения строк.

**Independent Test**: собрать архивы с неподдерживаемой версией формата, версией схемы строк,
версией схемы нагрузки и слишком старой версией схемы — и проверить отказ на каждом.

### Tests for User Story 5

- [x] T034 [P] [US5] Проверить отказ на версии формата новее поддерживаемой в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`:
  названы найденная и поддерживаемая версии (FR-037)
- [x] T035 [P] [US5] Проверить отказ на версии схемы строк новее поддерживаемой и на слишком старой
  версии схемы в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`:
  названы найденная и поддерживаемая версии (FR-037)
- [x] T036 [P] [US5] Проверить отказ на версии схемы нагрузки, не равной поддерживаемой, в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`: отказ
  происходит до того, как нагрузка прочитана (FR-030, FR-037)

### Implementation for User Story 5

- [x] T037 [US5] Проверить, что проверки версий в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupDomain.kt` и
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt` выполняются до
  декодирования строк, а версия схемы нагрузки сравнивается с
  `BackupFormat.protobuf_schema_version` независимо от версии схемы строк (FR-007, FR-015)

**Checkpoint**: US5 работает независимо: неизвестная версия — явный отказ, а не «прочитал как
получилось».

---

## Phase 8: User Story 6 — Отказ на неизвестной кодировке (Priority: P2)

**Goal**: кодировка нагрузки определяется исключительно манифестом; неизвестная кодировка и
противоречие между манифестом и байтами отклоняются без изменения данных.

**Independent Test**: манифест с неизвестной кодировкой, манифест `protobuf` с JSON-байтами,
манифест `json` с Protobuf-байтами — каждый случай отклоняется, данные не изменены.

### Tests for User Story 6

- [x] T038 [P] [US6] Проверить отказ на неизвестной кодировке манифеста в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`:
  причина называет неизвестную кодировку (FR-038)
- [x] T039 [P] [US6] Проверить отказ, когда манифест объявляет `protobuf`, а нагрузка внутри —
  JSON, и когда манифест объявляет `json`, а нагрузка — Protobuf, в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`:
  данные не изменены (FR-014)

### Implementation for User Story 6

- [x] T040 [US6] Проверить в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt`, что маршрут
  чтения выбирается только по манифесту и что в коде нет определения кодировки по содержимому
  байтов (FR-013, FR-032)

**Checkpoint**: US6 работает независимо: система не угадывает кодировку.

---

## Phase 9: User Story 7 — Отказ на несовместимом содержимом (Priority: P2)

**Goal**: нагрузка, которая не сходится (строка без идентичности, неизвестный вид удаления,
ссылка на отсутствующую строку), отклоняется до записи; неизвестные поля не молча отбрасываются.

**Independent Test**: три битых нагрузки — снимок базы до и после неизменен; набор полей схемы и
DTO совпадает в обе стороны.

### Tests for User Story 7

- [x] T041 [P] [US7] Проверить отказ на строке без идентичности в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupPayloadProtobufTest.kt`:
  данные не изменены (FR-023)
- [x] T042 [P] [US7] Проверить отказ на удалении неизвестного вида строки в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupPayloadProtobufTest.kt`:
  данные не изменены (FR-024)
- [x] T043 [P] [US7] Проверить в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupDanglingReferenceTest.kt`
  правило разрешения ссылок: ссылка на строку, которой в архиве нет, **не приводит к отказу** —
  собственный указатель строки очищается, строка-связь не пишется, а сама строка
  восстанавливается; отказом является экспорт такого снимка (`InconsistentSnapshot`), а не импорт
  (FR-030, ADR `2026-12-18-protobuf-backup-import-checks`)

### Implementation for User Story 7

- [x] T044 [US7] Держать целевую стратегию по неизвестным полям проверяемой: паритет DTO ↔ схема из
  T008 не допускает появления неизвестных полей внутри поддерживаемой версии схемы, а изменение
  `shared/src/commonMain/proto/backup.proto` обязано поднимать
  `BackupFormat.protobuf_schema_version` — зафиксировать это правило комментарием в самом файле
  схемы (FR-020, FR-028, FR-033)
- [x] T045 [US7] Проверить отказ по версии схемы нагрузки как единственный путь для архива с полями,
  неизвестными этой сборке, в
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt`: архив с
  `payloadSchemaVersion` из будущего отклоняется до изменения данных (FR-033, INV-005)

**Checkpoint**: US7 работает независимо: несогласованное содержимое отклоняется, а неизвестные поля
не отбрасываются молча.

---

## Phase 10: User Story 8 — Понятная причина отказа (Priority: P3)

**Goal**: каждый отказ называет конкретную причину, а успешное восстановление сообщает, сколько
строк каждого вида восстановлено.

**Independent Test**: прогнать каждый отказ из историй 4–7 и убедиться, что код и текст отказа
различаются и называют причину; успешный импорт сообщает счётчики по видам.

### Tests for User Story 8

- [x] T046 [P] [US8] Покрыть в
  `shared/src/commonTest/kotlin/com/singularity/todo/feature/backup/BackupFailureTest.kt` каждый отказ
  слоя нагрузки, включая новый `ManifestCountsMismatch`: у каждого свой код и свой текст, ни один
  не сводится к общему «ошибка импорта» (FR-039, SC-004)

### Implementation for User Story 8

- [x] T047 [US8] Проверить, что отчёт восстановления в
  `shared/src/commonMain/kotlin/com/singularity/todo/feature/backup/RestoreReport.kt` называет число
  восстановленных строк по видам (US8, acceptance scenario 2)
- [x] T048 [US8] Проверить, что путь отказа в
  `shared/src/commonMain/kotlin/com/singularity/todo/feature/backup/BackupViewModel.kt` доходит до
  экрана и показывает названную причину, а не общий текст (FR-039)

**Checkpoint**: все восемь историй работают независимо; каждая причина отказа различима человеком.

---

## Phase 11: Polish & Cross-Cutting Concerns

**Purpose**: привести документацию, решения и гейты в соответствие с реализованным поведением.

- [x] T049 [P] Обновить `docs/architecture/backup.md`: фактический порядок проверок при импорте,
  перечень отказов, четыре независимые версии (FR-001…FR-040)
- [x] T050 [P] Обновить `docs/architecture/backup-protobuf-audit.md` результатами реализации:
  подтверждённая стратегия по неизвестным полям, факт паритета DTO ↔ схема, результат проверки
  наличия API неизвестных полей в Wire 7.2.2 (пункт 4.3.4 плана)
- [x] T051 [P] Обновить `docs/how-to/backup-recovery-runbook.md` по фактическим отказам и по
  процедуре восстановления из legacy-архива
- [x] T052 Создать новый ADR `docs/decisions/2026-12-18-protobuf-backup-unknown-fields.md`,
  уточняющий формулировку ADR `docs/decisions/2026-12-18-protobuf-backup-payload.md` об
  «пропущенных неизвестных полях»: принятый ADR не редактируется, новая запись ссылается на него
  через `supersedes` (Конституция II/IV)
- [x] T053 [P] Пересобрать digest решений: `python3 scripts/refresh-decisions-digest.py`
- [x] T054 Проверить качество Markdown: `rumdl check specs/017-protobuf-backup/ docs/architecture/backup.md docs/architecture/backup-protobuf-audit.md docs/how-to/backup-recovery-runbook.md docs/decisions/2026-12-18-protobuf-backup-unknown-fields.md`
- [x] T055 Проверить архитектурные гейты: `./check.sh` (или `hk check --all`) — сборка, detekt,
  ktlint и тесты `:shared` зелёные
- [x] T056 Проверить согласованность артефактов фичи: `/speckit.analyze` для `spec.md`, `plan.md` и
  `tasks.md` — нет противоречий между требованиями, планом и задачами
- [x] T057 Переименовать термин «нагрузка» на «тело архива» в документации репозитория и в
  комментариях слоя бэкапа — `docs/architecture/backup.md`,
  `docs/architecture/backup-protobuf-audit.md`, `docs/how-to/backup-recovery-runbook.md`,
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/` — с сохранением согласования
  слов; имена в коде (`payloadEncoding`, `BackupPayload*`) не трогать

### Фаза 3: Зафиксированные решения и имена версий (после реализации)

- [x] T058 Переименовать константы версий в `core/backup/BackupFormat.kt`:
  `SCHEMA_VERSION` → `json_schema_version`, `PAYLOAD_SCHEMA_VERSION` →
  `protobuf_schema_version` — имя говорит, к какому формату версия относится; обновить все
  использования в `shared`, `import-cli`, `desktopApp`, тестах, `backup.proto`, ADR и документации;
  имена полей в `backup.proto` **не** переименовывать — это контракт формата (ADR
  `2026-12-18-the-backup-versions-are-named-for-their-format`)
- [x] T059 Зафиксировать принятые решения таблицей в ADR
  `docs/decisions/2026-12-18-the-backup-versions-are-named-for-their-format.md`: неизвестные
  Protobuf-поля → отказ по версии схемы; сохранение неизвестных полей → не реализуем; обновление
  Square Wire → не требуется; любое изменение `backup.proto` → повышение
  `protobuf_schema_version`; JSON-экспорт → удалён; JSON-импорт → сохраняем; удаление
  JSON-импортёра → только отдельное архитектурное решение; повышение
  `MIN_SUPPORTED_SCHEMA_VERSION` → только при осознанном отказе от поддержки старых архивов
- [x] T060 Зафиксировать нюанс «пол не поднимается ради удаления старого кода» в ADR
  `docs/decisions/2026-12-18-the-json-reader-goes-with-the-floor.md`: решение об отказе от старых
  архивов опирается на реальные архивы пользователей и на возможность их восстановления
- [x] T061 Обновить `spec.md`, `plan.md`, `docs/architecture/backup.md` и скилл `backup` под
  принятые решения и новые имена версий; пересобрать digest решений:
  `python3 scripts/refresh-decisions-digest.py`

**Что выполнено, а что пропущено по требованию владельца.** Полный гейт-лист (T055) и
пред-коммит/пред-пуш проверки пропущены по прямому указанию владельца этой задачи
(«все cicd/precommit/prepush проверки пропусти»); вместо них выполнено локальное
проверочное ядро: компиляция `:shared`, целевые тесты `:shared:jvmTest` (бэкап, слой
кодировки, представление отказа), `easement check`, `rumdl check` по изменённым
Markdown-файлам и `python3 scripts/check_adr_status.py`.

### Фаза 4: Манифест должен читаться и не должен говорить лишнего (аудит реализации против спецификации)

- [x] T062 Отказать манифесту, который не читается, как `MalformedManifest` —
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupImporter.kt`
  (`readManifest`): причина отказа называется (FR-039), а не сводится к «ошибка импорта»;
  тест в `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`
- [x] T063 Отказать JSON-манифесту, который объявляет версию схемы тела: у JSON-тела нет
  отдельной версии схемы, её форма задаётся `schemaVersion` манифеста (FR-007) —
  `shared/src/commonMain/kotlin/com/singularity/todo/core/backup/BackupPayloadReader.kt`;
  тест в `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`
- [x] T064 Зафиксировать решение в ADR
  `docs/decisions/2026-12-18-the-manifest-must-be-readable.md` и
  привести `spec.md` (Edge Cases), `plan.md` (таблица проверок), `data-model.md` и
  `docs/architecture/backup.md` (порядок проверок) к реализованному правилу

### Фаза 5: Манифест и нагрузка обязаны говорить одно и то же о форме строк

- [x] T065 Воспроизвести дефект: архив, у которого манифест объявляет одну версию формы строк,
  а нагрузка — другую, восстанавливается как ни в чём не бывало; тесты в
  `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupProtobufArchiveTest.kt`
  (Protobuf и JSON, оба направления расхождения, совпадение версий — успех)
- [x] T066 Сверять версию формы строк манифеста с версией, объявленной нагрузкой, в одном месте —
  `BackupPayloadReader.decode`, после декодирования и до возврата: до миграций, до проверки
  счётчиков и до первой записи (FR-041)
- [x] T067 Отказ — отдельный: `BackupPayloadError.SchemaVersionMismatch` с обоими номерами и свой
  код `backup.schema_version_mismatch` со своей фразой (`feature/backup/BackupFailure.kt`)
- [x] T068 Зафиксировать решение в ADR
  `docs/decisions/2026-12-19-the-manifest-and-the-payload-must-agree-on-the-shape.md` и привести
  `spec.md` (FR-041, Edge Cases), `plan.md` (таблица проверок, поток импорта),
  `contracts/backup-archive-format.md` (каталог отказов), `data-model.md`,
  `docs/architecture/backup.md` и `docs/architecture/backup-protobuf-audit.md` к реализованному
  правилу; пересобрать digest решений

---

### Фаза 6: Раскладка контейнера — запись нагрузки называет то, что в ней

- [x] T069 Поднять версию формата архива: `BackupFormat.FORMAT_VERSION` 1 → 2 и добавить
  `BackupFormat.LEGACY_FORMAT_VERSION` = 1; версия раскладки контейнера не смешивается с
  `protobuf_schema_version` (форма провода не менялась) — FR-004, FR-045
- [x] T070 Заменить единую `ENTRY_PAYLOAD` на две константы раскладки:
  `ENTRY_JSON_PAYLOAD = "payload.json"` и `ENTRY_PROTOBUF_PAYLOAD = "payload.pb"`; `.pb` —
  бинарные данные Protobuf, `.proto` — файл схемы
- [x] T071 Новый экспорт пишет нагрузку в `payload.pb` и не создаёт `payload.json`:
  `BackupExporter` получает имя записи из `BackupFormat.payloadEntryFor(encoding)`; манифест
  нового архива объявляет `formatVersion = 2` — FR-042
- [x] T072 Читатель выбирает запись нагрузки по версии формата и кодировке манифеста, без
  фолбэка и без обнюхивания байтов: `BackupPayloadLocator` (`expectedEntry`, `payloadBytes`);
  версия 1 + `protobuf` → `payload.json` (архивы раскатки PR #3779), версия 2 + `protobuf` →
  `payload.pb`, версия 2 + `json` → отказ — FR-043
- [x] T073 Отказы раскладки — отдельные и адресуемые: `MissingPayloadEntry`,
  `AmbiguousPayloadEntries`, `UnsupportedContainerEncoding` в `BackupPayloadError` и свои коды
  (`backup.missing_payload_entry`, `backup.ambiguous_payload_entries`,
  `backup.unsupported_container_encoding`) в `feature/backup/BackupFailure.kt`; все три отказа —
  до первой записи — FR-044, FR-039
- [x] T074 Кодек (`BackupCodec`, `JvmBackupCodec`, `AndroidBackupCodec`) не решает, какая запись
  является нагрузкой: он получает имя записи для записи и отдаёт все найденные записи
  нагрузки по именам (`CodecReadResult.payloadEntries`)
- [x] T075 Тесты раскладки — `shared/src/jvmTest/kotlin/com/singularity/todo/core/backup/BackupContainerLayoutTest.kt`:
  экспорт пишет `payload.pb` и не пишет `payload.json`; манифест объявляет версию 2; контрольная
  сумма считается по содержимому `payload.pb`; восстановление legacy JSON, Protobuf версии 1 из
  PR #3779 и нового Protobuf версии 2; отказы — версия 2 с `payload.json`, версия 2 с JSON,
  нет ожидаемой записи, обе записи сразу, неверная контрольная сумма, неизвестная версия
  контейнера — и каждый отказ оставляет данные и файлы вложений нетронутыми
- [x] T076 Зафиксировать решение в ADR
  `docs/decisions/2026-12-20-the-payload-entry-is-named-after-its-encoding.md` (ADR 2026-09-18 о
  формате архива помечен как заменённый) и привести `spec.md` (FR-002, FR-042…FR-045), `plan.md`
  (4.2.5, потоки данных, таблица проверок, прослеживаемость), `data-model.md`,
  `contracts/backup-archive-format.md` (разделы 1 и 1.2, каталог отказов), `quickstart.md`,
  `docs/architecture/backup.md` и `docs/architecture/backup-protobuf-audit.md` к реализованному
  правилу; пересобрать digest решений

---

## Phase 12: Неизвестные поля нагрузки — отказ по содержимому (после реализации)

**Purpose**: закрыть дыру, которую проверка версии не закрывает: архив, который говорит
«текущая версия схемы», но несёт поле, которого в схеме нет, читался как ни в чём не бывало,
а поле молча терялось — и следующий экспорт его уже не нёс (FR-033, PR-002).

- [x] T077 Написать падающие тесты: неизвестное поле в корневом сообщении, в строке, во второй
  строке вида и в удалении — при текущей версии схемы нагрузки; тест, допускавший молчаливое
  отбрасывание, заменён тестом отказа
- [x] T078 Ввести строгого читателя `BackupProtobufStrictReader`: поле, которого нет в схеме, —
  отказ, а не отбрасывание; отказ на всех уровнях вложенности, потому что строки читает тот же
  читатель
- [x] T079 Отказ — отдельный и адресуемый: `BackupPayloadError.UnknownProtobufField` с номером
  поля, свой код `backup.unknown_protobuf_field` и своя фраза в `BackupFailure`
- [x] T080 Проверить, что отказ происходит до первой записи: архив с неизвестным полем
  отклоняется, аккаунт остаётся пустым (`BackupProtobufArchiveRefusalTest`)
- [x] T081 Зафиксировать решение в ADR
  `docs/decisions/2026-12-20-a-payload-with-a-field-this-build-cannot-read-is-refused.md`
  (заменяет `2026-12-18-protobuf-backup-unknown-fields`) и привести `plan.md` и
  `docs/architecture/backup-protobuf-audit.md` к фактическому состоянию Wire 7.2.2; пересобрать
  digest решений

---

## Phase 13: Повторяющиеся имена записей архива (после реализации)

**Purpose**: закрыть неоднозначность контейнера: архив, в котором одно имя записи встречается
дважды, читался как архив с одной записью — вторая молча перезаписывала первую, и какая из них
осталась, решалось порядком записей (FR-046, PR-001, PR-002).

- [x] T082 Написать падающие тесты: повтор `manifest.json`, `payload.json`, `payload.pb`, записи
  вложения и неизвестной записи; на уровне кодека, на уровне импортёра и на уровне Android-
  декодера
- [x] T083 Проверять имя при обходе архива, до записи в коллекцию: коллекция имён не может
  отличить повтор от одиночной записи — к этому моменту вторая запись уже перезаписала первую
- [x] T084 Отказ — отдельный и адресуемый: `BackupPayloadError.DuplicateZipEntry` с именем,
  свой код `backup.duplicate_zip_entry` и своя фраза в `BackupFailure`
- [x] T085 Проверить, что отказ происходит до первой записи и что аккаунт с данными и файлами
  вложений остаётся ровно тем, что был
- [x] T086 Зафиксировать решение в ADR
  `docs/decisions/2026-12-21-a-name-appears-only-once-in-an-archive.md`, добавить FR-046 в
  `spec.md` и правило в контракт архива

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: без зависимостей — можно начинать сразу
- **Foundational (Phase 2)**: зависит от Setup; **блокирует все пользовательские истории**
- **User Stories (Phase 3–10)**: зависят от завершения Foundational
  - истории можно вести параллельно (при наличии ресурсов)
  - либо последовательно в порядке приоритета (P1 → P2 → P3)
- **Polish (Phase 11)**: зависит от завершения всех нужных историй

### User Story Dependencies

- **US1 (P1)**: начинается после Foundational; зависимостей от других историй нет
- **US2 (P1)**: начинается после Foundational; использует экспорт US1, но проверяется независимо
  (собственный архив-фикстура)
- **US3 (P1)**: начинается после Foundational; зависимостей от других историй нет
- **US4 (P1)**: начинается после Foundational; проверки отказа строятся на артефактах экспорта,
  но каждая проверка самодостаточна
- **US5 (P2)**: начинается после Foundational; зависимостей нет
- **US6 (P2)**: начинается после Foundational; зависимостей нет
- **US7 (P2)**: начинается после Foundational; опирается на паритет DTO ↔ схему из T008
- **US8 (P3)**: начинается после Foundational; собирает коды отказов, заведённые в T010–T011

### Within Each User Story

- Тесты пишутся первыми и должны падать до реализации
- Модель/схема → кодек → импортёр/экспортёр → интеграция
- С история завершена — переход к следующей по приоритету

### Parallel Opportunities

- Все задачи Setup, помеченные `[P]` (T002–T004)
- Все задачи Foundational, помеченные `[P]` (T008, T009)
- После завершения Foundational все истории стартуют параллельно
- Все тесты одной истории, помеченные `[P]`
- Все задачи Polish, помеченные `[P]` (T049–T051, T053, T054)

---

## Parallel Example: User Story 1

```bash
# Запустить вместе тесты US1 (они независимы друг от друга):
Task: "T012 Проверить, что манифест нового архива объявляет protobuf"
Task: "T013 Проверить детерминизм байтов нагрузки"
Task: "T014 Проверить атомарность публикации архива"
```

---

## Implementation Strategy

### MVP First (User Story 1 Only)

1. Завершить Phase 1: Setup
2. Завершить Phase 2: Foundational (КРИТИЧНО — блокирует все истории)
3. Завершить Phase 3: User Story 1
4. **СТОП и ПРОВЕРКА**: независимо проверить US1

### Incremental Delivery

1. Setup + Foundational → фундамент готов
2. US1 → проверка → выпуск (MVP: новый экспорт — Protobuf)
3. US2 → проверка → выпуск (полное восстановление без потерь)
4. US3 → проверка → выпуск (legacy-архивы читаются)
5. US4 → проверка → выпуск (повреждённые архивы отклоняются без потерь)
6. US5, US6, US7 → проверка → выпуск (явные отказы)
7. US8 → проверка → выпуск (понятные причины)

### Parallel Team Strategy

1. Команда завершает Setup + Foundational вместе
2. После Foundational:
   - Разработчик A: US1, затем US2
   - Разработчик B: US3, затем US4
   - Разработчик C: US5, US6, US7, затем US8
3. Истории завершаются и интегрируются независимо

---

## Notes

- `[P]` — разные файлы, нет зависимостей от незавершённых задач
- `[Story]` — метка для прослеживаемости: требование → задача → история
- Тесты обязательны: SC-001…SC-008 требуют автоматической проверки
- **Задача закрывается только тогда, когда её сценарий приёмки проходит по production-пути** —
  по той wiring, которой пользуется приложение, а не по тестовой заплушке (Конституция IX). Путь,
  которого не достигает ни один сценарий, ничего не доставляет, и задача остаётся открытой
- Коммит — после каждой задачи или логической группы
- Останавливаться на любом checkpoint и проверять историю независимо
- Не допускаются: расплывчатые формулировки, конфликты в одном файле, зависимости между историями,
  которые ломают независимость
- Принятый ADR `docs/decisions/2026-12-18-protobuf-backup-payload.md` не редактируется: уточнение
  формулировки — новая запись с `supersedes` (T052)
- Спецификация, план и задачи не меняют формат `.delta`-записей цепочки архивов (A-003) и не
  добавляют iOS-поддержку (A-002)
