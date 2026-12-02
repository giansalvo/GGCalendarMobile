package io.github.giansalvo.ggcalendar.core.data

import androidx.room.withTransaction
import io.github.giansalvo.ggcalendar.core.auth.AuthorizationOutcome
import io.github.giansalvo.ggcalendar.core.auth.GoogleAuthorizer
import io.github.giansalvo.ggcalendar.core.database.CalendarEntity
import io.github.giansalvo.ggcalendar.core.database.EventEntity
import io.github.giansalvo.ggcalendar.core.database.GGCalendarDatabase
import io.github.giansalvo.ggcalendar.core.database.SyncMessageEntity
import io.github.giansalvo.ggcalendar.core.model.AttachmentLink
import io.github.giansalvo.ggcalendar.core.model.CalendarInfo
import io.github.giansalvo.ggcalendar.core.model.Diag
import io.github.giansalvo.ggcalendar.core.network.GoogleApiException
import io.github.giansalvo.ggcalendar.core.network.GoogleCalendarApi
import io.github.giansalvo.ggcalendar.core.network.GoogleSyncPage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Two-way sync with Google Calendar, ported from the desktop app's GoogleSyncService: for each account the calendar
 * list, the push of the queued local changes ([OutboxPusher]), each calendar's events through its sync token, then
 * again the push of the "(conflict)" copies created meanwhile.
 */
@Singleton
class SyncEngine @Inject constructor(
    private val db: GGCalendarDatabase,
    private val api: GoogleCalendarApi,
    private val authorizer: GoogleAuthorizer,
    private val prefs: AppPreferences,
    private val pusher: OutboxPusher,
) {
    private val mutex = Mutex()
    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    private val accounts get() = db.accountDao()
    private val calendars get() = db.calendarDao()
    private val events get() = db.eventDao()
    private val instances get() = db.instanceDao()
    private val messages get() = db.syncMessageDao()

    /** The days the instances cover; null until first read from the preferences. */
    @Volatile private var window: InstanceWindow? = null

    /**
     * Runs [block] when no sync is running, and keeps a sync from starting meanwhile. A sync deletes the calendars it does not find in
     * Google's list: whoever writes or removes a Google calendar in the database waits here, or the sync would undo it.
     */
    internal suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }

    suspend fun syncAll() = mutex.withLock {
        _syncing.value = true
        Diag.log { "sync begin" }
        try {
            updateWindowLocked(null, null)
            val all = accounts.getAll()
            Diag.log { "sync accounts in database n=${all.size} [${all.joinToString { Diag.who(it.email) }}]" }
            all.forEach {
                Diag.log { "sync account begin ${Diag.who(it.email)}" }
                syncAccount(it.email)
                Diag.log { "sync account end ${Diag.who(it.email)}" }
            }
        } finally {
            _syncing.value = false
            Diag.log { "sync end" }
        }
    }

    /** One unread "authorize again" message per account: a failing sync every 15 minutes must not pile them up. */
    private suspend fun needsAuthorization(email: String) {
        if (!messages.hasUnread(email, "auth")) {
            messages.insert(SyncMessageEntity(accountEmail = email, kind = "auth", text = "Access to Google Calendar must be granted again"))
        }
    }

    private suspend fun syncAccount(email: String) {
        try {
            withFreshTokenOnce(
                getToken = {
                    when (val outcome = authorizer.authorize(email)) {
                        is AuthorizationOutcome.Authorized -> outcome.accessToken
                        is AuthorizationOutcome.NeedsConsent -> throw NeedsConsentException()
                    }
                },
                invalidate = { authorizer.invalidate(it) },
            ) { token -> syncWithToken(email, token) }
        } catch (e: NeedsConsentException) {
            needsAuthorization(email)
        } catch (e: GoogleApiException) {
            // Still 401 with a new token: the user has to authorize again (a clear message, not Google's JSON).
            if (e.status == 401) needsAuthorization(email)
            else showError(email, e)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Diag.log { "sync ${Diag.who(email)} exception ${e.javaClass.name}: ${e.message}" }
            if (e is java.io.IOException) return
            showError(email, e)
        }
    }

    /**
     * A sync error as a message that names the account. What is stored is the kind and the data, not a finished sentence: the screen
     * writes it in the language of the app when it shows it (a sentence stored here would stay in the language it was made in, and
     * Google's own text, such as "16: [28433] Cannot find a matching credential.", names no account and means nothing to the user).
     * The same message is kept once while it is unread: a sync that fails every 15 minutes must not pile them up.
     */
    private suspend fun showError(email: String, e: Throwable, calendar: String? = null) {
        val (kind, text) = syncErrorMessage(e, calendar)
        // The details (Google's JSON included) stay in the diagnostic log; the user sees a short sentence.
        if (kind == "rate_limited") Diag.log { "sync ${Diag.who(email)} rate limited: ${e.message}" }
        val stored = when (kind) {
            "account_missing", "rate_limited", "play_services" -> !messages.hasUnread(email, kind)
            else -> !messages.hasUnreadText(email, kind, text)
        }
        if (stored) messages.insert(SyncMessageEntity(accountEmail = email, kind = kind, text = text))
    }

    internal companion object {
        /**
         * The message a sync error becomes: its kind and the data (never a finished sentence, see [showError]).
         * "Too many requests" (429, or 403 with a rate-limit reason) is its own kind, with no text: Google's JSON is long and means
         * nothing to the user, and the next sync (every 15 minutes) tries again by itself.
         */
        fun syncErrorMessage(e: Throwable, calendar: String? = null): Pair<String, String> {
            if (e is GoogleApiException && e.isRateLimit) return "rate_limited" to ""
            val detail = e.message ?: e.toString()
            // Google does not know the account on this phone (removed from Android, or signed out): it has to be added again.
            if (detail.contains("matching credential", ignoreCase = true)) return "account_missing" to ""
            // Play Services of this phone has no authorization service (too old, disabled or missing): updating it is the way out.
            if (detail.contains("is not available on this device", ignoreCase = true) || detail.contains("API_UNAVAILABLE")) return "play_services" to ""
            return "sync_error" to if (calendar != null) "$calendar: $detail" else detail
        }
    }

    private class NeedsConsentException : Exception()

    private suspend fun syncWithToken(email: String, token: String) {
        run {
            val remote = api.listCalendars(token)
            val existing = calendars.getForAccount(email).associateBy { it.id }
            val current = remote.map { r ->
                val id = CalendarInfo.googleId(email, r.id)
                // Keep the user's visibility choice and the sync position; names, colors and roles follow Google.
                val entity = existing[id]?.copy(
                    name = r.name, color = r.colorHex, accessRole = r.accessRole, isPrimary = r.isPrimary,
                    timeZone = r.timeZone, defaultReminders = r.defaultReminders,
                ) ?: CalendarEntity(
                    id = id, accountEmail = email, remoteId = r.id, name = r.name, color = r.colorHex,
                    accessRole = r.accessRole, isPrimary = r.isPrimary, timeZone = r.timeZone, defaultReminders = r.defaultReminders,
                )
                calendars.upsert(entity)
                entity
            }
            Diag.log { "sync of ${Diag.who(email)} wrote the calendars: " + current.joinToString("; ") { "'${it.name}' " + if (it.isVisible) "visible" else "HIDDEN" } }
            // Calendars removed or unsubscribed on Google.
            (existing.keys - current.map { it.id }.toSet()).forEach { calendars.delete(it) }

            val conflicts = pusher.push(email, token, ::recomputeInstances)
            current.forEach { cal ->
                try {
                    pullCalendar(cal, token)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    // No network is not an error to show: the next sync (the worker waits for a connection) picks up again.
                    if (e is java.io.IOException) return@forEach
                    if (e is GoogleApiException && e.status == 401) throw e // the token, not the calendar: handled by the caller
                    showError(email, e, calendar = cal.name)
                }
            }
            // Conflict copies are queued during the push: send them now rather than at the next sync.
            if (conflicts) pusher.push(email, token, ::recomputeInstances)
        }
    }

    private suspend fun pullCalendar(cal: CalendarEntity, accessToken: String) {
        val remoteId = cal.remoteId ?: return
        val known = events.remoteIds(cal.id)
        var syncToken = cal.syncToken
        // A token without any local event means the events were lost: an incremental sync would never bring them back.
        if (syncToken != null && known.isEmpty()) syncToken = null
        val page: GoogleSyncPage = try {
            api.listEvents(remoteId, syncToken, accessToken)
        } catch (e: GoogleApiException) {
            if (e.status != 410 || syncToken == null) throw e
            syncToken = null
            api.listEvents(remoteId, null, accessToken)
        }

        val links = known.associate { it.remoteId to it.id }.toMutableMap()
        val seen = HashSet<String>()
        val upserts = mutableListOf<EventEntity>()
        val deletes = mutableListOf<String>()

        // Masters first, so the occurrences of a series can be linked to their master within the same page.
        val ordered = page.items.filter { it.recurringEventId == null } + page.items.filter { it.recurringEventId != null }
        for (g in ordered) {
            seen += g.id
            val localId = links[g.id]
            val masterId = g.recurringEventId?.let { links[it] }
            if (g.cancelled) {
                if (g.recurringEventId != null && g.originalStart != null) {
                    if (masterId == null) continue
                    val id = localId ?: UUID.randomUUID().toString()
                    upserts += g.toTombstone(id, cal.id, masterId)
                    links[g.id] = id
                } else if (localId != null) {
                    deletes += localId
                }
                continue
            }
            if (g.time == null) continue
            val id = localId ?: UUID.randomUUID().toString()
            upserts += g.toEntity(id, cal.id, masterId, cal.defaultReminders)
            links[g.id] = id
        }

        // After a full sync, anything we hold that Google no longer lists was deleted remotely.
        if (syncToken == null) known.filter { it.remoteId !in seen }.mapTo(deletes) { it.id }

        db.withTransaction {
            // Local edits still waiting for the push win over Google's version until they are sent.
            val pending = db.outboxDao().pendingEventIds().toSet()
            val apply = upserts.filter { it.id !in pending }
            val drop = deletes.filter { it !in pending }
            if (apply.isNotEmpty()) events.upsert(apply)
            // An event with a change of its own waiting keeps its local version, but still learns the attachments it never read: it would
            // otherwise stay "not read" until Google changes it again.
            upserts.filter { it.id in pending && it.attachments != null }.forEach {
                events.setAttachmentsIfUnread(it.id, OutboxPusher.JSON.encodeToString(it.attachments), AttachmentLink.searchText(it.attachments))
            }
            if (drop.isNotEmpty()) events.deleteWithSeries(drop)
            calendars.setSyncToken(cal.id, page.nextSyncToken)
            val affected = if (syncToken == null) {
                events.getForCalendar(cal.id).map { it.seriesMasterId ?: it.id }.toSet()
            } else {
                apply.map { it.seriesMasterId ?: it.id }.toSet()
            }
            affected.forEach { recomputeInstances(it) }
        }
    }

    /**
     * Moves the instance window to a new day or time zone, or extends it to the days [from, to) that a view shows,
     * and rebuilds the instances that change. Cheap when nothing changed: that check runs without the lock.
     */
    suspend fun updateWindow(from: LocalDate? = null, to: LocalDate? = null) {
        val cached = window
        val unchanged = cached != null &&
            InstanceWindows.plan(cached, LocalDate.now(), ZoneId.systemDefault().id, from, to).scope == InstanceWindows.Scope.NONE
        if (!unchanged) mutex.withLock { updateWindowLocked(from, to) }
    }

    private suspend fun updateWindowLocked(from: LocalDate?, to: LocalDate?) {
        val plan = InstanceWindows.plan(window ?: prefs.instanceWindow(), LocalDate.now(), ZoneId.systemDefault().id, from, to)
        if (plan.scope == InstanceWindows.Scope.NONE) {
            window = plan.window
            return
        }
        db.withTransaction {
            val ids = if (plan.scope == InstanceWindows.Scope.ALL) events.masterIds() else events.seriesIds()
            ids.forEach { recomputeInstances(it, plan.window) }
        }
        prefs.setInstanceWindow(plan.window)
        // Published only when the instances are rebuilt: a concurrent caller (the time zone change reaches two
        // receivers) must not see the new window and go on with the old instances.
        window = plan.window
    }

    /** Rebuilds the instances of an event after a local change (see [EventWriter]). */
    suspend fun recompute(eventId: String) = db.withTransaction { recomputeInstances(eventId) }

    /** Rebuilds the instances of many events in one transaction (a subscription that changed): the views are told once. */
    suspend fun recomputeMany(eventIds: Collection<String>) = db.withTransaction { eventIds.forEach { recomputeInstances(it) } }

    /** Rebuilds the instances of an event and of its exceptions (a series' modified or cancelled occurrences). */
    private suspend fun recomputeInstances(eventId: String, newWindow: InstanceWindow? = null) {
        val event = events.get(eventId) ?: return
        val zone = ZoneId.systemDefault()
        val days = newWindow ?: window ?: InstanceWindows.default(LocalDate.now(), zone.id)
        val range = RecurrenceExpander.Window(days.from.atStartOfDay(zone).toInstant(), days.to.atStartOfDay(zone).toInstant())
        val exceptions = if (event.rrule != null) events.getExceptions(eventId) else emptyList()
        instances.deleteForEvent(eventId)
        // A subscription shows only the days chosen for it: what falls outside is never drawn.
        val shownDays = if (event.calendarId.startsWith("sub:")) calendars.get(event.calendarId)?.let { SubscriptionRange.ofDays(it.rangeFrom, it.rangeTo) } else null
        val expanded = RecurrenceExpander.expand(event, exceptions, range, zone).let { all -> if (shownDays == null) all else DateRangeFilter.clip(all, shownDays, zone) }
        instances.insert(expanded)
        Diag.log { "engine recompute event=${eventId.take(8)} window=${days.from}..${days.to} rows=${expanded.size} first=${expanded.firstOrNull()?.let { "${it.startDay}/${it.beginUtc}" }}" }
        exceptions.forEach { ex ->
            instances.deleteForEvent(ex.id)
            RecurrenceExpander.single(ex, zone)?.takeIf { shownDays == null || DateRangeFilter.intersects(it, shownDays, zone) }?.let { instances.insert(listOf(it)) }
        }
    }
}
