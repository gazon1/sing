package com.singularity.todo.core.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.singularity.todo.core.sync.DocType
import com.singularity.todo.core.sync.PendingSyncDocumentKey
import com.singularity.todo.core.sync.PendingSyncSnapshot
import com.singularity.todo.core.sync.SyncRepository
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import singularity_todo.shared.generated.resources.Res
import singularity_todo.shared.generated.resources.pending_sync_marker

internal val LocalPendingSyncDocuments = compositionLocalOf<Set<PendingSyncDocumentKey>> { emptySet() }

@Composable
internal fun PendingSyncProvider(content: @Composable () -> Unit) {
    val repository: SyncRepository = koinInject()
    val pending by remember(repository) { repository.pendingSync }.collectAsState(PendingSyncSnapshot())
    CompositionLocalProvider(LocalPendingSyncDocuments provides pending.documents, content = content)
}

@Composable
internal fun PendingSyncMarker(
    type: DocType,
    id: String,
    modifier: Modifier = Modifier,
) {
    if (PendingSyncDocumentKey(type.key, id) in LocalPendingSyncDocuments.current) {
        Icon(
            imageVector = Icons.Default.CloudUpload,
            contentDescription = stringResource(Res.string.pending_sync_marker),
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = modifier.size(16.dp),
        )
    }
}
