package com.serexe.sarah

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.app.role.RoleManager
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.*
import android.os.*
import kotlinx.coroutines.flow.MutableStateFlow

// Drain available PCM promptly; idle reads still back off to avoid a busy loop.
internal fun wakeReadDelayMs(samplesRead:Int):Long=if(samplesRead==0) 20L else 0L

/** Explicit foreground consent starts a persistent local-only microphone FGS.
 * Locked/offscreen hits notify; only visible unlocked hits hand off after microphone release.
 */
class HeySarahListenerService:Service() {
 private var session=ListenerSession()
 private val gate get()=session.gate
 private val main=Handler(Looper.getMainLooper())
 private var worker:Thread?=null
 private val listenerCleanup=ListenerCleanup()
 private var window:ListenerWindow?=null
 private var wakeLock:PowerManager.WakeLock?=null
 @Volatile private var command:OffscreenCommand?=null
 private var visibleCommand:VisibleCommandHandoff?=null
 private val manualHandoff=ManualListenerHandoff()
 private fun beginManual(callback:(VisibleCommandHandoff?)->Boolean):Boolean {
  if(!manualWakeSwitching() || !visible || status.value!="Wake listening" || closed || teardown.stopped || teardown.destroyed ||
   current!==session || !safe() || !AudioEligibility.allowed(this,false) ||
   window?.valid(SystemClock.elapsedRealtime())!=true) return false
  return manualHandoff.request(callback) {gate.hit()}.also {if(it) stage("handing-off")}
 }
 @Volatile private var modelWarmup:ListenerModelWarmup<HeySarahKeywordEngine>?=null
 private var foregroundNotification:Notification?=null
 private var closed=false
 private val teardown=ServiceTeardown(
  {session.stopListening();manualHandoff.cancel();command?.stop();visibleCommand?.stop();modelWarmup?.cancel()},
  {worker==null && listenerCleanup.complete && session.released && modelWarmup?.complete!=false && command?.cleanupComplete!=false && (visibleCommand==null || (visibleCommand?.cleanupComplete==true && AudioArbiter.idle()))},
  {stopForeground(STOP_FOREGROUND_REMOVE);stopSelf()})
 private fun requestStop() {
  teardown.stop() // synchronous invalidation; no framework stopService
  main.post {
   // Pending/cold STOP has no native work. Never infer this from a failed/dead worker:
   // begin() makes complete=false before the worker can acquire anything.
   if(worker==null && listenerCleanup.complete && !session.released) complete() else finishService()
  }
 }

 private val interruptions=object:BroadcastReceiver() {
  override fun onReceive(context:Context?,intent:Intent?) {
   if(intent?.action==AudioManager.ACTION_AUDIO_BECOMING_NOISY) session.stopListening()
  }
 }
 private val audio by lazy {getSystemService(AudioManager::class.java)}
 override fun onBind(intent:Intent?) : IBinder? = null
 override fun onCreate() {
  super.onCreate();current?.let {session=it};instance=this
  registerReceiver(interruptions,IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
 }
 private fun safe():Boolean = try {
  checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED &&
   NotificationAvailability.allowed(this) &&

   AssistantWakePolicy.roleSatisfied(this) &&
   audio.mode==AudioManager.MODE_NORMAL && !audio.isMicrophoneMute && !audio.isMusicActive
 } catch (_:Exception) {false}
 override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
  if(intent?.action==STOP) {stop(this);return START_NOT_STICKY}
  if(intent?.action!=START || !permit || worker!=null) {if(worker==null && command==null) {session.stopListening();complete()};return START_NOT_STICKY}
  permit=false
  session=current ?: run {stopSelf();return START_NOT_STICKY}
  window=ListenerWindow(optedStart,persistent=true)
  val nm=getSystemService(NotificationManager::class.java)
  nm.createNotificationChannel(NotificationChannel(CHANNEL,"${WakePhrase.display} microphone",NotificationManager.IMPORTANCE_LOW))
  if(!session.gate.listening(true) || !safe()) {session.stopListening();complete();return START_NOT_STICKY}
  val stop=PendingIntent.getService(this,1,Intent(this,HeySarahListenerService::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
  val open=PendingIntent.getActivity(this,2,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
  val n=Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
   .setContentTitle("${WakePhrase.display} · microphone starting").setContentText("Starting · Stop anytime")
   .setVisibility(Notification.VISIBILITY_PUBLIC).setContentIntent(open).setOngoing(true).addAction(Notification.Action.Builder(null,"Stop",stop).build()).build()
  foregroundNotification=n
  try {
   if(Build.VERSION.SDK_INT>=30) startForeground(71,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(71,n)
   // Explicit opt-in retains CPU for local detection until Stop or fail-closed teardown.
   // Do not restart a microphone FGS from background if the OS destroys this owner.
   wakeLock=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"sarah:local-keyword").also {it.acquire()}
   listenerCleanup.begin()
   worker=Thread({listen()},"sarah-local-keyword").also {it.start()}
  } catch (_:Exception) {session.stopListening();complete()}
  return START_NOT_STICKY
 }
 @SuppressLint("MissingPermission")
 private fun listen() {
  val diagnostic=WakeCaptureDiagnostics()
  var recorder:AudioRecord?=null
  var noise:RecorderEffect?=null
  var engine:HeySarahKeywordEngine?=null
  var focus:AudioFocusRequest?=null
  var failure:Exception?=null
  var modelArmed=false
  var startAttempted=false
  var routesAttempted=false
  var recordingCallbackAttempted=false

  val silenced=object:AudioManager.AudioRecordingCallback() {
   override fun onRecordingConfigChanged(configs:MutableList<AudioRecordingConfiguration>) {
    val session=recorder?.audioSessionId ?: return
    if(Build.VERSION.SDK_INT>=29 && configs.any {it.clientAudioSessionId==session && it.isClientSilenced}) this@HeySarahListenerService.session.stopListening()
   }
  }
  val routes=object:AudioDeviceCallback() {
   override fun onAudioDevicesRemoved(devices:Array<out AudioDeviceInfo>) {if(devices.isNotEmpty()) session.stopListening()}
  }
  try {
   check(safe())
   diagnostic.phase("audio-focus")
   var phaseAt=SystemClock.elapsedRealtime()
   routesAttempted=true
   audio.registerAudioDeviceCallback(routes,main)
   val request=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
    .setOnAudioFocusChangeListener({session.onAudioFocusChange(it)},main).build()
   focus=request
   check(audio.requestAudioFocus(request)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
   diagnostic.duration("focusMs",SystemClock.elapsedRealtime()-phaseAt)
   val min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT)
   check(min>0)
   diagnostic.phase("recorder-create")
   phaseAt=SystemClock.elapsedRealtime()
   val r=listenerCleanup.construct {AudioRecord(MediaRecorder.AudioSource.MIC,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,maxOf(min,4096))}
   recorder=r;check(r.state==AudioRecord.STATE_INITIALIZED)
   noise=FlavorRecorderEffects.attach(r.audioSessionId,"wake")
   diagnostic.duration("recorderMs",SystemClock.elapsedRealtime()-phaseAt)
   recordingCallbackAttempted=true
   audio.registerAudioRecordingCallback(silenced,main)
   diagnostic.phase("model-create")
   phaseAt=SystemClock.elapsedRealtime()
   // Model may have loaded during preceding command; only this worker feeds it.
   val prewarmed=modelWarmup
   val e=if(prewarmed!=null) checkNotNull(prewarmed.take()) {"Model warmup cancelled"}
    else listenerCleanup.construct {HeySarahKeywordEngine(assets)}
   engine=e
   diagnostic.duration("modelMs",SystemClock.elapsedRealtime()-phaseAt)
   prewarmed?.durationMs?.let {diagnostic.duration("warmupMs",it)}
   phaseAt=SystemClock.elapsedRealtime()
   e.arm() // JNI stream recreation outside stop/native-start ownership lock.
   diagnostic.duration("armMs",SystemClock.elapsedRealtime()-phaseAt)
   modelArmed=true
   diagnostic.phase("record-start")
   phaseAt=SystemClock.elapsedRealtime()
   check(session.nativeStart.start({gate.listening(safe()) && window?.valid(SystemClock.elapsedRealtime())==true}) {startAttempted=true;r.startRecording()})
   check(r.recordingState==AudioRecord.RECORDSTATE_RECORDING)
   diagnostic.duration("recordStartMs",SystemClock.elapsedRealtime()-phaseAt)
   diagnostic.recordingStarted()
   val owner=session
   check(owner.gate.publishReady(modelArmed,r.recordingState==AudioRecord.RECORDSTATE_RECORDING,{
    current===owner && session===owner && !closed && !teardown.stopped && !teardown.destroyed &&
     !listenerCleanup.complete && window?.valid(SystemClock.elapsedRealtime())==true && safe() &&
     NotificationAvailability.allowed(this)
   }, {stage("listening")}))
   val chunk=ShortArray(320)

   diagnostic.phase("read")
   while(gate.listening(safe()) && window?.valid(SystemClock.elapsedRealtime())==true) {
    val n=r.read(chunk,0,chunk.size,AudioRecord.READ_NON_BLOCKING)
    check(n>=0)
    if(n>0 && gate.listening(safe())) {
     diagnostic.samples(chunk,n)
     diagnostic.phase("model-feed")
     val hit=e.acceptPcm16(chunk,n)
     diagnostic.fedModel()
     if(hit) {diagnostic.hit();if(gate.hit()) stage("hit");break}
     diagnostic.phase("read")
    }
    val delay=wakeReadDelayMs(n)
    if(delay>0) Thread.sleep(delay)
   }
  } catch (e:Exception) {failure=e;session.stopListening()}
  finally {
   diagnostic.finish(failure)
   val released=listenerCleanup.finish(
    if(startAttempted) ({recorder!!.stop()}) else null,
    recorder?.let {r -> {val effectReleased=noise?.close()!=false;r.release();check(effectReleased) {"Noise suppression cleanup failed"}}},
    engine?.let {e -> {e.close()}},
    if(recordingCallbackAttempted) ({audio.unregisterAudioRecordingCallback(silenced)}) else null,
    if(routesAttempted) ({audio.unregisterAudioDeviceCallback(routes)}) else null,
    focus?.let {request -> {check(audio.abandonAudioFocusRequest(request)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED)}})
   // Never put diagnostic I/O ahead of recorder/native cleanup.
   runCatching {diagnostic.persist(this)}
   if(!released) session.stopListening()
   main.post {
    // Recorder/native release precedes command callback; late Stop/background invalidates wake.
    complete()
   }
  }
 }
 private fun complete() {
  var dispatched=false
  session.releaseAfter({
   listenerCleanup.complete
  }, {safe() && window?.valid(SystemClock.elapsedRealtime())==true}, {
   dispatched=true
   if(manualHandoff.pending) {
    val handed=manualHandoff.dispatch(listenerCleanup.complete && session.released,
     visible && getSystemService(PowerManager::class.java).isInteractive && AudioEligibility.allowed(this,false)) {
      prepareNextModel();newVisibleHandoff(manual=true)
     }
    if(!handed) finishService()
   } else if(visible && getSystemService(PowerManager::class.java).isInteractive) {
    prepareNextModel()
    newVisibleHandoff(manual=false)
    val handed=AudioEligibility.allowed(this,true) && runCatching {onWake?.invoke()==true}.getOrDefault(false)
    if(!handed) {visibleCommand=null;stage("fallback");notifyWake();finishService()}
   } else if(AudioEligibility.allowed(this,true) && current===session && window?.valid(SystemClock.elapsedRealtime())==true) {
    prepareNextModel()
    lateinit var completion:ServiceCommandCompletion
    // Fresh finite command budget, independent of the persistent listener opt-in.
    val owner=OffscreenCommand(this,ListenerWindow(SystemClock.elapsedRealtime(),persistent=false),
     {current===session && !teardown.stopped && !teardown.destroyed && status.value!="off"}, {stage(it)}, {completion.complete()})
    completion=ServiceCommandCompletion(
     {command===owner && listenerCleanup.complete && session.released && owner.cleanupComplete && !OffscreenOwnership.held()},
     {ServiceRearmPolicy.allowed(current===session && !closed,teardown.stopped,teardown.destroyed,
      optedStart,SystemClock.elapsedRealtime(),safe(),AudioEligibility.allowed(this,true),owner.rearmAllowed,persistent=true)},
     {rearmAfterCommand()}, {finishService()})
    command=owner
    if(!owner.start()) {stage("fallback");notifyWake();finishService()}
   } else {
    stage("locked");notifyWake()
    // Locked wake never records a command. Continue only local keyword capture
    // under this same explicitly opted-in FGS after native listener release.
    val isDeviceLocked=getSystemService(KeyguardManager::class.java)?.isDeviceLocked==true
    if(!(isDeviceLocked && current===session && !closed && !teardown.stopped && !teardown.destroyed &&
      window?.valid(SystemClock.elapsedRealtime())==true && safe() && AudioArbiter.idle() && rearmAfterCommand())) finishService()
   }
  }, {worker=null;stage("released")}).also {released ->
   if(!released) {manualHandoff.cancel();stage("cleanup-failed");return}
  }
  if(!dispatched) {manualHandoff.cancel();finishService()}
 }
 private fun newVisibleHandoff(manual:Boolean):VisibleCommandHandoff {
  val listenerOwner=session
  var resolved=false
  lateinit var handoff:VisibleCommandHandoff
  val completion=ServiceCommandCompletion(
   {handoff.cleanupComplete && listenerCleanup.complete && listenerOwner.released && AudioArbiter.idle() && !OffscreenOwnership.held()},
   {ServiceRearmPolicy.allowed(current===listenerOwner && session===listenerOwner && !closed,
    teardown.stopped,teardown.destroyed,optedStart,SystemClock.elapsedRealtime(),safe(),
    AudioEligibility.allowed(this,true) && (!manual || visible),resolved,persistent=true)},
   {visibleCommand=null;rearmAfterCommand()}, {finishService()})
  handoff=VisibleCommandHandoff(
   {visibleCommand===handoff && current===listenerOwner && !closed && !teardown.stopped && !teardown.destroyed &&
    window?.valid(SystemClock.elapsedRealtime())==true},
   {resolved=it;completion.complete()})
  visibleCommand=handoff
  return handoff
 }
 private fun prepareNextModel() {
  // No mic/lease. Construction overlaps request/playback only after prior native
  // listener cleanup ACK. Stop closes unused model before service-off.
  val owner=session
  val warm=ListenerModelWarmup({HeySarahKeywordEngine(assets)}) {
   main.post {if(session===owner && (teardown.stopped || teardown.destroyed ||
    (visibleCommand==null && command==null))) finishService()}
  }
  modelWarmup=warm
  if(!warm.start()) modelWarmup=null // no constructor ran; cold path remains safe
 }
 private fun rearmAfterCommand():Boolean {
  // Same still-running microphone FGS; never cold-start from background, renew consent,
  // or extend opt-in. Command completion already acknowledged native cleanup.
  val thread=try {Thread({listen()},"sarah-local-keyword")} catch (_:Exception) {return false}
  val next=ListenerSession()
  if(!AudioArbiter.acquire(next)) return false
  if(!next.gate.start(true)) {AudioArbiter.release(next);return false}
  command=null;session=next;current=next
  listenerCleanup.begin()
  worker=thread
  return try {stage("starting");thread.start();true} catch (_:Exception) {
   next.stopListening()
   // Only a never-started thread proves no recorder/JNI acquisition. Otherwise
   // keep ownership until the real worker's finally acknowledges native release.
   if(thread.state==Thread.State.NEW) {
    worker=null;listenerCleanup.finish(null,null,null,null,null,null)
    next.releaseAfter({listenerCleanup.complete},{false},{})
   }
   false
  }
 }
 private fun stage(label:String) {
  if(closed || teardown.destroyed || current!==session) return
  if(label!="stopped" && !NotificationAvailability.allowed(this)) {
   if(label=="listening") main.post {stop(this)} else stop(this)
   return
  }
  StageTrail.write(this,label)
  status.value=if(label=="listening") "Wake listening" else label
  // Notification contains stage category, never command text, transcript, or token.
  if(foregroundNotification!=null && status.value!="off") {
   val stop=PendingIntent.getService(this,1,Intent(this,HeySarahListenerService::class.java).setAction(STOP),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
   try {getSystemService(NotificationManager::class.java).notify(71,Notification.Builder(this,CHANNEL)
    .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("${WakePhrase.display} · microphone active")
    .setContentText(if(label=="listening") "Persistent listening · Stop anytime" else "Stage: $label · Stop anytime").setVisibility(Notification.VISIBILITY_PUBLIC)
    .setOngoing(true).addAction(Notification.Action.Builder(null,"Stop",stop).build()).build())} catch (_:Exception) {
    if(label=="listening") main.post {stop(this)} else stop(this)
   }
  }
 }
 private fun finishService() {
  if(closed) return
  modelWarmup?.cancel() // close unused native model; taken model belongs to listener finally
  // Neither a dead listener worker nor cancellation is a native listener/command cleanup ACK.
  if(!teardown.finish()) return
  closed=true
  command?.stop();command=null

  runCatching {wakeLock?.let {if(it.isHeld) it.release()}};wakeLock=null
  if(current===session) current=null
  if(instance===this) instance=null
  optedStart=0;status.value="off"
 }
 private fun notifyWake() {
  // No background activity launch or command submission.
  val open=PendingIntent.getActivity(this,3,Intent(this,MainActivity::class.java).setAction(Intent.ACTION_ASSIST),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
  getSystemService(NotificationManager::class.java).notify(72,Notification.Builder(this,CHANNEL)
   .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentTitle("${WakePhrase.display} heard")
   .setContentText("Unlock and open Sarah, then tap to talk. No locked-screen auto-recording.")
   .setVisibility(Notification.VISIBILITY_PUBLIC).setContentIntent(open).setAutoCancel(true)
   .setTimeoutAfter(120000).addAction(Notification.Action.Builder(null,"Open Sarah",open).build()).build())
 }
 override fun onTaskRemoved(rootIntent:Intent?) {
  // Recent-card removal is not explicit Stop. Started microphone FGS owns opt-in.
  super.onTaskRemoved(rootIntent)
 }
 override fun onDestroy() {
  // Android may already have removed FGS. This cannot wait for, or veto, OS destruction.
  teardown.destroyed()
  runCatching {wakeLock?.let {if(it.isHeld) it.release()}};wakeLock=null
  runCatching {unregisterReceiver(interruptions)}
  if(!closed) {status.value="destroyed-cleanup-pending";finishService()}
  if(instance===this) instance=null
  super.onDestroy()
 }
 companion object {
  // Read-only same-process cleanup evidence; null means no live service, not ACK true.
  internal fun requestManual(callback:(VisibleCommandHandoff?)->Boolean):Boolean=instance?.beginManual(callback)==true
  internal fun visibleStage(handoff:VisibleCommandHandoff,label:String) {
   instance?.let {if(it.visibleCommand===handoff && handoff.owned()) it.stage(label)}
  }
  internal fun visibleHandoff():VisibleCommandHandoff?=instance?.visibleCommand?.takeIf {it.owned()}
  internal fun cleanupSnapshot():Pair<Boolean?,Boolean?> = instance?.let {
   (it.listenerCleanup.complete && it.session.released) to it.command?.cleanupComplete
  } ?: (null to null)
  private const val START="com.serexe.sarah.LISTEN_ONCE"
  private const val STOP="com.serexe.sarah.STOP_LISTENER"
  private const val CHANNEL="sarah-local-microphone"
  val status=MutableStateFlow("off")
  @Volatile var visible=false
  @Volatile var onWake:(()->Boolean)?=null // installed only by resumed Activity
  @Volatile private var optedStart=0L

  @Volatile private var permit=false
  @Volatile private var current:ListenerSession?=null
  @Volatile private var instance:HeySarahListenerService?=null
  @Synchronized fun start(context:Context,foregroundReady:Boolean,rearm:Boolean=false) {
   if(!visible || !foregroundReady || !AudioEligibility.allowed(context,true) || status.value!="off") return
   val now=SystemClock.elapsedRealtime()
   if(rearm && (optedStart==0L || !ListenerWindow(optedStart,persistent=true).valid(now))) return
   if(!rearm) optedStart=now
   context.getSystemService(NotificationManager::class.java).cancel(72)
   val next=ListenerSession()
   if(!AudioArbiter.acquire(next)) return
   next.gate.start(true);current=next;permit=true;status.value="starting";StageTrail.write(context,"starting")
   try {context.startForegroundService(Intent(context,HeySarahListenerService::class.java).setAction(START))}
   catch (_:Exception) {permit=false;next.cancelBefore {};AudioArbiter.release(next);current=null;optedStart=0;status.value="off"}
  }
  fun stop(context:Context) {
   permit=false;optedStart=0
   current?.stopListening()
   if(current!=null) status.value="stopping"
   instance?.requestStop() // existing owner only: never cold-start a service to stop it
   StageTrail.write(context,"stopped")
  }
  suspend fun cancelAndAwait(context:Context) {
   stop(context)
   kotlinx.coroutines.withTimeout(3000) {while(!AudioArbiter.idle()) kotlinx.coroutines.delay(10)}
  }
  suspend fun awaitIdle() {
   kotlinx.coroutines.withTimeout(3000) {while(!AudioArbiter.idle()) kotlinx.coroutines.delay(10)}
  }
 }
}
