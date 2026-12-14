package com.moonlight.matrixmessenger

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.content.ContextCompat

// Checks for incoming calls and new messages and shows them. Used by the background
// service (polling) and by push notifications (when the server wakes the app).
object Inbox {
    private val kv = CloudflareKvClient()
    private val contactService = ContactService(kv)
    private val messageService = MessageService(kv)
    private val callService = CallService(kv)
    private val profiles = ProfileService(kv)

    private var ringingFor: String? = null      // caller + startedAt of the call we're ringing for
    private var ringingCaller: String? = null
    private val handledCalls = HashSet<String>()
    private val avatarCache = HashMap<String, Pair<Long, Bitmap?>>()

    fun avatar(identity: String): Bitmap? {
        val cached = avatarCache[identity]
        if (cached != null && System.currentTimeMillis() - cached.first < 10 * 60 * 1000) return cached.second
        val bmp = try { profiles.get(identity)?.avatar } catch (e: Exception) { cached?.second }
        avatarCache[identity] = System.currentTimeMillis() to bmp
        return bmp
    }

    fun nameOf(identity: String): String {
        val p = try { profiles.get(identity) } catch (e: Exception) { null }
        return p?.name?.takeIf { it.isNotBlank() } ?: Identity.parse(identity)?.username ?: identity
    }

    @Synchronized
    fun checkCall(ctx: Context, me: String) {
        val flag = try { callService.checkCallStatus(me) } catch (e: Exception) { null }
        val id = flag?.let { it.caller + ":" + it.startedAt }
        val stillRinging = flag != null && flag.status == CallStatus.RINGING && flag.caller != me

        // The call we were ringing for has stopped: answered elsewhere, declined, or missed.
        if (ringingFor != null && (id != ringingFor || !stillRinging)) {
            CallNotifications.stopRinging(ctx)
            val caller = ringingCaller
            if (flag?.status == CallStatus.MISSED || flag?.status == CallStatus.ENDED && flag.answeredAt == null) {
                if (caller != null && !CallActivity.isOpen) CallNotifications.missed(ctx, me, caller, nameOf(caller))
            }
            ringingFor = null
            ringingCaller = null
        }

        if (!stillRinging || id == null || id in handledCalls) return
        // Ignore calls that are clearly old (the caller's clock may be a little off).
        if (System.currentTimeMillis() / 1000 - flag!!.startedAt > 180) return
        if (try { contactService.isBlocked(me, flag.caller) } catch (e: Exception) { false }) return
        handledCalls.add(id)
        TurnConfig.refresh()
        ringingFor = id
        ringingCaller = flag.caller

        if (AppState.inForeground && !CallActivity.isOpen) {
            // App is open: show the ringing screen right away.
            ContextCompat.getMainExecutor(ctx).execute {
                ctx.startActivity(Intent(ctx, CallActivity::class.java)
                    .putExtra("username", me).putExtra("otherUsername", flag.caller).putExtra("isIncoming", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            }
        } else if (!CallActivity.isOpen) {
            CallNotifications.ring(ctx, me, flag.caller, nameOf(flag.caller), avatar(flag.caller))
        }
    }

    @Synchronized
    fun checkMessages(ctx: Context, me: String, onlyFrom: String? = null) {
        val contacts = if (onlyFrom != null) listOf(onlyFrom) else contactService.listContacts(me)
        val muted = try { contactService.listMuted(me).toSet() } catch (e: Exception) { emptySet() }
        val hidden = try { HiddenMessages.load(me); HiddenMessages.all() } catch (e: Exception) { emptySet() }
        for (contact in contacts) {
            val all = try { messageService.getAllMessages(me, contact) } catch (e: Exception) { continue }
            val newest = all.lastOrNull()?.timestamp ?: 0L
            var notified = ReadState.lastNotified(ctx, contact)
            if (notified < 0) {
                if (onlyFrom == null) {
                    // First time we see this chat: don't notify for old history.
                    ReadState.setNotified(ctx, contact, newest)
                    continue
                }
                // A push says they just wrote: show the newest message.
                notified = all.dropLast(1).lastOrNull()?.timestamp ?: 0L
            }
            if (newest <= notified) continue
            ReadState.setNotified(ctx, contact, newest)

            if (contact in muted) continue
            if (AppState.openChat == (Identity.parse(contact)?.full() ?: contact) && AppState.inForeground) continue

            val read = ReadState.lastRead(ctx, contact)
            val unread = all.filter {
                it.from != me && it.timestamp > read && it.id !in hidden && !MessageContent.isDeleted(it.text)
            }
            if (unread.isEmpty()) continue
            MessageNotifications.show(ctx, me, contact, nameOf(contact), avatar(contact), unread)
        }
    }

}
