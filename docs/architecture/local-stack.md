# Локальный стек Supabase — как поднять и применить миграции

Две вещи в этом репозитории живут на сервере: политики бакета `backups` и таблица
`google_calendar_grants`. Обе приходят миграциями, и до сегодня некуда было их
применить и посмотреть на результат — только «прочитать SQL и сказать, что он
выглядит правильно».

Этот документ — рецепт, который поднимает стек, применяет миграции этого
репозитория и даёт проверить результат на живой базе.

## Что нужно

- Docker с Compose.
- Клон инфраструктурного репозитория: `gazon1/supabase-repo-sing`. Там compose,
  `.env.example` и генератор ключей.
- Этот репозиторий — ради миграций в `infra/supabase/migrations/`.

## Подъём

```bash
git clone https://github.com/gazon1/supabase-repo-sing.git
cd supabase-repo-sing

cp .env.example .env
# Заполнить значения, помеченные "← CHANGE THIS".
# Ключи можно сгенерировать: bash scripts/generate-keys.sh

# Файлы инициализации базы (роли, jwt, пулер) — из upstream supabase:
curl -sL https://github.com/supabase/supabase/archive/refs/heads/master.tar.gz \
  | tar -xz --strip=4 \
    supabase-master/docker/volumes/db \
    -C volumes/db

chmod +x entrypoint.sh
```

Дальше — только те сервисы, которые нужны для проверки. Полный стек тянет
studio, logflare, realtime и vector, а здесь они не используются:

```bash
docker compose up -d db auth rest storage minio minio-createbucket kong
```

### Два отличия от upstream-compose

Файл `infra/supabase/local-stack/docker-compose.override.yaml` в этом репозитории — это
тот же override, который лежит в инфраструктурном репозитории
(`gazon1/supabase-repo-sing`, коммит `d3e0907`). Скопируйте его рядом с
`docker-compose.yaml` — Compose подхватит его сам:

```bash
cp <путь-к-этому-репозиторию>/infra/supabase/local-stack/docker-compose.override.yaml .
```

Что он чинит:

1. **Образ инициализатора бакета.** Закреплённый тег `minio/mc` больше не
   существует на Docker Hub — репозиторий там удалён, — и инициализатор не
   стартовал. Теперь используется образ самого minio-сервера: он содержит тот же
   самый бинарник `mc`.
2. **Регион storage-бэкенда.** `GLOBAL_S3_REGION` не задан, и без него бэкенд
   отвечает «not-specified», который S3-бэкенд отклоняет со «Region is missing»
   — на каждом удалении объекта, а загрузка с `upsert` удаляет старый объект
   перед записью нового. Бэкенд читает регион из `SERVER_REGION` / `REGION`, и
   override задаёт оба.

## Миграции

Миграции лежат в **этом** репозитории, а не в стеке, поэтому команда выполняется
из каталога этого репозитория (или с абсолютным путём):

```bash
for sql in infra/supabase/migrations/*.sql; do
  echo "--- $sql"
  docker exec -i supabase-db psql -U postgres -d postgres -q < "$sql"
done
```

Миграции этого репозитория идут поимённо, в этом порядке:

| Файл | Что делает |
|---|---|
| `2026-10-07-sync_schema.sql` | схема синхронизации, функции RPC |
| `2026-10-24-backup_storage_bucket.sql` | бакет `backups` и его политики RLS |
| `2026-10-24-google_calendar_grants.sql` | таблица грантов Google Calendar |
| `2026-10-26-sync-workflow-state.sql` | поле workflowState в allowlist |
| `2026-11-15-sync-task-description-html.sql` | поле descriptionHtml в allowlist |
| `2026-11-22-sync-note-project-attachment.sql` | поле projectId заметки в allowlist |
| `2026-11-22-sync-task-sort-order.sql` | поле sortOrder задачи в allowlist |
| `2026-12-16-sync_profile_documents.sql` | профиль как документ; перенос старых колонок в `doc` |
| `2026-12-17-sync-capabilities-devices.sql` | capabilities-фильтр pull, реестр устройств и legacy-наблюдение |
| `2026-12-18-sync-profile-snapshot.sql` | server snapshot профильных документов (включая tombstones) для восстановления после обновления legacy-клиента |
| `2026-12-18-sync-profile-snapshot2-boundary.sql` | тот же snapshot, но с `boundaryLsn` — границей, до которой snapshot перекрывает feed (имя `snapshot2` — чтобы файл применялся после `sync-profile-snapshot.sql`) |
| `2026-12-18-sync-profile-snapshot3-owner-lock.sql` | advisory-lock по владельцу: `sync_batch_apply()` и `sync_profile_snapshot()` сериализуются, поэтому `boundaryLsn` — это commit watermark, а не `max(nextval)` (имя `snapshot3` — чтобы файл применялся после `sync-profile-snapshot2-boundary.sql`) |
| `2026-12-18-sync-protocol-compatibility.sql` | `sync_protocol_policy()` — версии протокола, которые сервер принимает и которые он отдаёт; таблица политики наполняется значениями по умолчанию |
| `2026-12-21-profile-tombstone-refusal.sql` | `sync_batch_apply()` читает tombstone профиля до применения: патч, адресованный удалённому профилю, отклоняется с `profile_deleted` вместо применения; «чисткой» считается только `set` поля `deletedAt` со значением, которое сервер читает как дату; `sync_profile_snapshot()` отвечает из серверной колонки `deleted_at`, поэтому документ не может спрятать tombstone (ADR `docs/decisions/2026-12-21-the-server-refuses-to-resurrect-a-deleted-profile.md`) |
| `2026-12-21-sync-protocol-policy-acl.sql` | права на `sync_protocol_policy()`: `service_role` — читать, `public`/`anon`/`authenticated` — отозвать; политика протокола это серверная настройка, а не то, что читает клиент |

`infra/supabase/sync_field_allowlist_seed.sql` — описание, а не миграция: он
перечисляет имена полей, которые сервер принимает в патче, и лежит вне
`infra/supabase/migrations/` именно потому, что это описание, а не изменение
живой таблицы. Живую таблицу наполняет `2026-10-07-sync_schema.sql`.

## Проверка миграций без стека — `:integration-tests`

Полный стек (auth, storage, kong) нужен, чтобы **пользоваться** базой. Чтобы
**проверить миграции**, достаточно самой базы: интеграционный набор поднимает
контейнер с тем же образом, который закреплён в инфраструктуре, применяет
миграции этого репозитория штатным Supabase CLI и читает получившийся каталог.

```bash
./gw :integration-tests:test
```

Требования и закреплённые версии:

| Что | Версия | Где закреплено |
|---|---|---|
| Docker | любой с работающим daemon | — |
| Образ базы | `supabase/postgres:15.8.1.085` | `integration-tests/.../SupabasePostgres.kt` |
| Supabase CLI | `2.122.1` (SHA-256 архива проверяется) | `integration-tests/gradle/supabase-cli.gradle.kts` |

CLI скачивается задачей Gradle в `integration-tests/build/supabase-cli/` и не
попадает в репозиторий. Образ тянется Docker-ом и кэшируется локально. Задача
скачивания объявляет версию, адрес и SHA-256 своими входами, а рядом с бинарником
лежит штамп этих трёх значений: смена любого из них означает повторное
скачивание, а не использование оставшегося бинарника.

В CI этот набор живёт в отдельном workflow `supabase-migrations.yml` и
запускается ровно на одном событии — на PR, который сливает `dev` в `main`.
Ни PR в `dev`, ни push в `dev`, ни nightly его не запускают: образ весит
2.9 GB, и такой ценой платить за каждый PR нельзя. Лейн срабатывает ДО мержа
и блокирует его: гейт `Migrations` входит в branch protection ветки `main`, так
что битая миграция останавливает мержа, а не приезжает в `main` постфактум.
ADR `docs/decisions/2026-12-18-the-migration-suite-guards-the-merge.md`.

Что набор проверяет: чистую установку всей цепочки, права
`public.sync_events_since(bigint, integer, text)`, заполнение
`sync_field_allowlist`, бакет `backups` и его четыре политики — на образе без
`storage.buckets.public` и на образе с этой колонкой, — обновление уже
развёрнутой базы и то, что файл с неверной сигнатурой гранта действительно
не применяется. Подробности архитектуры — ADR
`docs/decisions/2026-12-17-the-migrations-are-checked-by-postgresql.md`.

Имя индекса, объявленное в корпусе дважды, и сигнатура функции, объявленная
дважды в одном файле, — это утверждения самого сервера: цепочка с таким
объявлением не применяется, и сообщает об этом PostgreSQL, а не читатель
файлов. Отдельного гейта, который пересказывает вердикт сервера на Python, нет:
вердикт у корпуса один, и он выносится на merge-лейн: набор живёт в
workflow `supabase-migrations.yml`, который срабатывает на PR `dev` -> `main`
до мержа и блокирует его гейтом `Migrations`.

Диагностика при падении:

- вывод Supabase CLI печатается в сообщении упавшего теста — он называет
  конкретное утверждение, которое не выполнилось;
- таймаут не останавливает ожидание: CLI убивается вместе со своими потомками,
  а в сообщении называется тот срок, который сработал, и приведён весь
  собранный вывод;
- вывод CLI хранится в двух мегабайтах; если его больше, текст прямо говорит,
  что он обрезан, сколько символов потеряно и какой был предел — на пути
  ошибки предел тот же, ошибка не отменяет ограничение;
- потомки, которые CLI успел запустить, добиваются в пределах ограниченного
  времени; процесс, который успел выйти из отслеживаемого дерева, уже не
  является потомком CLI и его гибель не гарантирована;
- отчёт Gradle: `integration-tests/build/reports/tests/test/index.html`;
- если падение в `initializationError` с «Cannot connect to the Docker
  daemon» — Docker не запущен или нет доступа к сокету;
- если падение с «pull access denied» / «no such image» — образ не скачан и
  нет сети до registry.

В CI набор запускается в двух местах: в задании `JVM tests` — тем же вызовом,
что и остальные JVM-тесты, — и отдельным шагом в быстрой полосе
`Affected tests`, когда изменились миграции или сам набор. Вторая полоса нужна
потому, что PR в `dev` не запускает `JVM tests` вовсе: быстрая полоса берёт
классы по карте влияния, а набор, применяющий SQL-файлы, не отображается ни на
один Kotlin-исходник. Без этого шага изменение миграции дошло бы до CI и не было
бы применено к серверу. Фильтр полосы называет и входы Gradle (каталог версий,
wrapper, `settings.gradle.kts`) и сам workflow: набор — это Gradle-модуль, и
изменение того, на чём он работает, меняет и то, что он проверяет.

## Как проверить, что применилось

Политики бакета — проверка последнего сегмента пути (см. ADR про каталоги):

```bash
docker exec supabase-db psql -U postgres -d postgres -tAc \
  "select policyname, cmd, with_check from pg_policies
   where tablename='objects' and schemaname='storage';"
```

Гранты Google:

```bash
docker exec supabase-db psql -U postgres -d postgres -tAc \
  "select count(*) from information_schema.tables
   where table_name='google_calendar_grants';"
```

## SQL-тесты сети синхронизации

После применения миграций можно прогнать серверные проверки:

```bash
docker exec -i supabase-db psql -U postgres -d postgres -v ON_ERROR_STOP=1 \
  -f docs/sync-server-integration-test.sql
docker exec -i supabase-db psql -U postgres -d postgres -v ON_ERROR_STOP=1 \
  -f infra/supabase/tests/2026-12-16-profile-migration-regression.sql
docker exec -i supabase-db psql -U postgres -d postgres -v ON_ERROR_STOP=1 \
  -f infra/supabase/tests/2026-12-18-sync-profile-snapshot-boundary-regression.sql
docker exec -i supabase-db psql -U postgres -d postgres -v ON_ERROR_STOP=1 \
  -f infra/supabase/tests/2026-12-18-sync-cursor-hold-replay-regression.sql
docker exec -i supabase-db psql -U postgres -d postgres -v ON_ERROR_STOP=1 \
  -f infra/supabase/tests/2026-12-18-sync-unknown-field-preserved.sql
docker exec -i supabase-db psql -U postgres -d postgres -v ON_ERROR_STOP=1 \
  -v dblink_connstr='host=/var/run/postgresql dbname=postgres user=supabase_admin password=postgres' \
  -f infra/supabase/tests/2026-12-21-profile-tombstone-refusal-regression.sql
```

Первый файл проверяет RPC синхронизации (включая capabilities и реестр устройств) на
подготовленных пользователях из своего заголовка; второй создаёт legacy-строку
`sync_profiles`, применяет миграцию документов и проверяет перенос данных, после чего
откатывает транзакцию; третий проверяет, что snapshot профилей называет границу
(`boundaryLsn`) и что фильтр capabilities ничего не удаляет с сервера; четвёртый
проверяет, что сервер отдаёт событие, которое клиент не может прочитать, и что отказ
клиента его не расходует: следующий pull с той же позиции отдаёт его снова. Запускать
их следует на базе без пользовательских данных или в обёртке `begin; … rollback;`.

Пятый файл проверяет, что правка старого клиента не удаляет поле, которого этот
клиент не знает: в строке лежит поле, написанное более новой сборкой, и патч старого
клиента (он называет только известное ему поле) оставляет его на месте. Там же
показано, что `unset` этого поля сервер принимает и значение удаляет — поэтому правило
живёт на клиенте, а не на сервере.

Шестой файл проверяет отказ сервера воскресить удалённый профиль: отказ по патчу
(не по батчу), правило «чистка» (операция удаления должна быть `set` поля
`deletedAt` со значением, которое сервер читает как дату — пустое или нечитаемое
значение отклоняется и не оставляет строки; пустой набор операций чисткой не
является), авторитетный tombstone в snapshot (документ не может его спрятать),
owner-lock (запись и snapshot сериализованы) и права на `sync_protocol_policy()`. Он применяет **всю** цепочку миграций — включая
миграцию совместимости протокола, которая когда-то сняла owner-lock с
`sync_batch_apply`, — и поэтому проверяет восстановление блокировки на той цепочке,
которая есть сейчас. Конкурентные сценарии настоящие: независимые соединения и
транзакции через `dblink`, а ожидание читается из `pg_locks` и `pg_stat_activity`, а
не выводится из задержки. Ему нужен `dblink_connstr` — как и файлу границы snapshot.

Третий файл (граница snapshot) — исключение из правила выше: он применяет миграции
**закоммиченными** (другие соединения должны видеть схему) и проверяет гонку
конкурентно — через `dblink`, независимыми соединениями и транзакциями. Соединение
передаётся параметром `dblink_connstr`:

```bash
docker exec -i supabase-db psql -U postgres -d postgres -v ON_ERROR_STOP=1   -v dblink_connstr='host=/var/run/postgresql dbname=postgres user=postgres password=postgres'   -f infra/supabase/tests/2026-12-18-sync-profile-snapshot-boundary-regression.sql
```

Проверяет он ровно то, что ломалось: snapshot ждёт начатую ранее запись, запись ждёт
snapshot, разные владельцы не блокируют друг друга, граница покрывает только то, что
snapshot действительно несёт, tombstone в snapshot есть, а фильтр capabilities ничего
не теряет.

## Приложение — на этот стек

В `local.properties` (файл в `.gitignore`, значения не коммитятся):

```properties
supabase.url=http://<хост>:8000
supabase.anonKey=<ключ из .env стека>
```

Это пара **development**-проекта: её читает debug-сборка. У release-сборки своя
пара — `supabase.production.url` и `supabase.production.anonKey`, — и сборка, в
которой названа development-пара без production-пары, останавливается с сообщением,
что именно нужно назвать. Пара для production-проекта в этом документе не нужна:
живой стек — это development-проект, и подключить к нему release нельзя.

Ключ — из `.env` стека (`ANON_KEY`), **не** service-role: с anon-ключом
политики RLS отвечают так же, как на живом стеке, и проверка изоляции бакета
двумя пользователями получается настоящей.

## Проверка потоковой загрузки в бакет

Политики можно прочитать и проверить SQL-ом выше, но это проверка *правил*, а не
пути загрузки. «Архив доезжает в настоящий бакет и возвращается из него
байт-в-байт» — свойство кода (`SupabaseBackupBucket.upload`/`download`), и его
надо проверять живой пробой, а не чтением.

Проба — временный `jvmTest`-класс, который берёт реальный `SupabaseBackupBucket`,
создаёт пользователя через admin API, входит и гоняет upload → download → list →
попытку записи в чужой префикс. Три вещи, которые в ней легко сделать неправильно:

1. **Ключи передаются через окружение, а не `-D`.** `-D` на командной строке
   Gradle настраивает демон, а не форкнутый тестовый JVM; форк наследует
   переменные окружения, но не эти свойства. Проба читает
   `PROBE_SUPABASE_URL` / `PROBE_SUPABASE_ANON` / `PROBE_SUPABASE_SERVICE_ROLE`.
2. **Прогон — с `-Ptest.tags=all`** (иначе класс с тегом `slow` исключён) и с
   `--tests` на один класс, чтобы не гонять весь набор.
3. **Класс удаляется после прогона.** Он требует живого стека, поэтому в CI его
   не выполнить: оставить его в дереве — значит завести `slow`-тест, который
   `check-slow-tests-ran.py` требует, а CI выполнить не может.

Имена `PROBE_*` и класса ниже — это **пример**: класс пишется заново под задачу
(в репозитории его нет намеренно, см. пункт 3), а команда показывает форму
запуска. Имена переменных окружения самого стека (`$SUPABASE_PUBLIC_URL`,
`$ANON_KEY`, `$SERVICE_ROLE_KEY`) — из `.env` стека, а не из этого репозитория.

```bash
cd /tmp/supa-stack && set -a && . ./.env && set +a
cd <этот-репозиторий>
# TMPDIR — каталог прогона на этой машине; на своей подставьте свой.
PROBE_SUPABASE_URL="$SUPABASE_PUBLIC_URL" \
PROBE_SUPABASE_ANON="$ANON_KEY" \
PROBE_SUPABASE_SERVICE_ROLE="$SERVICE_ROLE_KEY" \
TMPDIR=<каталог-прогона> \
./gw :shared:jvmTest -Ptest.tags=all \
  --tests "com.singularity.todo.core.backup.<ВашProbe>Test"
```

Зелёный прогон: `tests="1" skipped="0" failures="0" errors="0"` в
`shared/build/test-results/jvmTest/TEST-...<ВашProbe>Test.xml`.

Мелкие грабли стека:

- Kong после жёсткой остановки (`Exited (137)`) поднимается с «nginx is already
  running»: внутри контейнера остаётся чужой pid. Лечится
  `docker compose up -d --force-recreate kong`.
- `storage` показывается `(unhealthy)` при живом и отвечающем API — это
  healthcheck-проба, а не отказ; проба на него не полагается.

## Остановка

```bash
docker compose down
```

Тома остаются: `-v` удаляет и данные, а база нужна следующему прогону.
