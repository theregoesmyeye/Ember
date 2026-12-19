package com.lilithivey.ember

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Device-data tools. Every permission here is lazy: nothing is asked
 * at install or first launch, only when the user (or the model, at
 * the user's request) first reaches for the feature. Denial is a
 * sentence, not a crash.
 */
object DeviceTools {

    fun hasPermission(context: Context, permission: String): Boolean =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    fun calendarEvents(context: Context, days: Int): String {
        val span = days.coerceIn(1, 31)
        val now = System.currentTimeMillis()
        val until = now + span * 86_400_000L
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(now.toString()).appendPath(until.toString()).build()
        val projection = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.ALL_DAY
        )
        val fmt = SimpleDateFormat("EEE MMM d h:mm a", Locale.US)
        val lines = mutableListOf<String>()
        context.contentResolver.query(
            uri, projection, null, null,
            CalendarContract.Instances.BEGIN + " ASC"
        )?.use { c ->
            while (c.moveToNext() && lines.size < 40) {
                val title = c.getString(0)?.ifBlank { null } ?: "(untitled)"
                val begin = c.getLong(1)
                val allDay = c.getInt(4) != 0
                val where = c.getString(3)?.takeIf { it.isNotBlank() }?.let { " @ $it" } ?: ""
                lines.add(
                    if (allDay) "${SimpleDateFormat("EEE MMM d", Locale.US).format(Date(begin))} (all day): $title$where"
                    else "${fmt.format(Date(begin))}: $title$where"
                )
            }
        }
        return if (lines.isEmpty()) "No calendar events in the next $span day(s)."
        else lines.joinToString("\n")
    }

    fun contactLookup(context: Context, name: String): String {
        require(name.isNotBlank()) { "Whose number? Give me a name." }
        val lines = mutableListOf<String>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE
        )
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
            arrayOf("%$name%"), ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
        )?.use { c ->
            while (c.moveToNext() && lines.size < 20) {
                val label = ContactsContract.CommonDataKinds.Phone.getTypeLabel(
                    context.resources, c.getInt(2), ""
                )
                lines.add("${c.getString(0)}: ${c.getString(1)} ($label)")
            }
        }
        // Email too, when there is one. Phone-only lookup in 2026 is
        // a landline mentality.
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Email.ADDRESS
            ),
            ContactsContract.CommonDataKinds.Email.DISPLAY_NAME + " LIKE ?",
            arrayOf("%$name%"), null
        )?.use { c ->
            while (c.moveToNext() && lines.size < 30) {
                lines.add("${c.getString(0)}: ${c.getString(1)} (email)")
            }
        }
        return if (lines.isEmpty()) "No contact matching '$name'."
        else lines.distinct().joinToString("\n")
    }

    fun copyToClipboard(context: Context, text: String): String {
        require(text.isNotBlank()) { "Nothing to copy" }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Ember", text))
        return "Copied ${text.length} chars to clipboard."
    }

    fun readClipboard(context: Context): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString()
        return if (text.isNullOrBlank()) "Clipboard is empty (or Android won't show it to a background app)."
        else text.take(4000)
    }
}

/**
 * Notification history, opt-in twice over: the user flips it on in
 * Ember Settings AND grants listener access in Android settings.
 * Stored locally, capped, clearable. Off by default, obviously.
 * This is the most sensitive thing Ember can see; treat it that way.
 */
object NotificationStore {
    private const val MAX = 100
    private fun prefs(c: Context) = c.getSharedPreferences("notifications", Context.MODE_PRIVATE)

    fun enabledIn(c: Context): Boolean = prefs(c).getBoolean("enabled", false)
    fun setEnabled(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean("enabled", v).apply()

    // Intent to enable, recorded before bouncing to Android settings.
    // NOT the same as enabled: restricted-settings can block the grant,
    // and the UI must never claim "on" for a permission Android refused.
    fun pendingEnable(c: Context): Boolean = prefs(c).getBoolean("pending", false)
    fun setPendingEnable(c: Context, v: Boolean) =
        prefs(c).edit().putBoolean("pending", v).apply()

    /** Truth, not optimism: on means Android actually granted access. */
    fun effectivelyOn(c: Context): Boolean = enabledIn(c) && listenerGranted(c)

    fun add(c: Context, app: String, title: String, text: String) {
        if (!enabledIn(c)) return
        val arr = JSONArray(prefs(c).getString("list", "[]"))
        arr.put(
            JSONObject().put("app", app).put("title", title)
                .put("text", text.take(500)).put("ts", System.currentTimeMillis())
        )
        // Cap: a notification archive is a liability with a search box.
        while (arr.length() > MAX) arr.remove(0)
        prefs(c).edit().putString("list", arr.toString()).apply()
    }

    fun recent(c: Context, limit: Int = 30): String {
        if (!effectivelyOn(c)) return "Notification summaries are off (or Android access wasn't granted). The user can enable them in Settings."
        val arr = JSONArray(prefs(c).getString("list", "[]"))
        if (arr.length() == 0) return "No notifications captured yet."
        val fmt = SimpleDateFormat("MMM d h:mm a", Locale.US)
        val lines = mutableListOf<String>()
        for (i in arr.length() - 1 downTo maxOf(0, arr.length() - limit)) {
            val o = arr.optJSONObject(i) ?: continue
            lines.add(
                "${fmt.format(Date(o.optLong("ts")))} [${o.optString("app")}] " +
                    "${o.optString("title")}: ${o.optString("text")}"
            )
        }
        return lines.joinToString("\n")
    }

    fun count(c: Context): Int = JSONArray(prefs(c).getString("list", "[]")).length()
    fun clear(c: Context) = prefs(c).edit().remove("list").apply()

    fun listenerGranted(c: Context): Boolean =
        androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(c)
            .contains(c.packageName)
}

class EmberNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn?.notification ?: return
        val extras = n.extras ?: return
        // Ongoing/system noise is not "what did I miss".
        if (sbn.isOngoing) return
        val title = extras.getCharSequence("android.title")?.toString() ?: ""
        val text = extras.getCharSequence("android.bigText")?.toString()
            ?: extras.getCharSequence("android.text")?.toString() ?: ""
        if (title.isBlank() && text.isBlank()) return
        val appLabel = runCatching {
            packageManager.getApplicationLabel(
                packageManager.getApplicationInfo(sbn.packageName, 0)
            ).toString()
        }.getOrDefault(sbn.packageName)
        NotificationStore.add(this, appLabel, title, text)
    }
}
