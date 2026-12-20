---
title: "Kotlin 2.5 upgrade: 2.4.10 → 2.5.0, AGP 9.4.1, Gradle 9.8.1"
date: 2026-12-17
status: accepted
tags: [kotlin, build, agp, gradle, detekt, ksp, koin]
---

## Context

Пины были: Kotlin `2.4.10`, AGP `9.5.3`, Gradle `9.9.4`, KSP `2.3.14`,
detekt `2.0.0-alpha.6`, koin-compiler-plugin `1.2.4`.

Они стояли ВНЕ опубликованного диапазона: строка Kotlin `2.4.0`–`2.4.10` в
[KMP compatibility guide](https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html)
даёт Gradle `7.6.3`–`9.5.0` и AGP `8.5.2`–`9.1.0`. Это было принятое
состояние (`2026-12-17-the-build-is-the-toolchain-check.md`).

Текущий stable Kotlin — `2.5.0`; его строка: Gradle `8.14`–`9.8.1`, AGP
`8.8.2`–`9.4.1`. То есть набор, который компилируется И лежит в published
диапазоне, существует — и он требует ОТКАТА AGP и Gradle по номерам:
AGP `9.5.3` → `9.4.1`, Gradle `9.9.4` → `9.8.1`.

## Idea

- **A. Оставить всё как есть.** Пины вне диапазона, но компилируются —
  принято предыдущим ADR.
- **B. Kotlin 2.5.0 + published-строка.** Kotlin `2.5.0`, AGP `9.4.1`,
  Gradle `9.8.1`. Первая строка таблицы, целиком внутри диапазона.
- **C. Kotlin 2.5.0 + свежий AGP 9.5.3 / Gradle 9.9.4.** Номера только
  растут, но комбинация снова вне диапазона — то же состояние, что A, с
  новым Kotlin.

## Decision

**Вариант B: Kotlin `2.5.0`, AGP `9.4.1`, Gradle `9.8.1`.** Пины впервые за
историю репозитория лежат внутри опубликованной строки совместимости.

Следствия, которые пришлось принять вместе с ними:

- **detekt `2.0.0-alpha.8`.** detekt отказывается работать на Kotlin, с
  которым он не скомпилирован. `alpha.6` собран под Kotlin `2.4.10`, и
  сборка на `2.5.0` падала. `alpha.8` собран под Kotlin `2.5.0` (проверено
  по POM `dev.detekt:detekt-cli:2.0.0-alpha.8`: `kotlin-stdlib` и
  `kotlin-analysis-api-*` — `2.5.0`).
- **`build.gradle.kts`: `DetektTaskNaming.MIRRORED_DETEKT_VERSION` →
  `2.0.0-alpha.8`.** Это пин самого адаптера имён detekt-задач; имена задач
  в `alpha.8` не изменились — типизированные задачи
  (`detektMainAndroid`, `detektMainJvm`, …) отработали.
- **`scripts/build-version-catalog-gate.py`: в таблицу
  `DETEKT_KOTLIN_COMPATIBILITY` добавлена пара `2.0.0-alpha.8` → `2.5.0`.**
- **KSP `2.3.16`.** Требует KGP ≥ `2.2.10`; собран под Kotlin `2.3.20`,
  работает с `2.5.0`.
- **koin-compiler-plugin `1.3.0-Beta1`.** На `1.2.4` плагин печатал
  «Kotlin 2.5.0 is newer than the newest verified version (2.4.20)», а
  потом падал: 47 × `KOIN-D003 Missing definition` в
  `:androidApp:compileDebugKotlin` — кросс-модульная валидация графа не
  видела определения из `:shared`. В `1.3.0-Beta1` список проверенных версий
  содержит `2.5.0`, и ошибки исчезли.
- **`.github/dependabot.yml`**: игнор Kotlin `>= 2.5.1` (detekt `alpha.8`
  откажется работать на более новом Kotlin).

### detekt `alpha.6` → `alpha.8`: конфигурация и проводка

`alpha.8` — не только другой бинарник: изменились и правила, и способ, которым
плагин отдаёт анализу classpath.

1. **Новый ruleset `standard-library`.** «Стандартная библиотека уже умеет»
   правила (`ArrayPrimitive`, `ForEachOnRange`, `UseAnyOrNoneInsteadOfFind`,
   `UseIsNullOrEmpty`, `CharArrayToStringCall`, `UseEmptyCounterpart`)
   переехали из `performance` / `style` в отдельный ruleset. Переезд не
   удаление: вердикт репозитория сохранён — те правила, что были включены,
   объявлены под новым именем в `config/detekt/detekt.yml` и в
   `config/detekt/detekt-minimal.yml` (второй конфиг — для модулей без
   `:detekt-rules`).
2. **Восемь правил `alpha.8` включил по умолчанию** (в `alpha.6` они были
   выключены): `StringShouldBeRawString`, `CharArrayToStringCall`,
   `UseEmptyCounterpart`, `ExplicitCollectionElementAccessMethod`,
   `RedundantConstructorKeyword`, `UnnecessaryBracesAroundTrailingLambda`,
   `ErrorUsageWithThrowable`, `ObjectExtendsThrowable`, `MissingSuperCall`.
   Апгрейд линтера не меняет вердикт репозитория, поэтому все они объявлены
   выключенными — с причиной в комментарии. `StringShouldBeRawString`
   выключен не только по стилю: он считал 281 сайт репозитория, и переписывание
   строк в raw — отдельная работа, а не следствие апгрейда toolchain.
3. **Новое правило `potential-bugs>ElseCaseInsteadOfExhaustiveWhen`** пришло с
   `alpha.8` включённым. Оно сработало в `:import-cli` — и там, где `when`
   по sealed-иерархии действительно можно исчерпать, `else` убран, а ветви
   перечислены явно (`import-cli/.../importer/LegacyText.kt`).
4. **`build.gradle.kts`: `task.classpath` → `task.libraries`.** В `alpha.8`
   плагин кладёт analysis classpath в `libraries`, а `classpath` оставляет
   пустым; у задачи create-baseline classpath остался в `classpath`. Старый
   дискриминатор читал classpath у всех задач и получал «ни одна задача не
   анализирует с разрешением типов» — то есть роутинг типизированных
   baseline-ов переставал работать. Исправлено: у задач анализа читается
   `libraries`, у create-baseline — `classpath`.
5. **Типизированные baseline-ы перегенерированы.** `alpha.8` изменил формат
   ID baseline-а: у `UnusedPrivateProperty` в ID больше нет имени свойства
   (`Class$private val x: T` → `Class$val`), поэтому несколько свойств одного
   класса дают одну запись. `baseline-shared-typed.xml` сжался с 1039 до 1033
   записей, `baseline-detekt-rules-typed.xml` — с 19 до 18. Покрытие не
   потеряно (одна запись покрывает все находки класса), но ID больше не
   различает свойства — это ослабление базовлайна, пришедшее сверху.

## Rationale

Номера AGP и Gradle уменьшились — и это осознанно. Строка Kotlin `2.5.0` в
published-таблице ограничивает AGP сверху `9.4.1` и Gradle сверху `9.8.1`.
Оставить `9.5.3`/`9.9.4` — значит снова выйти за диапазон (вариант C) и
заодно получить требование AGP «Gradle ≥ 9.6.0», из-за которого `9.9.4`
и был выбран изначально.

Три ограничения, которые сработали при апгрейде, не субъективные:

1. detekt `alpha.6` → падение на несовпадении Kotlin (проверено сборкой).
2. koin-compiler-plugin `1.2.4` → 47 ошибок `KOIN-D003` (проверено сборкой).
3. KSP `2.3.14` → оставлен на `2.3.16` как последний релиз с явным
   требованием KGP ≥ `2.2.10`.

## Consequences

- Пины впервые внутри published-диапазона: Kotlin `2.5.0` / AGP `9.4.1` /
  Gradle `9.8.1`.
- Потеряны фиксы AGP `9.5.x` (в т.ч. `9.5.3`) и Gradle `9.9.x`. Они вернутся
  вместе с новой строкой Kotlin.
- **koin-compiler-plugin теперь beta.** Это единственный beta-пин в наборе;
  koin runtime остался `4.2.2`.
- Компилятор Kotlin `2.5.0` больше не принимает флаг
  `-Xbinary=allow-kotlin-metadata-version-mismatch=true` (предупреждение,
  не ошибка).
- Сборка проверена на этом наборе: `:androidApp:assembleDebug` — BUILD
  SUCCESSFUL; `:mvi:jvmTest`, `:mvi:checkKotlinAbi`, `:mvi-consumer:jvmTest`,
  `detektTypedCoverage` — зелёные.
- **Известный дефект detekt (не наша регрессия).** Типизированный анализ
  `:shared` в `alpha.8` (как и в `alpha.6`) сообщает «325 compiler errors
  found during analysis» — это upstream-баги detekt
  [#9602](https://github.com/detekt/detekt/issues/9602) (expect/actual в одном
  модуле) и
  [#7531](https://github.com/detekt/detekt/issues/7531)
  (`kotlinx.serialization`, `serializer()`); фикс
  [PR #9948](https://github.com/detekt/detekt/pull/9948) в `alpha.8` не
  вошёл. Точность типизированного анализа после апгрейда не стала хуже —
  она была и осталась ограниченной этим дефектом.
- **`@OptIn(CoreEnvironmentDeprecation::class)`** в
  `shared/src/jvmTest/.../arch/KotlinPsi.kt` — Kotlin 2.5.0 пометил
  `KotlinCoreEnvironment` как устаревший.
- **`mvi/api/android/mvi.api`** — новый ABI-дамп модуля `mvi` для Android
  (Kotlin 2.5.0 пишет его иначе, чем 2.4.10).
- **KGP 2.5.0 предупреждает** «Default Kotlin Hierarchy Template Not Applied
  Correctly» в `:shared`. Шаблон иерархии не отключался: это часть
  KMP-конфигурации, а не дефект сборки.

## Links

- Файлы: `gradle/libs.versions.toml`, `gradle/wrapper/gradle-wrapper.properties`,
  `build.gradle.kts`, `scripts/build-version-catalog-gate.py`,
  `.github/dependabot.yml`
- ADR: `2026-12-17-the-build-is-the-toolchain-check.md`,
  `2026-10-08-kotlin-2-4-upgrade.md`, `2026-11-10-the-catalog-owns-the-version.md`
- Upstream:
  <https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html>,
  <https://github.com/detekt/detekt/releases/tag/v2.0.0-alpha.8>
