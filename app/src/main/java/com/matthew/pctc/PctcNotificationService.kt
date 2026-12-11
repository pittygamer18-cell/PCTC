package com.matthew.pctc

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads the phone's notifications for PCTC's Notifications tab.
 * Android only runs it after the user turns on "Notification access" for PCTC.
 * Nothing leaves the phone: the list is only shown inside PCTC.
 */
class PctcNotificationService : NotificationListenerService() {

    companion object {
        @Volatile var instance: PctcNotificationService? = null
        /** Called on the main thread whenever the list changes. MainActivity points this at the HUD. */
        @Volatile var onChange: (() -> Unit)? = null

        fun component(ctx: Context) = ComponentName(ctx, PctcNotificationService::class.java)

        fun accessGranted(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            val me = component(ctx)
            return flat.split(":").any { ComponentName.unflattenFromString(it) == me }
        }

        /** Asks Android to reconnect the listener (it can drop after an app update). */
        fun rebind(ctx: Context) {
            if (instance == null && accessGranted(ctx)) {
                try { NotificationListenerService.requestRebind(component(ctx)) } catch (ignored: Exception) { }
            }
        }

        private fun find(key: String): StatusBarNotification? =
            try { instance?.activeNotifications?.firstOrNull { it.key == key } } catch (e: Exception) { null }

        fun list(ctx: Context): JSONArray {
            val out = JSONArray()
            val svc = instance ?: return out
            val all: Array<StatusBarNotification> = try { svc.activeNotifications ?: emptyArray() } catch (e: Exception) { emptyArray() }
            val pm = ctx.packageManager
            val labels = HashMap<String, String>()
            // group summaries repeat what their children say, so skip them when a child is there
            val groupsWithChildren = all.filter { (it.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0 }
                .mapNotNull { it.groupKey }.toHashSet()
            for (sbn in all.sortedByDescending { it.postTime }) {
                if (out.length() >= 60) break
                if (sbn.packageName == ctx.packageName) continue
                val n = sbn.notification
                if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0 && sbn.groupKey in groupsWithChildren) continue
                val ex = n.extras
                val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
                var text = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
                if (text.isEmpty()) {
                    val lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                    if (lines != null) text = lines.joinToString("\n") { it.toString() }.trim()
                }
                if (title.isEmpty() && text.isEmpty()) continue
                val app = labels.getOrPut(sbn.packageName) {
                    try { pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString() } catch (e: Exception) { sbn.packageName }
                }
                out.put(JSONObject()
                    .put("key", sbn.key)
                    .put("pkg", sbn.packageName)
                    .put("app", app)
                    .put("title", title.take(140))
                    .put("text", text.take(400))
                    .put("time", sbn.postTime)
                    .put("ongoing", sbn.isOngoing)
                    .put("clearable", sbn.isClearable)
                    .put("media", n.category == Notification.CATEGORY_TRANSPORT))
            }
            return out
        }

        /** Opens what tapping the notification would open. */
        fun open(ctx: Context, key: String): Boolean {
            val sbn = find(key) ?: return false
            val n = sbn.notification
            val pi = n.contentIntent
            var ok = false
            if (pi != null) {
                ok = try {
                    if (Build.VERSION.SDK_INT >= 34) {
                        val opts = android.app.ActivityOptions.makeBasic()
                            .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                            .toBundle()
                        pi.send(ctx, 0, null, null, null, null, opts)
                    } else pi.send()
                    true
                } catch (e: Exception) { false }
            }
            if (!ok) {
                val launch = ctx.packageManager.getLaunchIntentForPackage(sbn.packageName)
                if (launch != null) {
                    ok = try { ctx.startActivity(launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)); true } catch (e: Exception) { false }
                }
            }
            if (ok && (n.flags and Notification.FLAG_AUTO_CANCEL) != 0) dismiss(key)
            return ok
        }

        fun dismiss(key: String): Boolean = try { instance?.cancelNotification(key); instance != null } catch (e: Exception) { false }

        fun clearAll(): Boolean = try { instance?.cancelAllNotifications(); instance != null } catch (e: Exception) { false }
    }

    override fun onListenerConnected() { instance = this; onChange?.invoke() }
    override fun onListenerDisconnected() { if (instance === this) instance = null; onChange?.invoke() }
    override fun onNotificationPosted(sbn: StatusBarNotification?) { onChange?.invoke() }
    override fun onNotificationRemoved(sbn: StatusBarNotification?) { onChange?.invoke() }
    override fun onDestroy() { if (instance === this) instance = null; super.onDestroy() }
}
