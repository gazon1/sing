# План реализации: rich-text engine за одной границей (#3501, #3502, #3503, #3504)

> Дата: 2026-12-13. Эпик: #3500. Изменение OpenSpec:
> `openspec/changes/the-rich-text-engine-lives-behind-one-package/`
> (proposal / design / tasks / specs).
> Реализация уже лежит в `a0bfb6504bc`; этот документ — пошаговый план,
> по которому она делалась, и опора для повторной реализации и для ревью.
>
> **Amendment, 2026-12-13 (PR #3512).** Первая реализация положила кодек в
> `core/ui/rich`, и домен Notes стал импортировать **UI-пакет** ради
> сериализатора: библиотека из домена спрятана, но зависимость слоёв поехала.
> Кодек переехал в `core/richtext` (ниже UI), домен спрашивает конверсию там,
> а гейт получил третье правило — production-файл в `domain`/`data` не
> достигает `core/ui/rich` (ни импортом, ни полным именем). Четвёртое правило
> держит обратное: сам `core/richtext` не достигает `core/ui/rich` — «ниже UI»
> теперь проверяемое утверждение, а не проза. Список сканируемых корней теперь
> **выводится** из build-файлов и из чекаута, а не записан руками: выпавший
> корень и новый source set ломают гейт. Решения:
> `2026-12-13-the-rich-text-conversions-live-below-the-ui` и amendment к
> `2026-12-12-the-rich-text-engine-lives-behind-one-package`.

## 0. Контекст

Compose Rich Editor — это stateful-модель документа: изменяемое дерево абзацев,
история undo, сериализатор и набор `internal`-классов, которые нельзя обойти
снаружи. Три места использовали её напрямую — редактор заметки, превью заметки и
описание задачи — и у каждого была своя копия механики: создание состояния,
нормализованный baseline, наблюдение за изменениями и диспатч. Копии расходились:
одна диспатчила текст, другая — HTML; одна эхом возвращала внешнюю перезапись как
пользовательскую правку, другая — нет.

Задачи:

| Issue | Что делает | Зависит от |
|---|---|---|
| #3501 | Инкапсулировать движок за feature-facing API (сессия + поверхности + тулбар) | — |
| #3502 | Убрать знание о редакторе (HTML/Markdown, формат ссылок) из домена Notes | #3501 (кодек живёт в том же пакете) |
| #3503 | Закрепить правила сессии, кодека и ссылок тестами | #3501, #3502 |
| #3504 | Сделать границу исполняемым гейтом + починить документацию | #3501, #3502 |

## 1. Общий порядок работ

1. **#3501** — адаптер `core/ui/rich` и миграция трёх экранов на него.
2. **#3502** — кодек `RichTextCodec`, чистка домена Notes.
3. **#3503** — тесты, добивающие недостающее покрытие матрицы issue.
4. **#3504** — гейт границы, ADR, скилл.

Правило: тест пишется вместе с той строкой кода, которую он держит, а не «в конце».
Поэтому фактический порядок коммитов — вперемешку с пунктами 1–4:

```
1. feat(core/ui/rich): сессия, поверхности, тулбар, кодек   (#3501, #3502)
2. refactor(notes): редактор и превью поверх общей сессии     (#3501)
3. refactor(tasks): описание задачи поверх общей сессии       (#3501)
4. refactor(notes): домен спрашивает кодек, а не редактор      (#3502)
5. test: правила сессии, кодека и ссылок закреплены            (#3503)
6. test(gate): граница редактора — исполняемое правило        (#3504)
7. docs: ADR, амendment ADR, скилл                            (#3504)
```

Каждый коммит собирается и проходит гейты сам по себе.

---

## 2. #3501 — движок за одной feature-facing API

### 2.1 Цель

Фича держит **сессию**, а не состояние редактора. Механика (состояние, baseline,
наблюдение, диспатч, undo/redo, вставка ссылки) живёт один раз в
`core/ui/rich`; фича сохраняет своё: документ, сохранение, черновик, навигацию и
маршрутизацию URI.

### 2.2 Шаги

**Шаг 1. Сессия (`shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorSession.kt`)**

Переписать класс так, чтобы состояние редактора было недостижимо:

```kotlin
@Stable
class EditorSession private constructor(
    private val richTextState: RichTextState,
    private val onHtmlChange: (String) -> Unit,
) {
    val html: String                    // HTML, который редактор рисует
    val isEmpty: Boolean                // нет текста вообще
    val canUndo: Boolean
    val canRedo: Boolean
    fun replaceContent(html: String)   // внешняя перезапись: чистит историю, двигает baseline
    fun flush()                         // синхронный диспатч, если HTML != baseline
    fun select(range: TextRange)
    fun apply(action: EditorAction)
    fun undo()
    fun redo()
    fun insertLink(url: String, text: String)

    internal fun isActive(action: EditorAction): Boolean
    internal val isLink: Boolean
    internal val observation: EditorObservation

    internal companion object {
        fun over(initialHtml: String, onHtmlChange: (String) -> Unit): EditorSession
        fun over(state: RichTextState, onHtmlChange: (String) -> Unit): EditorSession  // тестовый шов
    }
}
```

Ключевые решения:

- конструктор **приватный**, состояние — **приватное свойство**: ни один член не
  отдаёт `RichTextState` наружу (`internal` в Kotlin — это весь модуль, «package
  private» не существует; KDoc не должен утверждать обратного);
- два именованных входа: `over(initialHtml, cb)` — рантайм-путь, который не называет
  вендора, и `over(state, cb)` — тестовый шов адаптера (тест держит документ и
  редактирует его как keystroke);
- `baseline` — HTML, на котором сессия стоит; `flush()` сравнивает с ним, поэтому
  первичная загрузка не эхом возвращается как правка;
- `replaceContent()` чистит историю: откат к тексту, которого никто не просил,
  положил бы перед пользователем документ, которого уже нет, и следующий keystroke
  его бы задиспатчил;
- наблюдение — по **состоянию** документа, а не по HTML:

```kotlin
internal data class EditorObservation(
    val document: AnnotatedString,
    val paragraphStyle: ParagraphStyle,
    val heading: HeadingStyle,
    val unorderedList: Boolean,
    val orderedList: Boolean,
    val link: Boolean,
    val html: String,
)
```

  HTML едет «вместе» как значение. Наблюдение — сигнал, HTML — значение.
  Поток только по HTML спит через каждую клавишу (сериализатор читает модель
  «на месте»), поток только по тексту теряет выравнивание, список и заголовок.

**Шаг 2. Фабрика сессии (`rememberRichTextSession`)**

```kotlin
@Composable
fun rememberRichTextSession(
    key: String,
    initialHtml: String,
    onHtmlChange: (String) -> Unit,
): EditorSession
```

- `remember(key)` — другой документ = новое состояние и новая история;
- колбэк читается через `rememberUpdatedState` — новая лямбда не пересоздаёт
  сессию, селекция и история остаются;
- `LaunchedEffect(key, session) { snapshotFlow { session.observation }.distinctUntilChanged().collect { session.flush() } }`;
- **нет** `drop(1)`: правка, случившаяся до первого emission, — настоящая правка;
  её отбрасывание вместе с фантомом загрузки — регресс. Отсекает фантом сам
  `flush()` через baseline.

**Шаг 3. Поверхности (`shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/RichTextSurfaces.kt`)**

```kotlin
@Composable fun RichTextEditor(session: EditorSession, modifier: Modifier = Modifier,
    readOnly: Boolean = false, placeholder: @Composable () -> Unit = {},
    containerColor: Color = Color.Unspecified)

@Composable fun RichTextEditorField(session: EditorSession, modifier: Modifier = Modifier,
    textStyle: TextStyle? = null, cursorBrush: Brush? = null,
    placeholder: @Composable () -> Unit = {})

@Composable fun RichTextContent(html: String, modifier: Modifier = Modifier, style: TextStyle? = null)
```

- редактируемая поверхность с контейнером, редактируемая без контейнера
  (для описания задачи, в своём `TextStyle`) и read-only поверхность, которая
  принимает **HTML** документа;
- `internal fun RichTextEditorSurface(state: RichTextState, ...)` — единственное
  место, где состояние передаётся виджету; оно `internal`, и тот, кто до него
  дотянется, обязан построить `RichTextState`, то есть назвать вендора — а это
  запрещено гейтом (#3504);
- placeholder остаётся у вызывающего: слова в нём — слова фичи.

**Шаг 4. Тулбар (`shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorToolbar.kt`)**

- было `EditorToolbar(richTextState = ...)` → стало `EditorToolbar(session = ...)`;
- `onAiClick` из общего тулбара убрать: AI — поведение Notes. Вместо него слот
  `trailingAction: (@Composable () -> Unit)? = null`, которыйNotes наполняет сам;
- `enabled: Boolean = true` — закрывающийся редактор не должен менять содержимое;
- кнопки активности спрашивают `session.isActive(action)`.

**Шаг 5. `EditorAction` — списки вычисляются, а не хранятся**

`EditorAction.Companion` держал списки кнопок как **stored properties**, и при
первом касании процесса к `H1.INSTANCE` инициализатор companion'а читал поле
до присваивания — список содержал `null` вместо действия, и тулбар падал.
Списки переводятся на вычисляемые (`get()` / `by lazy`-подобная схема), а
`Target` говорит, куда попадает эффект действия.

**Шаг 6. Миграция Notes (`shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/`)**

- `EditorSession.kt` (`rememberEditorSession`): своя механика удаляется, остаётся
  только сверка заметки с внешней перезаписью:

  ```kotlin
  val session = rememberRichTextSession(key = state.id, initialHtml = state.bodySource.text) { html ->
      onBodyChangeState.value(html)
  }
  LaunchedEffect(state.id, state.bodySource.revision) {
      if (state.bodySource.revision == 0L) return@LaunchedEffect
      session.replaceContent(state.bodySource.text)
  }
  ```

- `presentation/screen/NoteEditorScreen.kt`: `RichTextEditor`/`RichTextEditorDefaults`
  → `RichTextEditor(session = session, ...)`;
- `presentation/screen/NotePreviewScreen.kt`: `RichTextState()` + `RichText` →
  `RichTextContent(html = bodyHtml)`.

**Шаг 7. Миграция Tasks (`shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/components/detail/TaskDescriptionField.kt`)**

- удалить приватный `rememberTaskDescriptionSession` (он дублировал рецепт Notes);
- `rememberRichTextSession(key = taskId, initialHtml = source.html)`;
- `RichTextEditorField(session = session, ...)` вместо `BasicRichTextEditor`;
- сохранить без изменений: `flush` (синхронный диспатч перед сохранением),
  `flushOnDispose`, статический источник (legacy plain text экранируется),
  режим «текст до тапа», `onSearchInternalLinks` (поиск остаётся вызывающего),
  маршрутизацию URI через `rememberAppUriHandler`.

### 2.3 Тесты (#3501)

| Файл | Что держит |
|---|---|
| `shared/src/commonTest/.../core/ui/rich/EditorSessionTest.kt` | identity сессии, baseline, `replaceContent` (чистит историю), `flush()` ровно один раз, `canUndo`/`canRedo` по переходам, замена колбэка не пересоздаёт документ |
| `shared/src/commonTest/.../core/ui/rich/EditorSessionLinkTest.kt` | вставка ссылки на выделение и на схлопнутый каретка (в т. ч. пустой документ), обновление существующей ссылки без потери текста, снятие форматирования ссылки |
| `shared/src/jvmTest/.../core/ui/rich/EditorObservationTest.kt` | keystroke, span-style, список, выравнивание, заголовок и ссылка каждая будят наблюдение и диспатчат один раз |
| `shared/src/jvmTest/.../core/ui/rich/EditorActionsInitializationTest.kt` | порядок инициализации списков действий (свой class loader) |
| `desktopApp/src/jvmTest/.../core/ui/rich/RichTextSessionUiTest.kt` | поверхности рисуют документ, read-only открывает ссылку через URI-обработчик вызывающего |
| `desktopApp/src/jvmTest/.../core/ui/rich/RichTextContentLinkTapTest.kt` | тап по ссылке в read-only поверхности уходит в URI вызывающего |
| `shared/src/commonTest/.../feature/notes/NoteEditorClosingInputTest.kt`, `NoteEditorClosingProposalTest.kt`, `NoteEditorPickerRestorationUiTest.kt` | правки под новый API; порядок close/write заметки не изменился |
| `desktopApp/src/jvmTest/.../feature/tasks/.../RichTextLinkTapTest.kt`, `TaskDescriptionFieldRestoreTest.kt` | ссылка и восстановление описания задачи не изменились |

### 2.4 Гейты

```bash
./gw :shared:jvmTest --tests '*EditorSession*' --tests '*RichText*'
./gw :desktopApp:test --tests '*RichTextSessionUiTest*' --tests '*RichTextContentLinkTapTest*'
./gw :shared:compileAndroidMain
```

---

## 3. #3502 — знание о редакторе уходит из домена Notes

### 3.1 Цель

Домен Notes работает со строками HTML/Markdown и с app-owned типами ссылок; имя
`com.mohamedrejeb.richeditor.*` в `feature.notes.domain` больше не встречается.
Персистентные форматы не меняются: каноническое тело заметки — HTML, Markdown —
проекция.

### 3.2 Шаги

**Шаг 1. Кодек (`shared/src/commonMain/kotlin/com/singularity/todo/core/richtext/RichTextCodec.kt`)**

```kotlin
object RichTextCodec {
    fun markdownToHtml(markdown: String): String
    fun htmlToMarkdown(html: String): String
}
```

- единственное место, где конверсия называет сериализатор редактора;
- пакет **не** `core/ui`: конверсия — не забота экрана, и домен не должен
  импортировать UI-пакет ради сериализатора (см. amendment ниже);
- интерфейса перед объектом нет: реализация одна, порт с одной реализацией —
  лишняя абстракция; границу держит пакет, и её держит гейт (#3504);
- plain-text проекция **вне** кодека: это сознательно lossy-проекция, считается
  строковой работой без редактора (список строк не платит за сериализатор).

**Шаг 2. Домен Notes**

- удалить `shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/domain/model/NoteBodyMarkdown.kt`;
- `domain/model/NoteBody.kt`: `fromMarkdown`/`toMarkdown` делегируют в
  `RichTextCodec`; тип остаётся value-типом и не знает вендора;
- `domain/NoteContentMapper.kt`: конверсия — через кодек; фасад остаётся, если он
  ещё полезен для вызывающих (AI tools, seed writer, rewrite watcher);
- `domain/logic/OutgoingLinksExtractor.kt`: парсинг HTML, который пишет редактор,
  регуляркой по якорям (тот же текущий формат, без нового HTML-фреймворка);
  дедупликация и валидация — по существующим правилам `InternalLinks`.

**Шаг 3. Инвентаризация вызывающих**

Проверить и мигрировать все production-вызовы `NoteContentMapper`,
`NoteBody.fromMarkdown`, `NoteBody.toMarkdown`, `extractOutgoingLinks`
(AI tools, seed writer, rewrite watcher, путь записи заметки). AI tools и seed
не должны зависеть от экранов и ViewModel.

### 3.3 Тесты (#3502)

| Файл | Что держит |
|---|---|
| `shared/src/commonTest/.../core/richtext/RichTextCodecTest.kt` | round trip HTML → Markdown → HTML для заголовков, списков, инлайн-форматирования, ссылок; сущности; пустой вход; кривой HTML на пути в Markdown |
| `shared/src/commonTest/.../feature/notes/domain/logic/OutgoingLinksExtractorTest.kt` | порядок, дедупликация, `note://`/`task://`, неподдерживаемые схемы, варианты кавычек в атрибутах, битый HTML |
| `shared/src/commonTest/.../feature/notes/domain/model/NoteBodyTest.kt` | `NoteBody` больше не зависит от типа редактора и конвертирует через кодек |

### 3.4 Гейты

```bash
./gw :shared:jvmTest --tests '*RichTextCodec*' --tests '*OutgoingLinks*' --tests '*NoteBody*'
```

---

## 4. #3503 — правила закреплены тестами

### 4.1 Цель

Не дублировать существующие тесты (`EditorSessionLinkTest`,
`NoteEditorClosingInputTest`, `NoteEditorClosingProposalTest`,
`NoteEditorPickerRestorationUiTest`, `RichTextLinkTapTest`), а закрыть только
пробелы матрицы issue #3503 **на новой общей границе**.

### 4.2 Матрица → тесты

| Требование issue | Тест |
|---|---|
| Начальный HTML грузится и не даёт фантомной правки | `EditorSessionTest` — «load is not an edit» |
| Правка до первого emission наблюдателя всё равно диспатчится | `EditorSessionTest` — «an edit before the first emission is dispatched» |
| Форматирование без изменения текста диспатчится | `EditorObservationTest` — alignment/heading/list |
| Внешняя перезапись двигает baseline и не эхо | `EditorSessionTest` — «replacement moves the baseline» |
| Правка после перезаписи диспатчит новое, а не устаревшее | `EditorSessionTest` — «an edit after a replacement dispatches the new document» |
| Новый ключ документа = новое состояние и новая история | `EditorSessionTest` — «a new key is a new document» |
| `flush()` перед сохранением диспатчит последний ввод ровно один раз | `EditorSessionTest` — «flush dispatches once» |
| Смена колбэка не пересоздаёт документ | `EditorSessionTest` — «a new callback keeps the document, the history and the selection» |
| Ссылка: выделение и схлопнутый каретка | `EditorSessionLinkTest` |
| Обновление/снятие ссылки сохраняет видимый текст | `EditorSessionLinkTest` |
| Undo/redo доступны по истории | `EditorSessionTest` — переходы `canUndo`/`canRedo` |
| Read-only открывает ссылку через URI вызывающего | `desktopApp .../RichTextContentLinkTapTest.kt`, `RichTextSessionUiTest` |
| IME/буфер обмена | **не покрывается Desktop-харнессом** — фиксируется как открытый пробел в ADR и в скилле; session-уровневый аналог («блок текста пришёл целиком») покрыт в `EditorSessionTest` |
| Правки Notes / flush и discard Tasks остались разными | существующие `NoteEditorClosing*`, `TaskDescriptionFieldRestoreTest` |

### 4.3 Правила размещения

- чистая логика сессии и кодека — в `commonTest` (`shared/src/commonTest/.../core/ui/rich/`);
- Compose-UI — в Desktop-харнессе (`desktopApp/src/jvmTest/...`);
- Android-устройство — только для того, чего Desktop не доказать (IME/фокус/
  селекция, платформенный URI); новый фреймворк скриншот-тестов не создаётся;
- тест проверяет **переданное наружу значение** (HTML в колбэке), а не «текст виден
  в виджете».

### 4.4 Гейты

```bash
./gw :shared:jvmTest --tests '*RichText*' --tests '*EditorSession*' \
    --tests '*OutgoingLinks*' --tests '*NoteBody*'
./gw :desktopApp:test --tests '*RichTextSessionUiTest*' --tests '*RichTextContentLinkTapTest*'
```

---

## 5. #3504 — граница становится исполняемым правилом

### 5.1 Цель

Правило, которое можно нарушить и не заметить, — это не правило. Гейт читает все
production-наборы исходников, способные назвать библиотеку, и падает на любом
файле вне `com.singularity.todo.core.ui.rich`, который её называет.

### 5.2 Шаги

**Шаг 1. Синтаксическое дерево, а не текст**

`shared/src/jvmTest/kotlin/com/singularity/todo/arch/KotlinReferences.kt` — читает
из файла **дерево разбора компилятора** (`KotlinPsi`, уже подключён к
`jvmTest`-classpath): импорты, полностью квалифицированные имена и
идентификаторы. Причина: регуляркой `//` внутри URL съедал остаток строки, и имя
на следующей строке не находилось; вложенная строка внутри шаблона закрывалась в
«код» вместо шаблона — и полностью квалифицированное использование проходило мимо
гейта. Свой лексер здесь не нужен: парсер компилятора отвечает на тот же вопрос
точно — строка есть строка, комментарий есть комментарий, а имя, разбитое
переносом строки или записанное в backticks, остаётся именем.

**Шаг 2. Гейт**

`shared/src/jvmTest/kotlin/com/singularity/todo/arch/RichTextVendorBoundaryTest.kt`
(`@Tag("fast")` — правило должно исполняться на пути PR, а не только ночью):

- сканируемые корни задаются **один раз** в `shared/build.gradle.kts`
  (`archScannedRoots`) и используются дважды: как корни, которые читает гейт, и
  как **inputs** задачи `archTest` — корень, который не input, оставляет гейт
  `UP-TO-DATE`, а неисполненный гейт отвечает вчерашним зелёным;
- файл определяется по **объявленному** пакету, а не по пути на диске;
- полностью квалифицированное имя сопоставляется по сегментам (Kotlin разрешает
  разрыв строки внутри qualified name);
- два правила: (1) вне адаптера нельзя называть библиотеку, (2) вне адаптера нельзя
  назвать `RichTextState` (тест читает скомпилированную сессию и проверяет, что
  ни один член не отдаёт состояние);
- **положительный контроль** — те же извлечение и предикат на настоящих файлах:
  фикстуры `shared/src/jvmTest/fixtures/arch/rich-text/` сканируются тем же scope и
  судятся тем же предикатом, что и production-дерево; контроль, который зовёт
  предикат с выдуманным именем пакета, доказывает только предикат, но не то, что
  скан находит нарушителя;
- **антивакуумная проверка**: каждый сканируемый корень обязан дать хотя бы один
  файл — иначе гейт зелёный на пустом дереве.

**Шаг 3. Сборка**

- `shared/build.gradle.kts`: `archScannedRoots` (androidMain, jvmMain,
  jvmAndroidMain + `desktopApp/src/main/kotlin`), `archCommonMainRoot`, inputs
  задачи `archTest`, system properties `platformProductionRoots` и
  `jvmTestFixtures.root`;
- `desktopApp/build.gradle.kts`: зависимость редактора переезжает из
  `implementation` в `testImplementation` — production-исходники `:desktopApp` не
  называют библиотеку, но сканируются все равно.

**Шаг 4. Документация**

- `docs/decisions/2026-12-12-the-rich-text-engine-lives-behind-one-package.md` —
  граница, пакет (не модуль: библиотека и так `implementation` в `:shared`,
  модуль понадобится, когда появится третья платформа), риск отката;
- `docs/decisions/2026-12-12-the-editor-actions-are-computed-not-stored.md` —
  списки действий вычисляются, а не хранятся;
- amendment `docs/decisions/2026-10-02-note-body-canonical-html.md` — allowlisted
  импорт вендора больше не существует; выжившее правило: домен Notes не знает
  библиотеку редактора;
- `docs/decisions/2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md`
  — согласовать: общая граница rich-text — отдельный вопрос, Project Editor не
  становится потребителем rich-text;
- `.agents/skills/singularity-todo-rich-editor/SKILL.md` — переписан под реальный
  код: общий пакет, общий API, четыре правила сессии, разделение «что владеет
  адаптер» / «что владеет фича»; удалённый механизм `insertedLinks`/`recordLink`
  убран, поправлены пути пакетов и арность колбэка.

### 5.3 Тесты (#3504)

| Файл | Что держит |
|---|---|
| `shared/src/jvmTest/.../arch/RichTextVendorBoundaryTest.kt` | правило границы, положительный контроль, антивакуумная проверка корней, «у сессии нет члена, отдающего состояние» |
| `shared/src/jvmTest/.../arch/KotlinReferences.kt` | имена файла читаются из дерева разбора: импорты, квалифицированные имена, идентификаторы |
| `shared/src/jvmTest/fixtures/arch/rich-text/*.kt` | фикстуры: импорт внутри адаптера, импорт снаружи, использование состояния снаружи, квалифицированное имя в одну строку и через перенос строки, за вложенной строкой, за вложенной raw-строкой, за блочным комментарием в шаблоне, в шаблоне |
| `scripts/tests/test_adr_corpus.py` | корпус решений: новые ADR и amendment |
| `scripts/tests/test_check_documentation.py` | документационный гейт (скилл) |

### 5.4 Гейты

```bash
./gw :shared:archTest --tests '*RichTextVendorBoundaryTest*'
python3 -m unittest scripts.tests.test_adr_corpus
python3 -m unittest scripts.tests.test_check_documentation
```

---

## 6. Сводная карта файлов

### Созданы

```
shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorSession.kt      (переписан)
shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/RichTextSurfaces.kt  (новый)
shared/src/commonMain/kotlin/com/singularity/todo/core/richtext/RichTextCodec.kt    (новый)
shared/src/commonTest/kotlin/com/singularity/todo/core/ui/rich/EditorSessionTest.kt
shared/src/commonTest/kotlin/com/singularity/todo/core/ui/rich/EditorSessionLinkTest.kt (перенесён)
shared/src/commonTest/kotlin/com/singularity/todo/core/richtext/RichTextCodecTest.kt
shared/src/jvmTest/kotlin/com/singularity/todo/core/ui/rich/EditorObservationTest.kt
shared/src/jvmTest/kotlin/com/singularity/todo/core/ui/rich/EditorActionsInitializationTest.kt
shared/src/jvmTest/kotlin/com/singularity/todo/arch/KotlinReferences.kt
shared/src/jvmTest/kotlin/com/singularity/todo/arch/RichTextVendorBoundaryTest.kt
shared/src/jvmTest/fixtures/arch/rich-text/*.kt
desktopApp/src/jvmTest/kotlin/com/singularity/todo/core/ui/rich/RichTextSessionUiTest.kt
desktopApp/src/jvmTest/kotlin/com/singularity/todo/core/ui/rich/RichTextContentLinkTapTest.kt
docs/decisions/2026-12-12-the-rich-text-engine-lives-behind-one-package.md
docs/decisions/2026-12-12-the-editor-actions-are-computed-not-stored.md
```

### Изменены

```
shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorAction.kt
shared/src/commonMain/kotlin/com/singularity/todo/core/ui/rich/EditorToolbar.kt
shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/EditorSession.kt
shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/domain/NoteContentMapper.kt
shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/domain/model/NoteBody.kt
shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/domain/logic/OutgoingLinksExtractor.kt
shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/presentation/screen/NoteEditorScreen.kt
shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/presentation/screen/NotePreviewScreen.kt
shared/src/commonMain/kotlin/com/singularity/todo/feature/tasks/presentation/components/detail/TaskDescriptionField.kt
shared/build.gradle.kts
desktopApp/build.gradle.kts
.agents/skills/singularity-todo-rich-editor/SKILL.md
docs/decisions/2026-10-02-note-body-canonical-html.md                      (amendment)
docs/decisions/2026-12-05-the-task-editor-boundary-is-not-reusable-by-project-editor.md
```

### Удалены

```
shared/src/commonMain/kotlin/com/singularity/todo/feature/notes/domain/model/NoteBodyMarkdown.kt
```

## 7. Общие команды верификации (конец серии)

```bash
./gw :shared:archTest --tests '*RichTextVendorBoundaryTest*'
./gw :shared:jvmTest --tests '*RichText*' --tests '*EditorSession*' \
    --tests '*OutgoingLinks*' --tests '*NoteBody*'
./gw :desktopApp:test --tests '*RichTextSessionUiTest*' --tests '*RichTextContentLinkTapTest*'
./gw :shared:compileAndroidMain
python3 -m unittest scripts.tests.test_adr_corpus
timeout 300 npx --yes @fission-ai/openspec@1.14.0 validate --all --json --strict
easement check
```

## 8. Что осталось открытым

- **IME и буфер обмена.** Desktop-харнесс печатает в собственный текст-фильтр
  редактора; платформенная композиция и платформенная вставка не проверяются.
  Нужно device-тестирование, и оно записано открытым пунктом в ADR, в скилле и в
  `tasks.md` — Desktop-прогон нельзя докладывать как IME-покрытие.
- **Модуль вместо пакета.** Библиотека остаётся `implementation` в `:shared`;
  модуль имеет смысл, когда редактор понадобится третьей платформе.
- **Универсальный формат документа.** HTML — формат обмена на границе редактора,
  Markdown — проекция, plain text — намеренно lossy-проекция. `ContentCodec`,
  `DocumentFormat` и файловый документ — абстракции, которых эта правка не
  зарабатывает.
