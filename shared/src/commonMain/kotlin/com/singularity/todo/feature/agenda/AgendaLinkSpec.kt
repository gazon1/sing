package com.singularity.todo.feature.agenda

/**
 * Шаблон и разбор ссылки на сохранённое представление agenda —
 * единственный источник правды о формате.
 *
 * Ссылка приходит из уведомления о напоминании (см.
 * [com.singularity.todo.core.notifications.AndroidNotifier]) и открывает
 * редактор представления.
 */
object AgendaLinkSpec {
    /** Схема всех ссылок приложения. */
    const val SCHEME = "singularity"

    /** Authority ссылки на сохранённое представление. */
    const val HOST = "view"

    /** URI-шаблон: единственный path-сегмент — идентификатор представления. */
    const val URI = "$SCHEME://$HOST/{viewId}"

    /** Начало ссылки — маркер, по которому она ищется в свободном тексте. */
    const val MARKER = "$SCHEME://$HOST/"

    /**
     * Ссылка на сохранённое представление.
     *
     * @param viewId идентификатор представления.
     */
    fun uri(viewId: SavedAgendaViewId): String = "$MARKER${viewId.raw}"
}
