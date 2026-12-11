package com.singularity.todo.feature.ai.chat

import androidx.compose.material3.Badge
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.feature.ai.chat.persistence.ChatConversationRepository
import org.koin.compose.koinInject

/**
 * The badge that says how many replies are waiting to be read.
 *
 * ## What it counts
 *
 * Replies the reader has not seen: the answers that landed while they were somewhere
 * else. The count is asked of the transcript — the rows carry the marker, and the rows
 * are the transcript — so nobody has to count the replies as they arrive, and the badge
 * is right after a restart exactly as it is while the app is running.
 *
 * ## Where it belongs
 *
 * On the entry that opens the chat, and nowhere else. A badge *inside* the chat screen
 * would always read zero: being on the screen is what marks the replies as seen, so the
 * screen and the badge cannot both be telling the truth at the same time. The badge is
 * for the reader who is somewhere else, and the place they are somewhere else is the
 * menu.
 *
 * Nothing is drawn when there is nothing to read: a badge with a zero on it is a thing
 * that has to be looked at and understood, and it carries no information.
 */
@Composable
fun ChatUnreadBadge(modifier: Modifier = Modifier) {
    val repository: ChatConversationRepository = koinInject()
    val unread by repository.observeUnreadCount().collectAsStateWithLifecycle(initialValue = 0)
    ChatUnreadBadge(unread = unread, modifier = modifier)
}

/**
 * The badge for a number of unread replies.
 *
 * The count comes in as a number rather than as a flow, so the badge can be mounted on
 * its own: the badge is a drawing, and what it draws is decided by the transcript.
 */
@Composable
fun ChatUnreadBadge(
    unread: Int,
    modifier: Modifier = Modifier,
) {
    if (unread <= 0) return
    Badge(modifier = modifier.testTag(TestTags.CHAT_UNREAD_BADGE)) {
        Text(text = unread.badgeText())
    }
}

/**
 * The number the badge shows.
 *
 * Past a hundred the exact number stops being readable in a badge this small, and the
 * badge is a sign that something is waiting rather than a counter to be read off — so
 * the number stops there.
 */
private fun Int.badgeText(): String = if (this > MAX_BADGE_COUNT) "$MAX_BADGE_COUNT+" else toString()

/** The largest number the badge spells out. */
private const val MAX_BADGE_COUNT = 99
