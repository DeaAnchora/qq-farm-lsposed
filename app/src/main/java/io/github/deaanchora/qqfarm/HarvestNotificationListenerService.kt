package io.github.deaanchora.qqfarm

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class HarvestNotificationListenerService : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val cfg = ConfigStore.loadInApp(this)
        if (!cfg.freeformListenNotifications || !cfg.freeformAutoLaunch || sbn.packageName == packageName) return
        val text = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_BIG_TEXT).map { sbn.notification.extras.getCharSequence(it)?.toString().orEmpty() }
        if (FreeformRules.matches(sbn.packageName, cfg.freeformListenPackage, sbn.tag.orEmpty(), text)) {
            Freeform.auto(this, "listener:${sbn.key.hashCode()}:${sbn.postTime}", null)
        }
    }
}
