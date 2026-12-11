package com.singularity.todo.core.linkpreview

import io.ktor.client.HttpClient

/**
 * The client a link preview fetches through, bound separately from the shared one.
 *
 * It is a long-lived client with its own connection pool, and its engine DNS hook
 * re-checks every address at connect time (see the `jvmAndroidMain` implementation).
 * `PageFetcher` takes it through `LinkPreviewHttpClientQualifier`; the process-wide
 * client is untouched.
 */
internal expect fun createLinkPreviewHttpClient(): HttpClient
