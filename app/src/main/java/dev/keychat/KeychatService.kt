package dev.keychat

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

/**
 * Держит соединение с relay, пока приложение «закрыто», и показывает уведомления.
 * (Push через Google/Apple здесь намеренно не используется — он требует аккаунта и привязки.)
 */
class KeychatService : Service() {
    private lateinit var core: Core
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var micMode = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        core = (application as App).core
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("svc", "Соединение", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel("msg", "Сообщения", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel("call", "Входящие звонки", NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null) })
        goForeground(false)
        scope.launch { core.inbox.collect { notifyMsg(it) } }
        scope.launch {
            var last: CallManager.Phase? = null
            core.calls.state.collect { ui ->
                val inCall = ui != null && ui.phase != CallManager.Phase.IN_RINGING
                if (inCall != micMode) goForeground(inCall)
                if (ui?.phase == CallManager.Phase.IN_RINGING) { if (last != ui.phase) showIncoming(ui) }
                else nm.cancel(2)
                last = ui?.phase
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "decline") core.calls.decline()
        return START_STICKY
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }

    private fun goForeground(inCall: Boolean) {
        micMode = inCall
        val n = NotificationCompat.Builder(this, "svc")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("Keychat")
            .setContentText(if (inCall) "Идёт звонок" else "Приложение на связи")
            .setOngoing(true)
            .setContentIntent(openApp(null))
            .build()
        val type = when {
            Build.VERSION.SDK_INT >= 34 -> {
                var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                val mic = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (inCall && mic) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                t
            }
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
            else -> 0
        }
        try { ServiceCompat.startForeground(this, 1, n, type) } catch (_: Exception) { }
    }

    private fun openApp(peer: String?): PendingIntent {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (peer != null) i.putExtra("peer", peer)
        return PendingIntent.getActivity(this, peer?.hashCode() ?: 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private suspend fun titleOf(id: String) = core.dao.peer(id)?.title() ?: Ids.short(id)

    private fun notifyMsg(n: Core.Notice) {
        scope.launch {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(n.peer.hashCode(), NotificationCompat.Builder(this@KeychatService, "msg")
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(titleOf(n.peer)).setContentText(n.text)
                .setAutoCancel(true).setContentIntent(openApp(n.peer)).build())
        }
    }

    private fun showIncoming(ui: CallManager.Ui) {
        scope.launch {
            val decline = PendingIntent.getService(this@KeychatService, 7,
                Intent(this@KeychatService, KeychatService::class.java).setAction("decline"),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val open = openApp(ui.peer)
            val person = Person.Builder().setName(titleOf(ui.peer)).build()
            val n = NotificationCompat.Builder(this@KeychatService, "call")
                .setSmallIcon(android.R.drawable.sym_call_incoming)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setOngoing(true)
                .setFullScreenIntent(open, true)
                .setContentIntent(open)
                .setStyle(NotificationCompat.CallStyle.forIncomingCall(person, decline, open))
                .build()
            getSystemService(NotificationManager::class.java).notify(2, n)
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action == Intent.ACTION_BOOT_COMPLETED)
            try { ContextCompat.startForegroundService(c, Intent(c, KeychatService::class.java)) } catch (_: Exception) { }
    }
}
