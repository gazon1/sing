@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.singularity.todo.feature.ai.chat

import com.singularity.todo.core.ui.TestTags
import com.singularity.todo.test.helpers.assertTagDisplayed
import com.singularity.todo.test.helpers.assertTagNotExists
import com.singularity.todo.test.helpers.assertTextDisplayed
import com.singularity.todo.test.helpers.runIsolatedComposeTest
import org.junit.jupiter.api.Tag
import kotlin.test.Test

/**
 * The badge on the menu entry that opens the chat.
 *
 * The badge is the only thing that tells the reader that an answer is waiting for them,
 * so two things have to hold: it says how many replies are waiting, and it is not there
 * at all when there is nothing to read. A badge with a zero on it is a thing the reader
 * has to look at and understand, and it carries no information.
 */
@Tag("slow")
@Tag("slow:compose")
class ChatUnreadBadgeTest {
    @Test
    fun `the badge says how many replies are waiting`() =
        runIsolatedComposeTest {
            setContent {
                ChatUnreadBadge(unread = 3)
            }

            assertTagDisplayed(TestTags.CHAT_UNREAD_BADGE)
            assertTextDisplayed("3")
        }

    @Test
    fun `nothing is drawn when there is nothing to read`() =
        runIsolatedComposeTest {
            setContent {
                ChatUnreadBadge(unread = 0)
            }

            assertTagNotExists(TestTags.CHAT_UNREAD_BADGE)
        }

    @Test
    fun `a count too big for the badge stops at a hundred`() =
        runIsolatedComposeTest {
            setContent {
                ChatUnreadBadge(unread = 120)
            }

            assertTextDisplayed("99+")
        }
}
