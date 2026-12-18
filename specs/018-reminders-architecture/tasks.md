---
description: "Task list for the reminder architecture specification"
---

# Tasks: Архитектура системы напоминаний

**Input**: Design documents from `/specs/018-reminders-architecture/`

**Prerequisites**: `spec.md` (обязателен), ADR
`docs/decisions/2026-12-15-one-lock-for-every-reminder-mutation.md`,
`docs/decisions/2026-12-15-the-desktop-reminder-lock-is-a-file.md`,
`docs/decisions/2026-12-15-a-desktop-cancellation-reports-what-it-confirmed.md`,
`docs/decisions/2026-12-15-a-reminder-move-writes-the-row-last.md`,
`docs/decisions/2026-12-15-a-cancelled-move-is-repaired-before-the-cancellation-propagates.md`,
`docs/decisions/2026-12-15-a-task-leaves-the-lists-with-its-reminder-rows.md`,
`docs/decisions/2026-12-15-the-reminder-is-computed-from-the-task-under-the-lock.md`,
`docs/decisions/2026-12-15-a-delivery-checks-the-moment-its-alarm-was-armed-for.md`,
`docs/decisions/2026-12-15-the-desktop-notification-capability-is-an-attempt-not-a-guarantee.md`,
`docs/decisions/2026-12-15-subprocess-cleanup-survives-a-repeated-interrupt.md`,
`docs/decisions/2026-12-16-the-desktop-re-arm-keeps-the-timer-that-is-already-armed.md`,
`docs/decisions/2026-12-17-the-desktop-re-arm-leaves-a-running-delivery-alone.md`

**Tests**: включены. Спецификация определяет проверяемые требования (FR-001…FR-036) и
инварианты (INV-001…INV-015), а раздел «Проверка требований» сопоставляет каждое
требование с автотестом. Задачи помечены `[X]`, если соответствующее поведение уже
есть в дереве (работа PR #3541), и `[ ]`, если проверки или правки ещё нет.

**Organization**: задачи сгруппированы по user story, чтобы каждую историю можно
было проверить независимо.

## Формат: `[ID] [P?] [Story] Описание`

- **[P]**: можно выполнять параллельно — разные файлы, нет зависимости от незавершённой задачи
- **[Story]**: к какой user story относится задача
- Каждая задача называет точные пути файлов

## Пути

Все пути относительно корня репозитория. Общий код —
`shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/`, платформенный —
`shared/src/androidMain/…` и `shared/src/jvmMain/…`, тесты — `shared/src/commonTest/…`,
`shared/src/jvmTest/…`, `shared/src/androidHostTest/…`.

## Соответствие story ↔ слои

| Story | Приоритет | Что даёт | Чем проверяется |
|---|---|---|---|
| US1 — пользователь ставит напоминание | P1 | capability до записи, напоминание считается из задачи под блокировкой, компенсация при сбое | `TaskRemindersSlotTest`, `TaskRemindersSlotCompensationTest` |
| US2 — пользователь меняет время | P1 | порядок «строка → alarm», откат к прежнему состоянию, перенос при sync пишет строку последней | `TaskRemindersSlotCompensationTest`, `ReminderMoverTest`, `GoogleTaskApplierReminderMoveTest` |
| US3 — пользователь удаляет задачу | P1 | cleanup и удаление задачи в одной критической секции, ошибка строк блокирует удаление | `TaskReminderCleanupTest`, `TaskLifecycleSlotReminderCleanupTest`, `TaskLifecycleSlotSeriesReminderCleanupTest`, `AgendaTaskDeletionTest` |
| US4 — наступило время | P1 | сверка момента, `Superseded`, строка живёт при неудачной отправке | `ReminderDeliveryTest`, `ReminderDeliveryCrossProcessTest`, `AlarmHandlerTest` |
| US5 — Desktop запустили снова | P2 | re-arm не трогает правильный таймер, не убивает идущую доставку, неизвестное не разрушает | `JvmReminderSchedulerEnsureArmedTest`, `JvmReminderRearmTest` |
| US6 — хоста без systemd или notify-send | P2 | capability честно отказывает до записи, неудача доставки сохраняет строку | `JvmNotifierTest`, `JvmReminderSchedulerCapabilityTest` |

**Сериализация — сквозная.** Единый владелец изменений (`ReminderMutationCoordinator`)
не относится ни к одной истории отдельно: без него остальные истории не выполняются
одновременно. Он вынесен в Foundational.

---

## Phase 1: Setup (документация)

**Цель**: зафиксировать контракт в одном месте и связать его с решениями.

- [X] T001 Написать спецификацию `specs/018-reminders-architecture/spec.md`: две половины напоминания, платформенные контракты, единая сериализация, доставка, re-arm, subprocess, 15 архитектурных принципов
- [X] T002 Перенести решения двенадцати ADR в разделы спецификации; ADR остаются записью о решении и его истории, спецификация — текстом контракта
- [X] T003 Привести `spec.md` к формату гейта трассируемости: каждое FR объявлено как `- **FR-NNN**: …`, а раздел «Проверка требований» покрывает FR-001…FR-036 и называет только существующие файлы проверок
- [X] T004 Сверить спецификацию с кодом на head `42833b76`: `ReminderScheduler`, `ReminderArming`, `ReminderMutationCoordinator`, `CrossProcessReminderLock`, `ReminderDelivery`, `TaskReminderCleanup`, `TaskRemindersSlot`, `ReminderMover`, `GoogleTaskApplier`, `AgendaTaskDeletion`, `TaskLifecycleSlot`, `AlarmHandler`, `AlarmManagerReminderScheduler`, `JvmReminderScheduler`, `JvmReminderRearm`, `JvmCrossProcessReminderLock`, `JvmNotifier`, `Subprocess`

**Checkpoint**: контракт записан, расхождений между ADR и кодом нет.

---

## Phase 2: Foundational (блокирующие предусловия)

**Цель**: словарь и владелец, без которых остальные истории не выполняются
одновременно и корректно.

### Словарь контракта

- [X] T005 В `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderScheduler.kt` объявить `ReminderCancelOutcome.Cancelled` и `ReminderCancelOutcome.Unconfirmed(reason)`: отмена не бросает исключений, а различает подтверждённое и неподтверждённое
- [X] T006 В `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderArming.kt` объявить узкий контракт `ReminderArming : ReminderScheduler` с `ensureArmed(reminder)` и исходом `AlreadyArmed` / `Armed` — восстановление таймера не смешивается с переустановкой
- [X] T007 В `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderDelivery.kt` объявить исходы доставки `Posted` / `NotFound` / `NoNotifier` / `Superseded`

### Единственный владелец изменений

- [X] T008 В `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderMutationCoordinator.kt` собрать порядок захвата: координатор → кросс-процессная блокировка → операция → scheduler; координатор не реентерабелен
- [X] T009 В `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/CrossProcessReminderLock.kt` объявить порт и `ProcessLocalReminderLock` (Android) — внутри процесса блокировка не нужна
- [X] T010 В `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmCrossProcessReminderLock.kt` реализовать файловую блокировку: coroutine-aware `Mutex` внутри JVM (не `ReentrantLock`), kernel advisory lock для межпроцессной исключительности, один файл на все профили, освобождение при отмене и при смерти владельца
- [X] T011 Подключить реализацию в `shared/src/jvmMain/kotlin/com/singularity/todo/core/di/PlatformModule.jvm.kt` (`single<CrossProcessReminderLock>`) и в `shared/src/androidMain/kotlin/com/singularity/todo/core/di/PlatformModule.android.kt`

**Checkpoint**: у каждого изменения напоминания есть один владелец и один порядок захвата.

---

## Phase 3: User Story 1 — пользователь ставит напоминание (Priority: P1) 🎯 MVP

**Цель**: напоминание появляется только там, где платформа умеет его показать, а
его содержимое считается из задачи под блокировкой.

- [X] T012 [US1] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskRemindersSlot.kt` проверять capability планирования и уведомлений **до** записи строки; неподдерживаемая платформа отказывает, ничего не записывая
- [X] T013 [US1] В том же файле читать задачу из репозитория **внутри** координатора и считать напоминание из этого снимка; задача, удалённая под блокировкой, напоминания не даёт
- [X] T014 [US1] В том же файле отказать в моменте, который уже прошёл (`fireAt <= now`), и не трогать прежнюю строку и её таймер
- [X] T015 [US1] В том же файле записать строку, затем поставить alarm; при сбое постановки или отмене — компенсация под `NonCancellable`: вернуть прежнюю строку и поставить прежний alarm
- [X] T016 [US1] Проверить `shared/src/commonTest/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskRemindersSlotTest.kt` (capability, прошедший момент), `TaskRemindersSlotCompensationTest.kt`, `TaskRemindersSlotCancellationTest.kt`, `TaskRemindersSlotConcurrencyTest.kt`

**Checkpoint**: напоминание ставится только на поддерживаемой платформе и всегда
согласовано с alarm.

---

## Phase 4: User Story 2 — пользователь меняет время напоминания (Priority: P1)

**Цель**: изменение времени не оставляет строку и alarm в разных состояниях.

- [X] T017 [US2] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskRemindersSlot.kt` держать порядок «записать строку → поставить alarm» и компенсацию «вернуть прежнюю строку → вернуть прежний alarm»
- [X] T018 [US2] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/ReminderMover.kt` реализовать три акта: подтверждённая отмена старого alarm → постановка нового → запись новой строки **последней**; неподтверждённая отмена отменяет перенос целиком
- [X] T019 [US2] В том же файле при неудачной постановке вернуть прежний alarm, при неудачной записи снять новый alarm и вернуть прежний; компенсация best-effort и логируется, а не роняет импорт
- [X] T020 [US2] В том же файле при отмене корутины сначала починить состояние под `NonCancellable`, затем пробрасывать исходный `CancellationException`, а ошибки починки прикреплять к нему как suppressed
- [X] T021 [US2] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleTaskApplier.kt` держать изменение задачи и перенос её напоминаний в одной критической секции координатора
- [X] T022 [US2] Проверить `shared/src/commonTest/kotlin/com/singularity/todo/feature/calendarSync/sync/ReminderMoverTest.kt` и `shared/src/commonTest/kotlin/com/singularity/todo/feature/calendarSync/sync/GoogleTaskApplierReminderMoveTest.kt`

**Checkpoint**: перенос времени оставляет строку и alarm согласоваными либо
возвращает прежнее состояние.

---

## Phase 5: User Story 3 — пользователь удаляет задачу (Priority: P1)

**Цель**: задача не покидает активные списки, оставив напоминание без цели, и
напоминание не исчезает раньше задачи.

- [X] T023 [US3] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/TaskReminderCleanup.kt` реализовать общий компонент: снять alarm, удалить строки, и только потом отдать вызывающему изменение задачи — всё под одним координатором
- [X] T024 [US3] В том же файле не считать `Unconfirmed` отмены провалом: строки удаляются, «оставшийся» alarm без строки безопасен
- [X] T025 [US3] В том же файле при неудаче удаления строк **не** выполнять изменение задачи: задача остаётся на месте
- [X] T026 [US3] В том же файле в пакетной операции обрабатывать каждую задачу независимо: первая ошибка — основная, последующие — suppressed, отмена корутины пробрасывается сразу
- [X] T027 [US3] В том же файле считать `CancellationException`, возвращённый репозиторием внутри `Result.failure`, отменой корутины, а не обычной ошибкой очистки
- [X] T028 [US3] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskLifecycleSlot.kt` удалять и архивировать задачи и серии через `TaskReminderCleanup`; участники серии читаются внутри блокировки
- [X] T029 [US3] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/agenda/presentation/viewmodel/AgendaTaskDeletion.kt` перевести одиночное и пакетное удаление на `TaskReminderCleanup` (удаление задачи — внутри его write-колбэка); продублированная реализация отмены и удаления удалена
- [X] T030 [US3] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/projects/presentation/viewmodel/ProjectDetailViewModel.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/feature/proposals/domain/usecase/ProposalDispatch.kt`, `shared/src/commonMain/kotlin/com/singularity/todo/core/seed/SeedWriter.kt` и `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/viewmodel/slot/TaskChildrenSlot.kt` вести удаление через тот же компонент, а не своей копией политики
- [X] T031 [US3] Проверить `shared/src/commonTest/kotlin/com/singularity/todo/feature/reminders/TaskReminderCleanupTest.kt`, `TaskLifecycleSlotReminderCleanupTest.kt`, `TaskLifecycleSlotSeriesReminderCleanupTest.kt`, `shared/src/commonTest/kotlin/com/singularity/todo/feature/agenda/presentation/viewmodel/AgendaTaskDeletionTest.kt`
- [X] T032 [US3] Зафиксировать, что undo возвращает задачи, но не их напоминания (проверка `the undo restores the task but not its reminders` в `TaskLifecycleSlotReminderCleanupTest.kt`)

**Checkpoint**: уход задачи из списков всегда уносит её напоминания, а неудача
очистки оставляет задачу на месте.

---

## Phase 6: User Story 4 — наступило время напоминания (Priority: P1)

**Цель**: уведомление показывается только для актуального напоминания, и
неудача доставки не стирает напоминание.

- [X] T033 [US4] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/ReminderDelivery.kt` читать строку по идентификатору **и владельцу** и сверять её `fireAt` с ожидаемым моментом alarm
- [X] T034 [US4] В том же файле при расхождении моментов вернуть `Superseded`: уведомление не показывается, строка не удаляется
- [X] T035 [US4] В том же файле при неудачной отправке уведомления сохранить строку; одноразовое напоминание удаляется только после успешной доставки
- [X] T036 [US4] В том же файле доставлять alarm без ожидаемого момента (старый формат) как есть, а malformed момент на Desktop — отклонять
- [X] T037 [US4] В `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/AlarmHandler.kt` доставлять просроченное до переустановки будущих таймеров, ограничив число записей, и пропускать удалённое или перенесённое в будущее напоминание, перечитывая строку
- [X] T038 [US4] Проверить `shared/src/commonTest/kotlin/com/singularity/todo/feature/reminders/ReminderDeliveryTest.kt`, `ReminderDeliveryCrossProcessTest.kt`, `shared/src/commonTest/kotlin/com/singularity/todo/feature/reminders/AlarmHandlerTest.kt`

**Checkpoint**: старый alarm не доставляет устаревшее напоминание и не съедает
актуальную запись.

---

## Phase 7: User Story 5 — приложение на Desktop запустили снова (Priority: P2)

**Цель**: повторный запуск приложения не ломает работающие таймеры и не убивает
идущую доставку.

- [X] T039 [US5] В `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderScheduler.kt` различать состояния unit: таймер на правильный момент, таймера нет, таймер на другом моменте, состояние неизвестно, идёт доставка
- [X] T040 [US5] В том же файле при неизвестном состоянии ничего не останавливать и заменяющий timer не создавать, а при идущей доставке не останавливать service — ошибка по этому напоминанию
- [X] T041 [US5] В том же файле сверять совпадение по содержимому unit (`ExecStart` с идентификатором напоминания, владельцем и моментом), а не по имени
- [X] T042 [US5] В `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderRearm.kt` для каждого напоминания под координатором **перечитывать** актуальную строку и вызывать `ensureArmed`; ошибка по одному напоминанию не прерывает пакет
- [X] T043 [US5] В `desktopApp/src/main/kotlin/com/singularity/todo/main.kt` вызывать `JvmReminderRearm.run` при старте приложения со снимком строк
- [X] T044 [US5] Проверить `shared/src/jvmTest/kotlin/com/singularity/todo/feature/reminders/JvmReminderSchedulerEnsureArmedTest.kt` и `JvmReminderRearmTest.kt`

**Checkpoint**: re-arm трогает только то, что действительно нужно заменить.

---

## Phase 8: User Story 6 — хоста без systemd или notify-send (Priority: P2)

**Цель**: неподдерживаемая платформа не делает вид, что напоминание поставлено.

- [X] T045 [US6] В `shared/src/jvmMain/kotlin/com/singularity/todo/core/notifications/JvmNotifier.kt` измерять capability узко: `notify-send` есть и session bus advertised; `isSupported` означает «можно попытаться», а не «уведомление появится»
- [X] T046 [US6] В `shared/src/jvmMain/kotlin/com/singularity/todo/core/notifications/JvmNotifier.kt` поднимать ошибку при неудачной отправке, чтобы вызывающий код отличал «показано» от «команда упала», а одноразовая строка оставалась в базе
- [X] T047 [US6] В `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderScheduler.kt` вычислять `isSupported` как «планирование доступно и уведомления доступны», а два вопроса читать раздельно
- [X] T048 [US6] Проверить `shared/src/jvmTest/kotlin/com/singularity/todo/core/notifications/JvmNotifierTest.kt` и `shared/src/jvmTest/kotlin/com/singularity/todo/feature/reminders/JvmReminderSchedulerCapabilityTest.kt`

**Checkpoint**: на хосте без возможностей напоминание не записывается вовсе.

---

## Phase 9: Отмена и подпроцессы

**Цель**: отмена корутины не оставляет живых подпроцессов и удерживаемых блокировок.

- [X] T049 В `shared/src/jvmMain/kotlin/com/singularity/todo/core/process/Subprocess.kt` ограничить чтение вывода, по таймауту и по отмене уничтожать дочерний процесс и освобождать его ресурсы
- [X] T050 В том же файле пережить повторный interrupt во время уборки: эскалация продолжается, флаг прерывания восстанавливается в конце, а «процесс точно мёртв» отличается от «не дождались»
- [X] T051 Проверить `shared/src/jvmTest/kotlin/com/singularity/todo/core/process/SubprocessInterruptionTest.kt`

**Checkpoint**: отмена оставляет систему в согласованном состоянии.

---

## Phase 10: Открытые пробелы (проверки, которых ещё нет)

**Цель**: требования, подтверждённые кодом, но не подтверждённые автоматической
проверкой.

- [ ] T052 [P] [US1] [FR-011] Добавить статическую проверку невозможности повторного входа в координатор: в `shared/src/jvmTest/kotlin/com/singularity/todo/arch/` завести тест, который находит вызов `mutate { … }` внутри другого `mutate { … }` по исходникам `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/` и `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/`
- [ ] T053 [US2] [FR-008] Добавить поведенческую проверку порядка захвата: в `shared/src/jvmTest/kotlin/com/singularity/todo/feature/reminders/` завести тест, который под настоящей `JvmCrossProcessReminderLock` (временный файл) фиксирует в подставном планировщике, что кросс-процессная блокировка удерживалась в момент `schedule()`
- [ ] T054 [US4] [FR-025] Добавить проверку Android-контракта ожидаемого момента: в `shared/src/androidHostTest/kotlin/com/singularity/todo/feature/reminders/` (или в общем тесте, идущем на обеих платформах) проверить, что `AlarmManagerReminderScheduler` кладёт ожидаемый момент в extra `PendingIntent`, а `AlarmReceiver` читает его при срабатывании

**Checkpoint**: каждое FR-001…FR-036 подтверждено либо кодом и гейтом, либо отдельной
проверкой.

---

## Phase 11: Polish и сквозные задачи

- [ ] T055 [P] Указать в `docs/architecture/reminders-and-notifications.md` ссылку на `specs/018-reminders-architecture/spec.md` как на источник истины по контракту напоминаний (одна строка; существующий документ не переписывается)
- [ ] T056 [P] Проверить, что каждое обещание раздела «Проверка требований» спецификации указывает на существующий файл: `python3 scripts/check-spec-requirement-traceability.py --check`
- [ ] T057 [P] Прогнать гейты документации: `rumdl check specs/018-reminders-architecture/` и `easement check`
- [ ] T058 Прогнать целевые тесты подсистемы: `./gw :shared:jvmTest --tests '*ReminderDelivery*' --tests '*TaskReminderCleanupTest*' --tests '*ReminderMoverTest*' --tests '*JvmCrossProcessReminderLockTest*' --tests '*JvmReminderScheduler*Test*' --tests '*JvmReminderRearmTest*' --tests '*SubprocessInterruptionTest*'`

**Checkpoint**: документация, код и проверки согласованы.

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: без зависимостей
- **Foundational (Phase 2)**: после Setup — блокирует все истории
- **User Stories (Phase 3–8)**: после Foundational; истории независимы друг от друга
- **Phase 9 (отмена и подпроцессы)**: независима от остальных, опирается на Foundational
- **Phase 10 (открытые пробелы)**: после соответствующих историй
- **Phase 11 (Polish)**: после всех желаемых историй

### User Story Dependencies

- **US1 (P1)**: после Foundational — самостоятелен
- **US2 (P1)**: после Foundational — делит компенсацию с US1, но проверяется независимо
- **US3 (P1)**: после Foundational — самостоятелен
- **US4 (P1)**: после Foundational — самостоятелен
- **US5 (P2)**: после Foundational — самостоятелен
- **US6 (P2)**: после Foundational — самостоятелен

### Within Each User Story

- Поведение проверяется на production-пути, а не на тестовой подменке
- Модель и контракт раньше поведения
- Компенсация проверяется тем же сценарием, что и основной путь

### Parallel Opportunities

- Все задачи `[P]` в Phase 10 и Phase 11 можно выполнять параллельно
- T052, T053, T054 не делят файлов и могут идти одновременно
- Истории US1…US6 можно разбирать параллельно после Foundational

---

## Implementation Strategy

### MVP First (User Story 1 Only) — уже достигнуто

1. Phase 1 → Phase 2 → Phase 3
2. Проверка: напоминание ставится только на поддерживаемой платформе

### Incremental Delivery

1. Foundational → US1 и US3 (MVP: постановка и уход задачи)
2. → US2 и US4 (согласованность при изменении и доставка)
3. → US5 и US6 (Desktop-контракты)
4. → Phase 10 (недостающие проверки) → Phase 11 (Polish)

---

## Notes

- [P] tasks = разные файлы, нет зависимостей
- [Story] — трассировка к user story спецификации
- Задача закрывается, когда её сценарий проходит на production-пути
- Коммит — после каждой задачи или логической группы
- Остановиться на любом checkpoint и проверить историю независимо
- Избегать: размытых задач, конфликтов по одному файлу, зависимостей между историями
