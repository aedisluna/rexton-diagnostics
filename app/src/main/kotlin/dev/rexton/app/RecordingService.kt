package dev.rexton.app

import android.app.*
import android.Manifest
import android.content.pm.PackageManager
import android.content.*
import android.content.pm.ServiceInfo
import android.os.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class RecordingService : Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val session by lazy { (application as RextonApplication).diagnostics }
    private var epoch=-1L
    private var observer: Job?=null
    private var wakeJob: Job?=null
    private var wakeLock: PowerManager.WakeLock?=null
    private var lastAcquire=0L
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when(intent?.action) {
            ACTION_STOP -> { session.disconnect();stopSelf();return START_NOT_STICKY }
            ACTION_PAUSE -> { session.pausePolling();return START_NOT_STICKY }
            ACTION_START -> epoch=intent.getLongExtra(EXTRA_EPOCH,-1L)
            else -> { stopSelf();return START_NOT_STICKY }
        }
        if(epoch!=session.backgroundRequestId || !session.ui.value.backgroundRequested){stopSelf();return START_NOT_STICKY}
        try {
            val manager=getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,"Диагностическая запись",NotificationManager.IMPORTANCE_LOW).apply{description="Статус фоновой записи и управление соединением"})
            if(Build.VERSION.SDK_INT>=34 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED)throw SecurityException("Требуется разрешение «Устройства поблизости»")
            val notification=notification(session.ui.value)
            if(Build.VERSION.SDK_INT>=29)startForeground(NOTIFICATION,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(NOTIFICATION,notification)
            if(!session.backgroundServiceStarted(epoch)){stopSelf();return START_NOT_STICKY}
            observer?.cancel()
            observer=scope.launch {
                session.ui.map{Triple(it.backgroundRequested,RecordingPolicy.notificationText(it),RecordingPolicy.needsWakeLock(it))}.distinctUntilChanged().collect { (requested,_,_) ->
                    if(!requested || epoch!=session.backgroundRequestId)stopSelf()
                    else {
                        if(Build.VERSION.SDK_INT<33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED)manager.notify(NOTIFICATION,notification(session.ui.value))
                        updateWakeLock()
                    }
                }
            }
            wakeJob?.cancel()
            wakeJob=scope.launch { while(isActive){updateWakeLock();delay(30_000)} }
        } catch(e:Exception) {
            session.backgroundServiceFailed(epoch,"Фоновая запись недоступна: ${e.message ?: e.javaClass.simpleName}")
            stopSelf()
        }
        return START_NOT_STICKY
    }
    private fun notification(s: DiagnosticState): Notification {
        val open=PendingIntent.getActivity(this,1,Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        fun action(name:String,request:Int)=PendingIntent.getService(this,request,Intent(this,RecordingService::class.java).setAction(name),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder=Notification.Builder(this,CHANNEL).setSmallIcon(R.drawable.ic_recording).setContentTitle("Rexton Diagnostics")
            .setContentText(RecordingPolicy.notificationText(s)).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_PRIVATE)
        if(s.polling || s.reconnecting)builder.addAction(Notification.Action.Builder(null,"Пауза опроса",action(ACTION_PAUSE,2)).build())
        builder.addAction(Notification.Action.Builder(null,"Остановить",action(ACTION_STOP,3)).build())
        return builder.build()
    }
    private fun updateWakeLock() {
        if(RecordingPolicy.needsWakeLock(session.ui.value)) {
            val lock=wakeLock ?: getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"RextonDiagnostics:recording").apply { setReferenceCounted(false);wakeLock=this }
            val now=SystemClock.elapsedRealtime()
            if(!lock.isHeld || now-lastAcquire>=5*60_000L){lock.acquire(10*60_000L);lastAcquire=now}
        } else releaseWakeLock()
    }
    private fun releaseWakeLock() { wakeLock?.let { if(it.isHeld)it.release() } }
    override fun onDestroy() {
        scope.cancel();releaseWakeLock();stopForeground(STOP_FOREGROUND_REMOVE)
        session.backgroundServiceStopped(epoch)
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL="diagnostic_recording"
        private const val NOTIFICATION=2701
        private const val EXTRA_EPOCH="background_request_epoch"
        private const val ACTION_START="dev.rexton.app.RECORDING_START"
        private const val ACTION_PAUSE="dev.rexton.app.RECORDING_PAUSE"
        private const val ACTION_STOP="dev.rexton.app.RECORDING_STOP"
        fun start(context: Context,epoch: Long) { context.startForegroundService(Intent(context,RecordingService::class.java).setAction(ACTION_START).putExtra(EXTRA_EPOCH,epoch)) }
        fun stop(context: Context) { context.stopService(Intent(context,RecordingService::class.java)) }
    }
}
