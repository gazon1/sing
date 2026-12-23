# Research: чем подтверждены утверждения спецификации

Документ отвечает на вопрос: какие утверждения `spec.md` подтверждены кодом и тестами, а какие — только намерением. Каждая строка — проверяемое утверждение, а не пересказ кода.

Источники: ветка PR #3684 (`feat(sync,network): the boundaries that retry, and the shelf that keeps`), текущий `HEAD` ветки `3594-3595-3596-3597-2138-2493`.

## Подтверждено кодом и тестами

| Утверждение из `spec.md` | Где в коде | Чем проверяется |
|---|---|---|
| Изменение лежит в очереди отправки и переживает перезапуск | `core-database/src/commonMain/kotlin/com/singularity/todo/core/sync/SyncOutbox.kt` (таблица `sync_outbox`, `attempts`, `next_attempt_at`, `claim_token`) | `SyncOutboxRestartTest` (файловая Room, изменение через `TaskRepositoryImpl`, отказ сети, новая Room и новый engine) |
| Неудачная отправка увеличивает счётчик и отодвигает следующую попытку | `PushPhase.deferOrDeadLetter` | `PatchRetryPolicyTest`, push-тесты |
| Исчерпание попыток переносит операцию на стеллаж вместе с владельцем и профилем | `PushPhase.deferOrDeadLetter` → `SyncDeadLetterDao.insert` | `SyncOutboxExhaustionTest` (реальный бюджет и реальная очередь/стеллаж); `PushPhaseTest` |
| Задержка растёт с потолком, арифметика не переполняется, плохая конфигурация отвергается | `PatchRetryPolicy` (`init`-проверки, `delayFor`) | `PatchRetryPolicyTest` |
| Cursor двигается только над применённым или записанным событием | `PullPhase.applyPage`, `PullPhase.finishPull` | `SyncEnginePullTest`, `PullPhaseTest`, `SyncEnginePullDeadLetterTest`, `SyncEnginePullDeadLetterRoomTest` |
| Неудачная запись на стеллаж останавливает разбор и оставляет cursor перед событием | `PullPhase.recordCorruptEvent` → `ShelfOutcome.Failed` | `SyncEnginePullDeadLetterTest`, `SyncEnginePullDeadLetterRoomTest` |
| Повторная доставка не создаёт вторую запись и не сбрасывает время первого появления | `SyncDeadLetterDao.insertInbound` (`OnConflictStrategy.IGNORE`) | `SyncDeadLetterDaoStatementsTest`, `SyncEnginePullDeadLetterRoomTest` |
| Счётчик доставок трогает только входящие записи | `SyncDeadLetterDao.bumpInboundDelivery` (`patch_id LIKE 'pull:%'`) | `SyncDeadLetterDaoStatementsTest` |
| Запись, только что записанная, переживает сборочный проход по пределу | `SyncDeadLetterDao.trimInboundForOwnerRows` (`protectedPatchId`) | `SyncDeadLetterDaoStatementsTest` |
| Предел входящих записей на аккаунт — 200 | `SyncWorkBudget.inboundShelfRows` | `SyncEnginePullDeadLetterTest` |
| Входящая запись не может вернуться в очередь отправки | `SyncDeadLetterDao.delete`/`deleteOutbound` (`NOT LIKE 'pull:%'`); выдача исходящего патча также требует его владельца | `SyncDeadLetterDaoStatementsTest` |
| Удаление аккаунта забирает оба вида записей стеллажа | `SyncDeadLetterDao.deleteForOwner`, `OwnerScopedEraser.erase` | `OwnerScopedEraserTest` |
| Уходящий локальный владелец теряет свои cursor и настройки, серверный сохраняет свои | `SyncStateDao.deleteForOwner`, `OwnerScopedEraser.erase`, `OwnerScopedReassigner.reassign` | `OwnerScopedEraserTest`, `OwnerScopedEraserRealDatabaseTest`, `LocalAccountClaimerTest`, `LocalAccountClaimerRealDatabaseTest`, `SyncStateMigrationTest` |
| Служебные записи pull проверяют живость профиля в той же транзакции | `SyncStateDao.setLastLsnForLiveProfile`/`recordSuccessfulSyncForLiveProfile`/`ensureRowForLiveProfile`, `SyncDeadLetterDao.shelveInboundAndTrim`, `SyncShadowDao.confirmPulledEntity` | `SyncProfileLivenessGuardTest`, `SyncDaoGuardContractTest`, `SyncProfileLivenessGuardContractTest` |
| Область аккаунта и профиль по умолчанию работают без строки профиля | те же проверки (`profileId.isNotEmpty() && profileId != DEFAULT_PROFILE_ID`) | `SyncProfileLivenessGuardTest`, `SyncEnginePullDeadLetterTest` |
| Удаление профиля оставляет служебные строки, но они инертны | `ProfileRepositoryImpl.deleteWithUnsentChanges` → `wipeProfile` → `ContentResetter` | `ProfileDeleteSyncStateTest` (на настоящей базе) |
| Сетевой повтор — только GET, только 408/5xx и транспортные сбои, три попытки | `HttpRetryPolicy.installSafeReadRetry` | `SafeReadRetryTest` |
| 410, 412, 403, 404 не повторяются | те же предикаты | `SafeReadRetryTest`, `GoogleCalendarEventSourceStatusTest` |
| Таймаут запроса покрывает и повторы | `HttpClientFactory.installSharedTimeouts` (устанавливается до retry) | `SafeReadRetryTest` («the request timeout covers the retries too») |
| Отменённый запрос не повторяется | предикаты исключают отмену и таймауты | `SafeReadRetryTest` |
| Изменяющие запросы и смена токена выполняются один раз | политика подключается к клиенту календаря только для чтений; OAuth-клиент — `HttpRetryPolicy.None` | `SafeReadRetryTest`, `GoogleCalendarEventSourceRetryTest` |
| Отмена пробрасывается, фатальная ошибка не нормализуется | `PullPhase.pullWithSession`, `fetchProfileSnapshot`, `applyProfileSnapshotDocument`, `PushPhase.pushWithPlan` — `catch (Exception)` | `SyncEnginePullTest` (оба пути снимка бросают `OutOfMemoryError`), `PushPhaseTest` (отмена активной корутины освобождает claim), `SyncEnginePullDeadLetterTest` |
| Одновременно идёт один цикл синхронизации | `SyncCoordinator.request()` (слитый канал), `SyncRepositoryImpl.syncOnce` | `SyncCoordinatorCoalescingTest`, `SyncSingleFlightEntryPointTest` (arch) |
| Стеллаж — обязательная зависимость разбора, а не nullable | `PullPhase.deadLetterDao` (non-null), wiring | `PullPhaseShelfWiringTest` (arch) |
| Миграция 59 → 60 сохраняет старые записи без приписанного профиля | `Migration59To60`, `sync_dead_letter.profile_id TEXT NOT NULL DEFAULT ''` | `Migration59To60Test`, `MigrationRoundTripTest` |

## Задумано, но не доказано

| Утверждение | Что не доказано | Почему |
|---|---|---|
| «Удаление профиля во время разбора не приводит к применению чужого события» | Все шесть profile-scoped upsert проверяют живость целевого профиля в своей транзакции. Повторное создание того же id при восстановлении может пропустить старый pull. | #3713, отдельный change `profile-erase-ends-sync-history`. |
| «Оставшиеся служебные строки удалённого профиля никому не мешают» | Строки cursor, shadow и обоих видов стеллажа остаются после удаления самого профиля. | #3713 предусматривает их удаление в одной транзакции с профилем. |
| «Запись на стеллаж достаточно дешёва» | Стоимость 200 событий измерена на файловой Room (см. ниже). | Нет продуктового бюджета всего фонового цикла; доказательств необходимости оптимизации нет. |
| «Общий предел фоновой работы существует» | Есть 30 секунд на HTTP-обмен и 10 попыток патча; предела «весь цикл» нет. Бюджет объявлен в конфигурации приложения (`config/app-config/parts/Sync.pkl`) и читается оттуда (ADR `2026-12-18-the-background-sync-budget-lives-in-the-app-config`). | Требования к продукту не сформулированы: обещания пользователю по-прежнему нет. |
| «Перезапуск во время уже занятой отправки возвращает изменение в очередь» | `SyncOutboxDao.getPending` и `getPendingAccountScope` требуют `claim_token IS NULL`; `PushPhase` освобождает claim в `finally`, который не выполняется при аварийной гибели процесса. Отдельного восстановления в production-пути нет. | #3797. Это finding по коду, аварийное убийство процесса не воспроизводилось; тест T006 доказывает перезапуск после завершившейся ошибки сети. |
| «Смена аккаунта атомарна» | Удаляются документы, очередь, стеллаж, тени и `sync_state` уходящего владельца. Операция по-прежнему состоит из отдельных SQL-вызовов; старые глобальные legacy-настройки также могут быть заново приняты при первом чтении отсутствующей строки. | #3743: атомарность, отказ/повтор, политика legacy-состояния и точность preview. |
| «Событие чужого профиля отбрасывается до обращения к стеллажу» | Порядок фильтрации по профилю и владельцу — в коде (`event.belongsTo(scope)` до записи) и закреплён тестом `SyncEnginePullDeadLetterTest`: «an event of another profile never reaches the shelf». | Подтверждено. |
| «Пользователь увидит, что изменение застряло» | Не увидит. Ни один экран не читает `SyncDeadLetterDao.watch()`/`getAll()`: единственные потребители — фейки и тесты. Хуже того, цикл с исчерпанными попытками возвращает успех (`PushPhase.pushWithPlan` → `PhaseResult.Ok`, в сводке `failed = 1`), статус возвращается в «Ожидает», ошибка уходит только в журнал (`log.e` в `deferOrDeadLetter`). | Пробел в пользовательской части, а не в механике надёжности. **Решено** (ADR `2026-12-18`): признак на самом элементе списка, «нет сети» и «сервер не принял» — разные состояния, синхронизация не считается успешной, пока изменение не ушло. Реализация — change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`. |
| «Застрявшее изменение можно вернуть в очередь» | Операция «отдать исходящую запись» есть на уровне хранилища (`SyncDeadLetterDao.deleteOutbound`, входящие ключи отвергает), но production-вызывающей стороны нет: ни экрана, ни кнопки, ни автоматического правила. | **Решено** (ADR `2026-12-18`): возврат автоматический, без кнопки — цикл возвращает запись в очередь, когда сервер доступен; входящие непрочитанные события не возвращаются. |

## Уточнение профиля и владельца в PR #3684

Решение #3713 реализовано с токенами инкарнаций в локальной Room. Стирание
владельца выполняется атомарно и меняет его токен в той же транзакции.
Предыдущие наблюдения о сохранении служебных строк и о неатомарном стирании
относятся к исходному состоянию PR. Новое поведение проверяется в
`SyncProfileLivenessGuardTest`, `ProfileDeleteSyncStateTest`,
`OwnerScopedEraserRealDatabaseTest` и при переходе 60→61.

## Уточнение возврата и статусов в PR #3684

Первоначальные строки исследования о невозвращаемой полке и статусе «Ожидает»
фиксируют прежнее поведение. Автоматический возврат теперь проверен на Room в
`SyncShelfReturnTest`, а различение отказа сервера, транспорта и ожидающей
отправки — в `SyncStatusStatesTest`. Прежний тест `SyncShelfVisibilityTest`
заменяет свою характеристику на принятый контракт REQ-OS-033.

## Открытые вопросы

1. **#3713 — порядок удаления профиля и входящего разбора.** Принято решение в ADR `2026-12-18-profile-erase-ends-sync-history`: идентичность экземпляра профиля проверяется внутри транзакций, cursor, тень и стеллаж удаляются вместе с профилем. Реализация — change `2026-12-18-profile-erase-ends-sync-history` в PR #3684.
2. **Атомарность стирания аккаунта и legacy-состояние** — включены в PR #3684 по уточнению maintainer; #3743 остаётся источником исходного вопроса.
3. **Стоимость записи на стеллаж** — измерена; оснований менять механизм в этом PR нет.
4. **Восстановление занятых строк после аварийного окончания процесса** — #3797.
5. **Согласование cursor с фильтрацией более новых протоколов** — решение принято в #3793, см. ниже.
6. **Видимость возраста входящей записи на стеллаже** — #2494.
7. **Предел фонового цикла** — #3794, нужен ли и где он живёт.
8. **Что пользователь видит о состоянии синхронизации** — **решено** (ADR `2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself`, change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`): признак «ожидает отправки» на элементе списка, различение «нет сети» и «сервер не принял моё изменение», автоматический возврат записи в очередь без кнопки. Отображение времени последней успешной синхронизации — #3795.

### Стоимость записи на стеллаж (T012–T013)

`SyncShelfWriteCostTest` оборачивает реальный SQLiteDriver от
`DatabaseTestFixture.onDisk()`: считает первое выполнение каждого statement
(включая повторное выполнение после reset), а не число прочитанных строк.
Room открыт и прогрет до замера. Время — монотонные часы JVM в одном прогоне
18 декабря 2026 года на локальном хосте с параллельной сборкой. Каждый из 200
вызовов использует живой именованный профиль и настоящий
`SyncDeadLetterDao.shelveInboundAndTrim`.

| Пачка | SELECT | INSERT | UPDATE | DELETE | Все SQL statements, включая транзакции и служебные запросы Room | Время |
|---|---:|---:|---:|---:|---:|---:|
| Первые 200 событий | 1175 | 200 | 0 | 200 | 3133 | 497,47 мс |
| Повтор тех же 200 событий | 1184 | 200 | 200 | 200 | 3752 | 554,82 мс |

Проверки после замера подтверждают 200 уникальных записей и счётчик 2 после
повторной доставки. В указанные SELECT входят служебные чтения Room; число
не равно числу объявленных методов DAO. Замер не включает сеть, декодирование
и остальную часть pull. В этом запуске около 0,5 секунды на пачку до полного
лимита. Оптимизация пока не обоснована. Когда появится бюджет фонового цикла,
следует повторить измерение на целевом устройстве и решать по нему.

### Фактические проверки

- Красный прогон B1–B2: два теста упали на сохранившейся строке `sync_state`
  со `lastLsn = 42`, до добавления удаления по владельцу.
- Красный прогон B3: `SyncPullDeletedProfileApplyTest` упал на наличии записи
  времени после удаления профиля вторым экземпляром Room (26 тестов, 1 сбой).
- Зелёный focused-прогон `:shared:jvmTest -Ptest.tags=fast,slow` по
  `core.sync.*`, `OwnerScopedEraser*Test`, `LocalAccountClaimer*Test`,
  `ProfileDeleteSyncStateTest`, `SyncStateMigrationTest`, `feature.timetracking.*`,
  `TaskDocument*Test`: 84 класса, 679 тестов, 0 ошибок. Включает новые файловые
  Room-тесты, замер стеллажа и тесты фатальных ошибок/отмены.
- Полный fast-прогон `./gw :shared:jvmTest :shared:archTest -Ptest.population=fast`: 744 класса и 6471 тест JVM, 81 класс и 486 тестов arch, 0 ошибок. После уточнения сканеров и follow-up: 193 класса, 1601 JVM-тест, 0 ошибок. Полный arch (92 класса, 551 тест) выявил один старый дефект SQL — `SyncDeadLetterDao.deleteOutbound` без владельца. Сканеры T023 и T040 прошли. Outbound delete получил `owner_id` и реальный тест отказа чужому владельцу; повторный прогон прошёл: 94 теста DAO/фейков, 37 архитектурных тестов, 0 ошибок.

## Аудит путей входящей записи (T019, T039–T040)

`SyncDocumentWriter.upsert` направляет семь типов документов. Шесть обычных
типов получают проверку **целевой** области внутри `UnitOfWork.write`.

| Тип | Реальный путь записи | Проверка после исправления |
|---|---|---|
| Task | `TaskRepositoryImpl.upsert(TaskDocument)` | `assertScopeAlive(task.userId)` до записи строки и её связей. |
| Note | `NotesRepositoryImpl.upsert` | `assertScopeAlive(note.userId)` до DAO. |
| Project | `ProjectsRepositoryImpl.upsert(ProjectDocument)` | `assertScopeAlive(document.project.userId)` до DAO и связей. |
| Tag | `TagsRepositoryImpl.upsert` | `assertScopeAlive(tag.userId)` до DAO. |
| TagGroup | `TagGroupRepositoryImpl.upsert` | `assertScopeAlive(tagGroup.userId)` до DAO. |
| TimeEntry | `TimeTrackingRepositoryImpl.upsert` | `assertScopeAlive(entry.userId)` до DAO; `SyncDocumentWriter` пробрасывает `Result.failure`. |
| Profile | `ProfileRepositoryImpl.applyRemote` → `ProfileDocumentSync` | Документ области аккаунта создаёт/удаляет саму область. Проверка живости целевого профиля здесь неуместна. |

Удаление обычных документов меняет существующие scoped-строки; удаление
профиля выполняет wipe и удаление его строки через транзакцию. Другие пути
из #3626 и причины исключений зафиксированы в ADR
[remote document writes check their own profile](../../docs/decisions/2026-12-18-remote-document-writes-check-their-own-profile.md).
Исходный guard описан в [ADR 2026-12-14](../../docs/decisions/2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone.md).

### Материал решения #3713 (T020–T022)

| Вариант | Цена | Критерий выбора |
|---|---|---|
| Сериализация erase/pull по области | Координация на всё время сетевого запроса; process-local mutex не виден второй Room. | Подходит только при доказанном единственном процессе и отсутствии длинной сетевой паузы. |
| Проверка существования при фиксации документа | Один read в существующей транзакции; без новой схемы. | Закрывает удаление без повторного создания. Не распознаёт восстановление того же id. |
| Идентичность экземпляра профиля при фиксации | Durable token, интеграция с созданием/restore и миграция; один read и сравнение в существующих транзакциях. | Выбран: `BackupImporter.applyGroups` восстанавливает `ProfileDto.id` и `createdAt`, поэтому проверка существования не отличает старую жизнь от новой. |

Решение и судьба cursor, shadow и shelf оформлены отдельным
[ADR](../../docs/decisions/2026-12-18-profile-erase-ends-sync-history.md) и
[change](../../openspec/changes/2026-12-18-profile-erase-ends-sync-history/proposal.md).
В рамках текущей спецификации исправлены B1–B3. B4–B5 переданы в
`the-user-sees-what-is-stuck` (REQ-OS-032, 033, 034), B6 — в #3713. [Материал решения добавлен в issue](https://github.com/gazon1/sing/issues/3713#issuecomment-7849704841).

Дополнительные проверки перед публикацией: `just lint-changed`, `LINT_BASE=origin/dev just mdcheck-changed`, `easement check` (0 нарушений), валидатор OpenSpec (107 из 107).

### Граница ошибок (T016)

В `PullPhase.pullWithSession`, `fetchProfileSnapshot`, `applyProfileSnapshotDocument`,
`PushPhase.pushWithPlan` и `SyncCoordinator.runCycleCatching` граница ловит
`Exception` после отдельного проброса `CancellationException`. `runCatchingCancellable`
в обработчике документа, записи стеллажа и освобождении claim использует те же
две ветки; `Error` не нормализуется. Освобождение claim выполняется в `NonCancellable`,
даже если отправляющая корутина отменена.

### Один цикл за раз (T023–T024)

`SyncCoordinatorCoalescingTest` создаёт production `SyncCoordinator`, передаёт
ему управляемое выполнение цикла и проверяет конкурентность и ответы
ожидающим; это тест координатора, а не его копии. `SyncDiModule` передаёт
`engine.syncOnce()` только как `runCycle` координатора. Основные вызовы
`SyncRepositoryImpl.syncOnce()`, `SyncOutboxWorker`, `SyncPushJob`,
`RefreshCoordinator`, `AccountSwitcher`, `SyncViewModel` направляют запрос
через фасад/координатор. `SyncRunner` также использует координатор.

Исходный текст US5 не учитывал разрешённый capability-спекой REQ-OS-008 один
последовательный follow-up. Контракт capability сохранён по подтверждению maintainer 18 декабря 2026 года. Архитектурный тест
проверяет прямые вызовы фаз и `syncOnce` из всех source set модуля с engine.
Тест с приостановленным follow-up проверяет, что ожидающие первого завершения
получают его результат и не ждут окончания дополнительного цикла.

### Видимость состояния (T029)

| Поверхность | Что показывает или хранит |
|---|---|
| `SyncSettingsScreen.SyncSettingsContent` | Строка `Sync now` с `Idle`, `Syncing…`, `Offline`, `Error` и `errorMessage`; счётчика очереди и стеллажа нет. |
| `SyncViewModel.SyncState` | `status`, `errorMessage`, `lastSyncedAt` (приходит из `SyncStateRepository`, но экран его не отображает). |
| `SyncEngine.status` / `lastPush` | При исчерпании попыток `PushSummary.failed` увеличивается, итог фазы успешный, статус после цикла `Idle`. |
| `SyncDeadLetterDao` | `getAll()` и `watch()` не читаются production-экраном; erase и preview используют owner-scoped подсчёт и удаление. |

На момент исходной инвентаризации `SyncShelfVisibilityTest` закреплял результат
цикла и сохранённую запись. REQ-OS-033–034 отдельного change изменили это
поведение. Теперь `SyncEngine` возвращает исчерпавшие бюджет исходящие патчи
в очередь в доступном сетевом цикле, а статус отражает оставшиеся изменения.

`PendingSyncMarkerTest` на файловой Room подтвердил три сценария: все типы
документов из очереди и исходящего стеллажа отмечены после перезапуска,
другие владельцы, профили и входящие события исключены, принятие первого из
двух патчей сохраняет признак до принятия последнего. Контракт одного
пакетного запроса проверен на Room и двух реализациях DAO-fake. В целевом
прогоне после реализации прошли 113 тестов из девяти классов. Ещё 14
desktop Compose-тестов проверили списки задач, заметок, проектов и
отображение состояний на экране синхронизации.

Отдельное уточнение необходимо для окончательных отказов протокола
(`TERMINAL_ERRORS`): прежняя ветвь `PushPhase` удаляет отклонённый патч.
Условие REQ-OS-032 о сохранении признака до принятия требует согласовать
хранение этих патчей с действующей политикой, исключающей их повторную отправку.

## Что спецификация не пересказывает

- Имена классов и методов — только как ссылки на доказательство.
- Механику Kotlin, Room и корутин — кроме той, что несёт архитектурную гарантию (транзакционность проверки живости).
- Схему базы и текст SQL — кроме случаев, где именно SQL является гарантией (например, фильтр по виду записи стеллажа).
- Детали Google Calendar сверх транспортной границы: они живут в `openspec/specs/calendar-sync/spec.md`.

## Согласование с dev

PR #3772 (issue #3760, merge 817e921aa39) ввёл удержание cursor перед
нечитаемым событием, ADR 2026-12-18-the-pull-cursor-holds-at-an-event-this-build-cannot-read
и спецификацию 017-sync-recovery-and-consistent-snapshots. PR #3783
(523422cdb67) посвящён сохранению неизвестных полей документов.
Исходный HEAD PR #3684 — 0b48ee6a9b1, merge-base — 7dfcb8147c6.

В #3793 принято решение: успешная запись Corrupt на стеллаж сохраняет диагностику,
cursor остаётся перед событием; Unsupported блокирует pull без записи corrupt-строки.
Оба исхода блокируют последующие события и отметку об успехе. Существующая
транзакция записи и trim, область записи и идентичность повторной доставки
сохраняются. FR-006/SC-002 согласованы с #3760.

До исправления три регрессионных теста SyncEnginePullDeadLetterRoomTest упали
на production PullEventHandler/PullPhase и файловой Room: corrupt — ожидаемый
cursor 5, фактический 15; новая версия протокола — 0 вместо 10; неизвестный тип
ленты — 5 вместо 15. Это воспроизводит потерю позиции независимо от успешной
записи диагностики.

После исправления прогон пакета core.sync (fast,slow) на 650 тестах из 78
классов завершил JVM-тесты без ошибок. В том числе 5 тестов
SyncEnginePullDeadLetterRoomTest, 14 SyncEnginePullDeadLetterTest, 19
SyncDeadLetterDaoStatementsTest и 75 проверок трёх реализаций
SyncDaoGuardContractTest. Реальный SQLite trigger принудительно прерывает trim,
и транзакция откатывает как вставку диагностики, так и увеличение счётчика
повторной доставки. Сценарий отсутствующего handler сохраняет прежний timestamp
успешного sync и блокирует последующее событие.

### Итоговая проверка согласованного PR (2026-12-19)

| Проверка | Результат |
|---|---|
| Компиляция shared:compileKotlinJvm | Успех |
| SyncEnginePullDeadLetterTest и SyncEnginePullDeadLetterRoomTest | 14 + 5 тестов, 0 ошибок |
| PullPhaseProtocolViolationTest | 1 тест, 0 ошибок |
| PullPhaseTest | 14 тестов, 0 ошибок |
| SyncDeadLetterDaoStatementsTest | 19 тестов, 0 ошибок |
| RoomSyncDaoGuardContractTest, SharedFakeSyncDaoGuardContractTest, JvmFakeSyncDaoGuardContractTest | 75 тестов, 0 ошибок |
| Целевой прогон перечисленных классов, fast,slow | 128 тестов, 0 ошибок |
| Весь пакет core.sync, fast,slow | 650 тестов, 0 ошибок |
| shared:archTest, fast,slow | 551 тест, 0 ошибок (486 в стандартном профиле) |
| just lint-changed, mdcheck-changed, easement check | Успех, архитектурных нарушений 0 |
| OpenSpec strict validation и spec requirement traceability | 107/107 артефактов OpenSpec; проверка связей требований успешна |
| Gate script tests | 4715 тестов, 12 пропусков, 0 ошибок; оба прогона внутри check.sh также успешны |
| Полный check.sh | Exit 0, ALL CHECKS PASSED; shared:jvmTest 6443, desktopApp:test 341, Android host test 39, archTest 486, детект и сборка debug APK успешны |

Первый полный прогон остановился на проверке повторного вычисления app-config
при параллельной работе Gradle в том же worktree. Отдельный повтор
fingerprint-гейта и второй, последовательный полный check.sh прошли.
CI на коммите bae2a9ae113 успешно завершил второй attempt после сетевого
отказа actions/checkout в первом. Merge-base с dev теперь 523422cdb67.

### Проверка lifecycle и пользовательской видимости (2026-12-19)

На файловой Room исходный pull после удаления и восстановления профиля
записывал диагностику в новую инкарнацию. Стирание аккаунта оставляло
частично удалённые данные при ошибке. Регрессионные тесты до исправления
подтвердили оба нарушения. Миграция 60 → 61 сохраняет токен при обычном
обновлении профиля, а восстановление получает новый токен. Транзакции
owner erase проверены с rollback, отменой и повторным открытием базы.

Первый полный JVM-прогон выявил пропущенные исключения двух локальных таблиц
в тестовом реестре backup и копирование фатальной ошибки при переходе
в coroutine context инкарнации. Дополнительный тест на файловой Room
воспроизвёл вторую регрессию. После исправления 55 целевых тестов, полный
набор JVM из 6446 тестов и полный набор desktop из 341 теста прошли.

На коммите `7be04c6add5` повторно прошли целевые тесты
(263 проверки), полный shared JVM (6446), архитектурный набор (486),
компиляция JVM, Android и AndroidTest, проверки Kotlin и Markdown,
easement (0 нарушений), цепочка схемы Room до версии 61 и OpenSpec
(107 из 107 артефактов). Проверки профиля и удаления аккаунта завершены.
