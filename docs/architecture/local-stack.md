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

`infra/supabase/sync_field_allowlist_seed.sql` — описание, а не миграция: он
перечисляет имена полей, которые сервер принимает в патче, и лежит вне
`infra/supabase/migrations/` именно потому, что это описание, а не изменение
живой таблицы. Живую таблицу наполняет `2026-10-07-sync_schema.sql`.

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
