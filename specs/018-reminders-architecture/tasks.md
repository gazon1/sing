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

**Аудит — не история.** Phase 11 — отдельная работа: она проверяет, что код
ведёт себя как описано в спецификации, и исправляет только подтверждённые
дефекты. Её результат не меняет контракт; контракт меняет только спецификация.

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

- [X] T052 [P] [US1] [FR-011] Добавить статическую проверку невозможности повторного входа в координатор: в `shared/src/jvmTest/kotlin/com/singularity/todo/arch/` завести тест, который находит вызов `mutate { … }` внутри другого `mutate { … }` по исходникам `shared/src/commonMain/kotlin/com/singularity/todo/feature/reminders/` и `shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/`
- [X] T053 [US2] [FR-008] Добавить поведенческую проверку порядка захвата: в `shared/src/jvmTest/kotlin/com/singularity/todo/feature/reminders/` завести тест, который под настоящей `JvmCrossProcessReminderLock` (временный файл) фиксирует в подставном планировщике, что кросс-процессная блокировка удерживалась в момент `schedule()`
- [X] T054 [US4] [FR-025] Добавить проверку Android-контракта ожидаемого момента: в `shared/src/androidHostTest/kotlin/com/singularity/todo/feature/reminders/` (или в общем тесте, идущем на обеих платформах) проверить, что `AlarmManagerReminderScheduler` кладёт ожидаемый момент в extra `PendingIntent`, а `AlarmReceiver` читает его при срабатывании

**Checkpoint**: каждое FR-001…FR-036 подтверждено либо кодом и гейтом, либо отдельной
проверкой.

---

## Phase 11: Аудит корректности реализации PR #3541

**Цель**: убедиться, что код ведёт себя так, как описано в спецификации, и
исправить только подтверждённые дефекты.

**Это отдельная работа**, а не часть документации спецификации: архитектурная
спека не реализуется здесь. Замечания прошлого аудита (`ReminderDelivery.post()`,
`TaskReminderCleanup.cleanupRows()`) сюда не переносятся — их можно рассматривать
только при обнаружении конкретного воспроизводимого дефекта в актуальном коде.

**Правило**: сначала воспроизводящий тест, убедиться, что он падает по
ожидаемой причине, затем исправление корневой причины, затем повтор теста.
Неподтверждённые предположения не исправляются, искусственные правки не
заводятся. Тесты проверяют поведение и результат, а не порядок вызовов
приватных методов; `delay(N)` и `sleep` для синхронизации не используются.

**Ограничения фазы**: `NotificationPort` не возвращается, WorkManager и новая
библиотека планирования не добавляются, второе хранилище строк напоминаний не
заводится, формат хранения напоминаний и Android alarm contract не меняются,
Pomodoro и проектные напоминания не трогаются, несвязанный рефакторинг не
делается.

**Отчёт по итогам**: по каждому замечанию — приоритет, файл и символ, сценарий
возникновения, корневая причина, исправление, подтверждающий тест; отдельно —
какие подозрения оказались ложными, какие инварианты проверены, какие тесты
выполнены, что завершить не удалось, остаточные риски и commit SHA.

- [X] T059 Проверить актуальность head и изучить diff PR #3541 относительно базы `dev`: база PR — `817e921a` (`dev`), head под аудитом — `e37f96fc` (`agent/3491-desktop-reminder-contract`), `git fetch origin && git diff 817e921a...e37f96fc -- shared/src/jvmMain shared/src/commonMain shared/src/androidMain desktopApp/src/main`; зафиксировать изменённые файлы в областях `reminders`, `alarms`, `core/process`
- [X] T060 [US2] Проверить `schedule()` в `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderScheduler.kt` (`schedule` → `scheduleUnitMutation` → `stopUnitOrThrow` → `armUnit`): подтверждает ли остановка старого unit, повторно ли проверяется `fireAt` после остановки, отказывает ли прошедший момент (`refusePastDueArm`), не маскируется ли ошибка `systemd-run`, и что остаётся в состоянии «старый timer остановлен → `systemd-run` упал»
- [X] T061 [US2] Найти всех вызывающих `schedule()` (`TaskRemindersSlot`, `ReminderMover`, `JvmReminderRearm`/`ensureArmed`, `TaskReminderCleanup` через отмену) и для каждого зафиксировать, кто отвечает за компенсацию; если вызывающий оставляет строку напоминания без alarm — оформить подтверждённый дефект
- [X] T062 [US5] Проверить `ensureArmed` (`ensureArmedUnitMutation` → `inspectArmedUnit` → `classifyReplaceableUnit`): различаются ли `ArmedForThisMoment`, `NotArmed`, `Stale`, `DeliveryRunning`, `Unknown`; сводится ли неизвестное состояние к отсутствию таймера; останавливается ли работающая доставка; пересоздаётся ли исправный timer при launch-time re-arm
- [X] T063 [US5] Проверить гонку re-arm ↔ доставка: timer неактивен, service активен (доставка идёт) → re-arm не останавливает service; обратный сценарий — пользователь изменил напоминание, старый timer ещё живёт → срабатывание старого timer не показывает уведомление для нового времени (`ReminderDelivery` сверяет ожидаемый момент)
- [X] T064 [US4] Проверить завершение Desktop-доставки в `desktopApp/src/main/kotlin/com/singularity/todo/main.kt` (`fireReminder`, код завершения процесса, `stopKoin`, закрытие scope) и `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderFireRunner.kt` (`run`): не выдаётся ли `ReminderDelivery.Outcome.NoNotifier` за успех, закрываются ли ресурсы при исключении, теряется ли исходная ошибка при очистке, получает ли systemd корректный код завершения
- [X] T065 [US4] Проверить разбор argv в `shared/src/jvmMain/kotlin/com/singularity/todo/feature/reminders/JvmReminderFireCommand.kt` (`parse`, `parseArguments`): совместимость старого и нового формата аргументов, корректность `reminderId` / `userId` / `fireAt`, отказ от некорректных значений, отсутствие разбора аргументов `systemd-run` вместо команды приложения; валидацию не ослаблять ради прохождения теста
- [X] T066 [US6] Проверить согласованность capability: `JvmReminderScheduler.isSupported` (`probeUserSystemd`, `defaultSessionBusAddress`), `JvmNotifier.isSupported` (наличие `notify-send` и session bus), поведение неподдерживаемой платформы, сохранение reminder row при неудаче, поведение при потере capability после первой проверки и остаётся ли доступной отмена alarm, когда показ уведомлений недоступен; сверить с `docs/architecture/reminders-and-notifications.md`
- [X] T067 Проверить инварианты INV-001…INV-015 и записать результат по каждому: один владелец всех изменений reminder row и alarm; Desktop-доставка использует общий `CrossProcessReminderLock`; порядок захвата не изменился; координатор не вызывается рекурсивно; scheduler не обращается обратно к координатору; re-arm читает актуальное состояние из `ReminderRepository`; на одно напоминание не бывает двух работающих таймеров; работающая доставка не уничтожается re-arm; ошибка постановки не выдаётся за успех; отмена корутины не проглатывается; Android alarm contract не изменён
- [X] T068 Для каждого подтверждённого дефекта из T060–T067 добавить воспроизводящий тест в `shared/src/jvmTest/kotlin/com/singularity/todo/feature/reminders/` (поведение и результат, без `delay(N)` и `sleep`), убедиться, что тест падает по ожидаемой причине, исправить корневую причину и повторить тест; сценарии без подтверждённого дефекта не «чинить» и ожидаемый результат теста не менять без доказательства
- [X] T069 Проверить сценарии из таблицы задания: повторный `schedule` с тем же ID (старый unit заменён), ошибка создания нового unit (ошибка не маскируется), re-arm правильного timer (unit нетронут), timer inactive при running service (доставка не остановлена), systemd недоступен (`Unknown`, а не `NotArmed`), старый `fireAt` (устаревшая доставка не показывается), потеря notifier capability (старый timer всё ещё можно отменить), отмена subprocess (нет утечки дочернего процесса), повторный interrupt (очистка ресурсов завершается корректно) — каждый сценарий закрыт существующим тестом или добавленным
- [X] T070 Выполнить проверки: `./gw :shared:jvmTest --tests '*JvmReminderSchedulerCapabilityTest*' --tests '*JvmReminderFireCommandTest*' --tests '*JvmReminderRearmTest*' --tests '*JvmReminderSchedulerEnsureArmedTest*' --tests '*JvmReminderSchedulerCancelTest*' --tests '*JvmCrossProcessReminderLockTest*' --tests '*SubprocessInterruptionTest*'`, затем `./gw :shared:jvmTest`, затем гейты репозитория (`easement check`, `./check.sh --affected`); в отчёте указать commit SHA, выполненные команды и то, что завершить не удалось

**Итог аудита.** Проверены все шесть областей аудита и все инварианты INV-001…INV-015.
Подтверждённых дефектов два, и оба исправлены вместе с воспроизводящим тестом:

1. **Catch-up на Android ставил таймер по устаревшему снимку.** Перечисление будущих
   напоминаний — снимок; между перечислением и постановкой пользователь успевает перенести
   напоминание, а это изменение делается под координатором. Catch-up ставил таймер по снимку
   вне координатора и перезаписывал alarm, который поставило перенесение: строка называла один
   момент, alarm — другой, устаревший alarm отклонялся доставкой как `Superseded`, а нового
   alarm уже не было. Напоминание не доставлялось, и обе половины контракта по отдельности
   выглядели исправными. Исправление: построение таймера идёт под координатором, строка
   перечитывается под тем же замком, и ставится та строка, что прочитана, — та же форма, что
   уже была у Desktop re-arm.
2. **Процесс `fire-reminder` закрывал ресурсы только на успешном пути.** Граф Koin и фоновый
   scope закрывались после доставки; падение доставки (не резолвится профиль, не открывается
   база, падает нотификатор) оставляло их открытыми. Исправление: очистка в `finally`, а ошибка
   очистки прикрепляется к ошибке доставки как suppressed, а не заменяет её.

**Доработка после аудита (на этом же PR).** Проверка гонки re-arm и запуска systemd-доставки
нашла ещё один подтверждённый дефект: `ensureArmed()` опрашивал состояние service **до**
остановки timer'а и останавливал service **после**. В окне между этими двумя шагами systemd
успевал поднять доставку, а последующий `stop` её убивал — уведомление терялось, а строка
оставалась без alarm. Исправление: timer останавливается первым, состояние service
опрашивается после, и при запущенной доставке либо при неустановленном состоянии re-arm
отказывается от замены — ничего не останавливая и ничего не создавая. Явная замена по
действию пользователя (`schedule()`) сохраняет прежнюю семантику. Подтверждено тестом
`JvmReminderSchedulerEnsureArmedTest` (`a delivery that starts between the probes is not
stopped`), который падает на прежней реализации. Второе изменение того же прохода:
`FireReminderResourcesTest` переведён на детерминированную проверку — без реальных
временных ожиданий и без загрязнения глобального Koin.

**Понятность отказа в UI.** Отказ платформы должен называть причину, а не сообщать
«что-то пошло не так». Capability планировщика — это конъюнкция двух полей (умеет ставить
таймеры и умеет показывать уведомления), поэтому сначала определяется отсутствующее поле:
нет работающего user manager — сообщение о недоступности напоминаний на этом рабочем
столе, выключены уведомления — сообщение о notifications. Порядок проверок в
`TaskRemindersSlot` развёрнут соответственно: при выключенных уведомлениях раньше срабатывала
проверка планировщика, и пользователю сообщали, что его рабочий стол не умеет ставить
таймеры, хотя умеет. Отказ, пришедший уже после того, как capability-гейт пропустил запись
(user manager умер между проверкой и постановкой), называет ту же причину вместо общего
«Failed to set reminder». Подтверждено `TaskRemindersSlotRefusalMessageTest`.

**Вопросы, вынесенные за пределы этой задачи.**

- Поведение `JvmReminderScheduler.cancel` при недоступном systemd (`Cancelled` вместо
  `Unconfirmed`, которого требует FR-014) — вопрос, который раньше считался
  **продуктовым контрактом** и отслеживался отдельно в #3808. FR-014 однозначно требует
  `Unconfirmed`: недоступный systemd не доказывает, что unit отсутствует, поэтому
  расхождение оказалось дефектом реализации, а не контракта. Исправлено: `cancel()` и
  `cancelByTask()` отвечают `Unconfirmed` и не отправляют ни одной команды туда, где
  спрашивать некого; `Cancelled` остаётся только для подтверждённого отсутствия unit.
  Подтверждено `JvmReminderSchedulerCancelTest` — четыре новые проверки (нет бинарей
  systemd, недоступный user manager, timeout capability-пробы, недоступный manager при
  отмене задачи) падают на прежней реализации.
- Интеграционные проверки с **настоящим** `systemd --user` (реальные transient-таймеры,
  реальная доставка уведомления) **не входят** в критерии приёмки этой задачи: подсистема
  проверяется подставным хостом. Отслеживаются отдельно в #3809, где зафиксирован
  конкретный объём:
  - запуск настоящего `systemd --user` в Linux-окружении CI;
  - создание реального timer/service unit и проверка, что он зарегистрирован и вооружён;
  - перепланирование уже существующего напоминания (перенос момента на тот же unit);
  - удаление напоминания и проверка, что доставка после этого не происходит;
  - поведение при недоступном user manager — недоступность не считается успешным
    прохождением интеграционной проверки;
  - корректная обработка ошибок systemd (отказ `systemd-run`, отказ `systemctl stop`,
    недоступный менеджер);
  - очистка созданных unit после проверки — и при успехе, и при падении.

  До выполнения #3809 интеграция с `systemd --user` **не подтверждена реальным
  окружением**: подставной хост доказывает логику приложения, команды и их разбор, но не
  поведение настоящего user manager на поддерживаемом Desktop-хосте. Этот PR не делает
  #3809 обязательным гейтом перед слиянием — реальный systemd не входит в критерии приёмки
  этой задачи — и не закрывает им функциональные требования спецификации.

Требование не считается выполненным только потому, что для него заведён issue: пока
поведение не подтверждено кодом и проверкой, оно остаётся открытым.

Отдельно от архитектурных дефектов: типизированный detekt на CI нашёл два замечания в
проверках, добавленных этим PR, — устаревший доступ Robolectric к вооружённому
`PendingIntent` и прямую ссылку на `Dispatchers.Default` в проверке порядка блокировок.
Оба исправлены: доступ к `PendingIntent` ограничен одной документированной функцией, а
проверка порядка блокировок объясняет в подавлении, почему ей нужен настоящий поток —
так же, как это делает другой проверяющий потоки тест в репозитории.

**Checkpoint**: каждое заявленное поведение подтверждено кодом и проверкой, либо
зафиксировано как неподтверждённое — без правок наугад.

---

## Phase 12: Polish и сквозные задачи

- [X] T071 [P] Указать в `docs/architecture/reminders-and-notifications.md` ссылку на `specs/018-reminders-architecture/spec.md` как на источник истины по контракту напоминаний (одна строка; существующий документ не переписывается)
- [X] T072 [P] Проверить, что каждое обещание раздела «Проверка требований» спецификации указывает на существующий файл: `python3 scripts/check-spec-requirement-traceability.py --check`
- [X] T073 [P] Прогнать гейты документации: `rumdl check specs/018-reminders-architecture/` и `easement check`
- [X] T074 Прогнать целевые тесты подсистемы: `./gw :shared:jvmTest --tests '*ReminderDelivery*' --tests '*TaskReminderCleanupTest*' --tests '*ReminderMoverTest*' --tests '*JvmCrossProcessReminderLockTest*' --tests '*JvmReminderScheduler*Test*' --tests '*JvmReminderRearmTest*' --tests '*SubprocessInterruptionTest*'`

**Выполненные проверки.** Код под аудитом — `8eb12629fa` (`agent/3491-desktop-reminder-contract`),
база PR — `817e921aa392f421bca76e11bec9a795b36418a0` (`dev`).

| Команда | Результат |
|---|---|
| `./gw :shared:jvmTest --tests '*JvmReminderSchedulerCapabilityTest*' … --tests '*SubprocessInterruptionTest*'` | пройдено (78 тестов) |
| `./gw :shared:jvmTest` | пройдено (6526 тестов) |
| `./gw :shared:testAndroidHostTest` | пройдено (42 теста) |
| `./gw :shared:archTest` | пройдено |
| `./gw :desktopApp:test` | пройдено |
| `./gw :shared:jvmTest --tests '*ReminderDelivery*' … --tests '*SubprocessInterruptionTest*'` (T074) | пройдено (117 тестов) |
| `python3 scripts/check-spec-requirement-traceability.py --check` | пройдено |
| `rumdl check specs/018-reminders-architecture/` | пройдено |
| `easement check` | пройдено |
| `./check.sh --affected` | пройдено, `=== ALL CHECKS PASSED ===`, код выхода 0 |
| CI на head `479ed248371` | зелёный: `CI gate`, `JVM tests`, `Static gates`, `Toolchain build` (типизированный detekt), `Android (free)`, `Android (pro)`, `Affected tests`, `easement`, `autofix`, `changes` |

Шаги `./check.sh --affected`, помеченные как «skipped: profile not enabled (full)», в
affected-профиле не выполняются: `shared:jvmTest`, `core-domain:jvmTest`, `mvi:jvmTest`,
`mvi-consumer:jvmTest`, `spike:protobuf:jvmTest`, `executed test counts`, `detekt`. Их
закрывают отдельные прогоны выше — в том числе полный `:shared:jvmTest`.

**Checkpoint**: документация, код и проверки согласованы.

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: без зависимостей
- **Foundational (Phase 2)**: после Setup — блокирует все истории
- **User Stories (Phase 3–8)**: после Foundational; истории независимы друг от друга
- **Phase 9 (отмена и подпроцессы)**: независима от остальных, опирается на Foundational
- **Phase 10 (открытые пробелы)**: после соответствующих историй
- **Phase 11 (аудит)**: после всех желаемых историй — отдельная работа по проверке реализации
- **Phase 12 (Polish)**: после всех желаемых историй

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

- Все задачи `[P]` в Phase 10 и Phase 12 можно выполнять параллельно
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
4. → Phase 10 (недостающие проверки)
5. → Phase 11 (аудит корректности реализации PR #3541) — отдельная работа
6. → Phase 12 (Polish)

---

## Notes

- [P] tasks = разные файлы, нет зависимостей
- [Story] — трассировка к user story спецификации
- Задача закрывается, когда её сценарий проходит на production-пути
- Коммит — после каждой задачи или логической группы
- Остановиться на любом checkpoint и проверить историю независимо
- Избегать: размытых задач, конфликтов по одному файлу, зависимостей между историями
