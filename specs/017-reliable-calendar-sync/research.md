# Research: чем подтверждены утверждения спецификации

Документ отвечает на вопрос: какие утверждения `spec.md` подтверждены кодом и тестами, а какие — только намерением. Каждая строка — проверяемое утверждение, а не пересказ кода.

Источники: ветка PR #3684 (`feat(sync,network): the boundaries that retry, and the shelf that keeps`), текущий `HEAD` ветки `3594-3595-3596-3597-2138-2493`.

## Подтверждено кодом и тестами

| Утверждение из `spec.md` | Где в коде | Чем проверяется |
|---|---|---|
| Изменение лежит в очереди отправки и переживает перезапуск | `core-database/.../sync/SyncOutbox.kt` (таблица `sync_outbox`, `attempts`, `next_attempt_at`, `claim_token`) | `PatchRetryPolicyTest`, `SyncOutboxTest` |
| Неудачная отправка увеличивает счётчик и отодвигает следующую попытку | `PushPhase.deferOrDeadLetter` | `PatchRetryPolicyTest`, push-тесты |
| Исчерпание попыток переносит операцию на стеллаж вместе с владельцем и профилем | `PushPhase.deferOrDeadLetter` → `SyncDeadLetterDao.insert` | `SyncDeadLetterDaoStatementsTest` |
| Задержка растёт с потолком, арифметика не переполняется, плохая конфигурация отвергается | `PatchRetryPolicy` (`init`-проверки, `delayFor`) | `PatchRetryPolicyTest` |
| Cursor двигается только над применённым или записанным событием | `PullPhase.applyPage`, `PullPhase.finishPull` | `SyncEnginePullTest`, `PullPhaseTest`, `SyncEnginePullDeadLetterTest` |
| Неудачная запись на стеллаж останавливает разбор и оставляет cursor перед событием | `PullPhase.recordCorruptEvent` → `ShelfOutcome.Failed` | `SyncEnginePullDeadLetterTest` |
| Повторная доставка не создаёт вторую запись и не сбрасывает время первого появления | `SyncDeadLetterDao.insertInbound` (`OnConflictStrategy.IGNORE`) | `SyncDeadLetterDaoStatementsTest` |
| Счётчик доставок трогает только входящие записи | `SyncDeadLetterDao.bumpInboundDelivery` (`patch_id LIKE 'pull:%'`) | `SyncDeadLetterDaoStatementsTest` |
| Запись, только что записанная, переживает сборочный проход по пределу | `SyncDeadLetterDao.trimInboundForOwnerRows` (`protectedPatchId`) | `SyncDeadLetterDaoStatementsTest` |
| Предел входящих записей на аккаунт — 200 | `PullPhase.MAX_SHELVED_INBOUND_ROWS` | `SyncEnginePullDeadLetterTest` |
| Входящая запись не может вернуться в очередь отправки | `SyncDeadLetterDao.delete`/`deleteOutbound` (`NOT LIKE 'pull:%'`) | `SyncDeadLetterDaoStatementsTest` |
| Удаление аккаунта забирает оба вида записей стеллажа | `SyncDeadLetterDao.deleteForOwner`, `OwnerScopedEraser.erase` | `OwnerScopedEraserTest` |
| Служебные записи pull проверяют живость профиля в той же транзакции | `SyncStateDao.setLastLsnForLiveProfile`/`recordSuccessfulSyncForLiveProfile`/`ensureRowForLiveProfile`, `SyncDeadLetterDao.shelveInboundAndTrim`, `SyncShadowDao.confirmPulledEntity` | `SyncProfileLivenessGuardTest`, `SyncDaoGuardContractTest`, `SyncProfileLivenessGuardContractTest` |
| Область аккаунта и профиль по умолчанию работают без строки профиля | те же проверки (`profileId.isNotEmpty() && profileId != DEFAULT_PROFILE_ID`) | `SyncProfileLivenessGuardTest`, `SyncEnginePullDeadLetterTest` |
| Удаление профиля оставляет служебные строки, но они инертны | `ProfileRepositoryImpl.deleteWithUnsentChanges` → `wipeProfile` → `ContentResetter` | `ProfileDeleteSyncStateTest` (на настоящей базе) |
| Сетевой повтор — только GET, только 408/5xx и транспортные сбои, три попытки | `HttpRetryPolicy.installSafeReadRetry` | `SafeReadRetryTest` |
| 410, 412, 403, 404 не повторяются | те же предикаты | `SafeReadRetryTest`, `GoogleCalendarEventSourceStatusTest` |
| Таймаут запроса покрывает и повторы | `HttpClientFactory.installSharedTimeouts` (устанавливается до retry) | `SafeReadRetryTest` («the request timeout covers the retries too») |
| Отменённый запрос не повторяется | предикаты исключают отмену и таймауты | `SafeReadRetryTest` |
| Изменяющие запросы и смена токена выполняются один раз | политика подключается к клиенту календаря только для чтений; OAuth-клиент — `HttpRetryPolicy.None` | `SafeReadRetryTest`, `GoogleCalendarEventSourceRetryTest` |
| Отмена пробрасывается, фатальная ошибка не нормализуется | `PullPhase.pullWithSession`, `fetchProfileSnapshot`, `applyProfileSnapshotDocument`, `PushPhase.pushWithPlan` — `catch (Exception)` | `SyncEnginePullTest`, `PushPhaseTest` |
| Одновременно идёт один цикл синхронизации | `SyncCoordinator.request()` (слитый канал), `SyncRepositoryImpl.syncOnce` | `SyncCoordinatorCoalescingTest`, `SyncSingleFlightEntryPointTest` (arch) |
| Стеллаж — обязательная зависимость разбора, а не nullable | `PullPhase.deadLetterDao` (non-null), wiring | `PullPhaseShelfWiringTest` (arch) |
| Миграция 59 → 60 сохраняет старые записи без приписанного профиля | `Migration59To60`, `sync_dead_letter.profile_id TEXT NOT NULL DEFAULT ''` | `Migration59To60Test`, `MigrationRoundTripTest` |

## Задумано, но не доказано

| Утверждение | Что не доказано | Почему |
|---|---|---|
| «Удаление профиля во время разбора не приводит к применению чужого события» | Служебные записи (стеллаж, тень, cursor, отметка) защищены транзакционной проверкой живости. Запись пользовательского документа защищена guard-ом записи из ADR `2026-12-14-a-writer-may-not-save-into-a-profile-that-is-gone` (`assertCanWrite` → `assertScopeAlive`): отказ, когда профиль удалён, и отказ в той же транзакции, что и запись. Покрытие неполно: `TimeTrackingRepositoryImpl.upsert` (путь применения документов времени) намеренно не читает текущего пользователя («No `currentUser` read on purpose») и живость профиля не проверяет; guard спрашивает профиль текущей области, а не области пришедшего события; сам ADR перечисляет непокрытые пути в #3626. | Открытый вопрос #3713. Нужен выбор минимального механизма; локальный мьютекс защитой от гонки между процессами или экземплярами базы не является. |
| «Оставшиеся служебные строки удалённого профиля никому не мешают» | Они инертны (запись отвергается), но остаются в базе: cursor, тень, записи стеллажа. | Часть #3713; отдельного решения нет. |
| «Каждая запись пользовательского документа защищена проверкой живости профиля» | Большинство путей — да (`assertCanWrite`/`assertScopeAlive` внутри транзакции), но не все: `TimeTrackingRepositoryImpl.upsert` и пути из перечня #3626 — нет. | Список непокрытых путей живёт в ADR `2026-12-14` и в #3626; он должен быть закрыт до того, как «защита фактического изменения» станет гарантией. |
| «Запись на стеллаж достаточно дешёва» | Каждое непрочитанное событие делает вставку, обновление счётчика при повторе, проверку наличия и сборочный проход по пределу. | Профилирования нет; оптимизация вслепую запрещена. |
| «Общий предел фоновой работы существует» | Есть 30 секунд на HTTP-обмен и 10 попыток патча; предела «весь цикл» нет. Бюджет объявлен в конфигурации приложения (`config/app-config/parts/Sync.pkl`) и читается оттуда (ADR `2026-12-18-the-background-sync-budget-lives-in-the-app-config`). | Требования к продукту не сформулированы: обещания пользователю по-прежнему нет. |
| «После смены аккаунта не остаётся его служебных строк» | Стираются документы, очередь, стеллаж и тени владельца; строки состояния синхронизации (cursor) удаляются только целиком, и production-вызова такого удаления нет, поэтому cursor уходящего аккаунта остаётся. | Уборка служебных строк — часть #3713; область по-прежнему включает владельца, так что чужие данные не показываются. |
| «Событие чужого профиля отбрасывается до обращения к стеллажу» | Порядок фильтрации по профилю и владельцу — в коде (`event.belongsTo(scope)` до записи) и закреплён тестом `SyncEnginePullDeadLetterTest`: «an event of another profile never reaches the shelf». | Подтверждено. |
| «Пользователь увидит, что изменение застряло» | Не увидит. Ни один экран не читает `SyncDeadLetterDao.watch()`/`getAll()`: единственные потребители — фейки и тесты. Хуже того, цикл с исчерпанными попытками возвращает успех (`PushPhase.pushWithPlan` → `PhaseResult.Ok`, в сводке `failed = 1`), статус возвращается в «Ожидает», ошибка уходит только в журнал (`log.e` в `deferOrDeadLetter`). | Пробел в пользовательской части, а не в механике надёжности. **Решено** (ADR `2026-12-18`): признак на самом элементе списка, «нет сети» и «сервер не принял» — разные состояния, синхронизация не считается успешной, пока изменение не ушло. Реализация — change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`. |
| «Застрявшее изменение можно вернуть в очередь» | Операция «отдать исходящую запись» есть на уровне хранилища (`SyncDeadLetterDao.deleteOutbound`, входящие ключи отвергает), но production-вызывающей стороны нет: ни экрана, ни кнопки, ни автоматического правила. | **Решено** (ADR `2026-12-18`): возврат автоматический, без кнопки — цикл возвращает запись в очередь, когда сервер доступен; входящие непрочитанные события не возвращаются. |

## Открытые вопросы

1. **#3713 — сериализация удаления профиля и входящего разбора.** Направления: сериализация erase и pull для одного владельца; «поколение» (generation/epoch) профиля, проверяемое при фиксации; транзакционная проверка актуальности профиля при записи документа. Внедрять все три нельзя — сначала минимальный.
2. **Уборка служебных строк удалённого профиля** — часть #3713.
3. **Стоимость записи на стеллаж** — измерить, потом решать.
4. **Видимость возраста записи на стеллаже** для пользователя.
5. **Предел фонового цикла** — нужен ли, и где он живёт.
6. **Что пользователь видит о состоянии синхронизации** — **решено** (ADR `2026-12-18-the-user-sees-what-is-stuck-and-it-returns-itself`, change `openspec/changes/2026-12-18-the-user-sees-what-is-stuck/`): признак «ожидает отправки» на элементе списка, различение «нет сети» и «сервер не принял моё изменение», автоматический возврат записи в очередь без кнопки. Открытым остаётся время последней успешной синхронизации — его в решении нет.

## Что спецификация не пересказывает

- Имена классов и методов — только как ссылки на доказательство.
- Механику Kotlin, Room и корутин — кроме той, что несёт архитектурную гарантию (транзакционность проверки живости).
- Схему базы и текст SQL — кроме случаев, где именно SQL является гарантией (например, фильтр по виду записи стеллажа).
- Детали Google Calendar сверх транспортной границы: они живут в `openspec/specs/calendar-sync/spec.md`.
