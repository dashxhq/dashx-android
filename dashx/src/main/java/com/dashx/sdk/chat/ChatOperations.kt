package com.dashx.android.chat

import com.apollographql.apollo.api.Optional
import com.dashx.android.DashX
import com.dashx.android.DashXError
import com.dashx.android.graphql.generated.FetchInAppChatConversationQuery
import com.dashx.android.graphql.generated.FetchInAppChatConversationsQuery
import com.dashx.android.graphql.generated.FetchInAppChatMessagesQuery
import com.dashx.android.graphql.generated.MarkInAppChatConversationReadMutation
import com.dashx.android.graphql.generated.ResolveInAppChatConversationMutation
import com.dashx.android.graphql.generated.SendInAppChatMessageMutation
import com.dashx.android.graphql.generated.SummarizeInAppChatConversationsQuery
import com.dashx.android.graphql.generated.SummarizeInAppChatMessagesQuery
import com.dashx.android.graphql.generated.SummarizeInAppChatUnreadQuery
import kotlinx.coroutines.Job
import kotlinx.serialization.json.JsonObject

// Raw in-app chat operations. Every one is owner-scoped to the visitor resolved from the identity
// token, so an identity must be set first. `DashX.chat(identityId)` is the managed surface.

private fun notIdentifiedJob(onError: (DashXError) -> Unit): Job =
    DashX.launchCallback {
        runCatching { onError(DashXError.NotIdentified(NOT_IDENTIFIED_MESSAGE)) }
    }

private fun sessionEndedJob(onError: (DashXError) -> Unit): Job =
    DashX.launchCallback { runCatching { onError(DashXError.SessionEnded()) } }

private const val NOT_IDENTIFIED_MESSAGE =
    "Identity token is not set. Call setIdentity(uid, token) or setIdentityTokenProvider() first."

/**
 * Starts an operation when an identity token is held. Called while configure() is still loading the
 * stored identity, it waits for the load instead of failing on the empty account, and then runs
 * only for the identity it was called under: if the host has set another one meanwhile, the
 * operation ends with [DashXError.SessionEnded] and never runs as the new user.
 *
 * [start] is given the identity session the operation was called under, for [sessionBound]: the
 * session current when the wait ends may already be the next user's.
 */
private fun requireTokenAndStart(
    onError: (DashXError) -> Unit,
    /** Checked last, as the operation is about to start: false ends it with [DashXError.SessionEnded]. */
    stillValid: () -> Boolean = { true },
    start: (generation: Long) -> Job
): Job {
    val session = DashX.currentStorageSession()
    val wasReady = session.ready.isCompleted
    val callSnapshot = DashX.account.get()
    // Nothing to wait for either once the stored token can no longer be restored for this call,
    // after a logout or reset during the load: whoever signs in next is not who called.
    val nothingToRestore = callSnapshot.identityToken == null && !callSnapshot.storageTokenEligible
    if (wasReady || nothingToRestore) {
        if (!stillValid()) return sessionEndedJob(onError)
        if (callSnapshot.identityToken == null) return notIdentifiedJob(onError)
        return start(callSnapshot.sessionGeneration)
    }
    return DashX.launchAfterStorageReady(session) { loaded ->
        val now = DashX.account.get()
        val calledBeforeExplicitIdentity = callSnapshot.identityRevision == session.initIdentityRevision
        // A logout made while storage was loading ends the stored user's work, even when the
        // same user has signed in again since; on an anonymous account there was nothing to end.
        val loggedOutSinceCall = loaded.uid != null &&
            now.unresolvedLogoutRevision != callSnapshot.unresolvedLogoutRevision
        val switchedAfterCall =
            now.sessionGeneration != callSnapshot.sessionGeneration ||
                loggedOutSinceCall ||
                (calledBeforeExplicitIdentity &&
                    now.identityRevision != session.initIdentityRevision &&
                    (loaded.uid == null || now.uid != loaded.uid))
        when {
            // Before the missing-token case: an ended lease reports its end, whoever is signed in now.
            !stillValid() -> sessionEndedJob(onError)
            switchedAfterCall -> {
                val nothingWasStored = calledBeforeExplicitIdentity && loaded.uid == null && !loaded.hadIdentityToken
                val error = if (nothingWasStored) DashXError.NotIdentified(NOT_IDENTIFIED_MESSAGE) else DashXError.SessionEnded()
                DashX.launchCallback { runCatching { onError(error) } }
            }
            now.identityToken == null ->
                DashX.launchCallback { runCatching { onError(DashXError.NotIdentified(NOT_IDENTIFIED_MESSAGE)) } }
            else -> {
                // The caller holds this coroutine's Job, so cancelling it must stop the request.
                DashX.joinCancelling(start(callSnapshot.sessionGeneration))
            }
        }
    }
}

/**
 * Gates an operation's callbacks on the identity session it began under. These jobs run on the
 * SDK's global scope — an identity switch or reset does NOT cancel them — so without the gate a
 * request begun as user A would deliver A's data into whatever UI user B is looking at. A stale
 * completion delivers [DashXError.SessionEnded] instead. Same-identity token refreshes leave the
 * generation unchanged, so they never invalidate an in-flight operation.
 */
internal fun <T> sessionBound(
    onSuccess: (T) -> Unit,
    onError: (DashXError) -> Unit,
    /** The identity session the operation was called under, when that was before this call. */
    generation: Long = DashX.currentSessionGeneration(),
    start: ((T) -> Unit, (DashXError) -> Unit) -> Job
): Job {
    fun stale() = DashX.currentSessionGeneration() != generation
    // Already another identity's session: the request would carry that identity's token.
    if (stale()) return DashX.launchCallback { runCatching { onError(DashXError.SessionEnded()) } }
    return start(
        { result -> if (stale()) onError(DashXError.SessionEnded()) else onSuccess(result) },
        { error -> if (stale()) onError(DashXError.SessionEnded()) else onError(error) }
    )
}

/**
 * Raw send. [content] must be `{"text": "<non-empty, at most 4096 characters>"}` and
 * [clientMessageId] 1–128 characters of `[A-Za-z0-9._-]`; anything else is rejected with a
 * `GraphQLError` (`UNPROCESSABLE_ENTITY`). Re-sending an already committed [clientMessageId]
 * returns the existing message without emitting a realtime frame or a push.
 */
fun DashX.Companion.sendInAppChatMessage(
    conversationId: String,
    identityId: String,
    content: JsonObject,
    clientMessageId: String,
    onSuccess: (result: SendInAppChatMessageMutation.SendInAppChatMessage) -> Unit,
    onError: (error: DashXError) -> Unit
) { sendInAppChatMessageJob(conversationId, identityId, content, clientMessageId, onSuccess, onError) }

internal fun DashX.Companion.sendInAppChatMessageJob(
    conversationId: String,
    identityId: String,
    content: JsonObject,
    clientMessageId: String,
    onSuccess: (result: SendInAppChatMessageMutation.SendInAppChatMessage) -> Unit,
    onError: (error: DashXError) -> Unit,
    /** For a send made through a lease: whether that lease is still live as the request starts. */
    stillValid: () -> Boolean = { true }
): Job {
    val mutation = SendInAppChatMessageMutation(
        conversationId = conversationId,
        identityId = identityId,
        content = content,
        clientMessageId = clientMessageId
    )
    return requireTokenAndStart(onError, stillValid) { generation ->
        sessionBound(onSuccess, onError, generation) { ok, err ->
            executeMutation(mutation, err, expectedSessionGeneration = generation) { result ->
                result.data?.sendInAppChatMessage?.let(ok)
            }
        }
    }
}

fun DashX.Companion.fetchInAppChatMessages(
    conversationId: String,
    limit: Int? = null,
    page: Int? = null,
    afterMessageId: String? = null,
    onSuccess: (result: List<FetchInAppChatMessagesQuery.FetchInAppChatMessage>) -> Unit,
    onError: (error: DashXError) -> Unit
) { fetchInAppChatMessagesJob(conversationId, limit, page, afterMessageId, onSuccess, onError) }

internal fun DashX.Companion.fetchInAppChatMessagesJob(
    conversationId: String,
    limit: Int? = null,
    page: Int? = null,
    /** Cursor mode: rows strictly after this message. Mutually exclusive with [page]. */
    afterMessageId: String? = null,
    onSuccess: (result: List<FetchInAppChatMessagesQuery.FetchInAppChatMessage>) -> Unit,
    onError: (error: DashXError) -> Unit
): Job {
    val query = FetchInAppChatMessagesQuery(
        conversationId = conversationId,
        limit = limit?.let { Optional.Present(it) } ?: Optional.Absent,
        page = page?.let { Optional.Present(it) } ?: Optional.Absent,
        afterMessageId = afterMessageId?.let { Optional.Present(it) } ?: Optional.Absent
    )
    return requireTokenAndStart(onError) { generation ->
        sessionBound(onSuccess, onError, generation) { ok, err ->
            executeQuery(query, err, expectedSessionGeneration = generation) { result ->
                ok(result.data?.fetchInAppChatMessages ?: listOf())
            }
        }
    }
}

fun DashX.Companion.summarizeInAppChatMessages(
    conversationId: String,
    onSuccess: (count: Int) -> Unit,
    onError: (error: DashXError) -> Unit
) { summarizeInAppChatMessagesJob(conversationId, onSuccess, onError) }

internal fun DashX.Companion.summarizeInAppChatMessagesJob(
    conversationId: String,
    onSuccess: (count: Int) -> Unit,
    onError: (error: DashXError) -> Unit
): Job {
    val query = SummarizeInAppChatMessagesQuery(conversationId = conversationId)
    return requireTokenAndStart(onError) { generation ->
        sessionBound(onSuccess, onError, generation) { ok, err ->
            executeQuery(query, err, expectedSessionGeneration = generation) { result ->
                result.data?.summarizeInAppChatMessages?.count?.let(ok)
            }
        }
    }
}

fun DashX.Companion.fetchInAppChatConversations(
    identityId: String,
    limit: Int? = null,
    page: Int? = null,
    statuses: List<String>? = null,
    properties: JsonObject? = null,
    onSuccess: (result: List<FetchInAppChatConversationsQuery.FetchInAppChatConversation>) -> Unit,
    onError: (error: DashXError) -> Unit
) {
    val query = FetchInAppChatConversationsQuery(
        identityId = identityId,
        limit = limit?.let { Optional.Present(it) } ?: Optional.Absent,
        page = page?.let { Optional.Present(it) } ?: Optional.Absent,
        statuses = statuses?.let { Optional.Present(it) } ?: Optional.Absent,
        properties = properties?.let { Optional.Present(it) } ?: Optional.Absent
    )
    requireTokenAndStart(onError) { generation ->
        sessionBound(onSuccess, onError, generation) { ok, err ->
            executeQuery(query, err, expectedSessionGeneration = generation) { result ->
                ok(result.data?.fetchInAppChatConversations ?: listOf())
            }
        }
    }
}

fun DashX.Companion.fetchInAppChatConversation(
    identityId: String,
    conversationId: String,
    onSuccess: (result: FetchInAppChatConversationQuery.FetchInAppChatConversation) -> Unit,
    onError: (error: DashXError) -> Unit
) {
    val query = FetchInAppChatConversationQuery(identityId = identityId, conversationId = conversationId)
    requireTokenAndStart(onError) { generation ->
        sessionBound(onSuccess, onError, generation) { ok, err ->
            executeQuery(query, err, expectedSessionGeneration = generation) { result ->
                result.data?.fetchInAppChatConversation?.let(ok)
            }
        }
    }
}

fun DashX.Companion.summarizeInAppChatConversations(
    identityId: String,
    statuses: List<String>? = null,
    properties: JsonObject? = null,
    onSuccess: (count: Int) -> Unit,
    onError: (error: DashXError) -> Unit
) {
    val query = SummarizeInAppChatConversationsQuery(
        identityId = identityId,
        statuses = statuses?.let { Optional.Present(it) } ?: Optional.Absent,
        properties = properties?.let { Optional.Present(it) } ?: Optional.Absent
    )
    requireTokenAndStart(onError) { generation ->
        sessionBound(onSuccess, onError, generation) { ok, err ->
            executeQuery(query, err, expectedSessionGeneration = generation) { result ->
                result.data?.summarizeInAppChatConversations?.count?.let(ok)
            }
        }
    }
}

fun DashX.Companion.summarizeInAppChatUnread(
    identityId: String,
    onSuccess: (count: Int) -> Unit,
    onError: (error: DashXError) -> Unit
) { summarizeInAppChatUnreadJob(identityId, onSuccess, onError) }

internal fun DashX.Companion.summarizeInAppChatUnreadJob(
    identityId: String,
    onSuccess: (count: Int) -> Unit,
    onError: (error: DashXError) -> Unit
): Job {
    val query = SummarizeInAppChatUnreadQuery(identityId = identityId)
    return requireTokenAndStart(onError) { generation ->
        sessionBound(onSuccess, onError, generation) { ok, err ->
            executeQuery(query, err, expectedSessionGeneration = generation) { result ->
                result.data?.summarizeInAppChatUnread?.count?.let(ok)
            }
        }
    }
}

fun DashX.Companion.markInAppChatConversationRead(
    identityId: String,
    conversationId: String,
    lastMessageId: String,
    onSuccess: (success: Boolean) -> Unit,
    onError: (error: DashXError) -> Unit
) { markInAppChatConversationReadJob(identityId, conversationId, lastMessageId, onSuccess, onError) }

internal fun DashX.Companion.markInAppChatConversationReadJob(
    identityId: String,
    conversationId: String,
    lastMessageId: String,
    onSuccess: (success: Boolean) -> Unit,
    onError: (error: DashXError) -> Unit
): Job {
    val mutation = MarkInAppChatConversationReadMutation(
        identityId = identityId,
        conversationId = conversationId,
        lastMessageId = lastMessageId
    )
    return requireTokenAndStart(onError) { generation ->
        sessionBound(onSuccess, onError, generation) { ok, err ->
            executeMutation(mutation, err, expectedSessionGeneration = generation) { result ->
                result.data?.markInAppChatConversationRead?.success?.let(ok)
            }
        }
    }
}

fun DashX.Companion.resolveInAppChatConversation(
    identityId: String,
    conversationId: String,
    onSuccess: (result: ResolveInAppChatConversationMutation.ResolveInAppChatConversation) -> Unit,
    onError: (error: DashXError) -> Unit
) {
    val mutation = ResolveInAppChatConversationMutation(identityId = identityId, conversationId = conversationId)
    requireTokenAndStart(onError) { generation ->
        sessionBound(onSuccess, onError, generation) { ok, err ->
            executeMutation(mutation, err, expectedSessionGeneration = generation) { result ->
                result.data?.resolveInAppChatConversation?.let(ok)
            }
        }
    }
}
