package com.serexe.sarah

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * TEST APK ONLY. Real listener service/KWS JNI/AudioRecord -> real Capture -> same-FGS rearm.
 * Blank Activity-owned RAM VM prevents Vault/Bridge creation and schedule UI reads. A separate
 * RAM VM exercises the production manual API with real Capture and a network-free BridgePort.
 * Custom runner suppresses SarahApplication's unrelated schedule/cache initialization.
 * No acoustic keyword injection, transcription, upload, TTS or phone behavior is claimed.
 */
@RunWith(AndroidJUnit4::class)
class PhoneManualHandoffRuntimeTest {
 private val instrumentation=InstrumentationRegistry.getInstrumentation()
 private val app get()=instrumentation.targetContext.applicationContext as Application
 private fun main(block:()->Unit)=instrumentation.runOnMainSync(block)
 private var timeoutSnapshot:()->String={"snapshot=not-configured"}
 private var firstTimeout=true
 private fun await(label:String,timeout:Long=60_000,predicate:()->Boolean) {
  val end=SystemClock.elapsedRealtime()+timeout
  while(SystemClock.elapsedRealtime()<end) {
   var ready=false;main {ready=predicate()};if(ready) {println("HANDOFF PASS $label at=${SystemClock.elapsedRealtime()}");return}
   Thread.sleep(20)
  }
  var status="";var snapshot=""
  main {
   status=HeySarahListenerService.status.value
   snapshot=runCatching {timeoutSnapshot()}.getOrElse {"snapshotFailure=${it.javaClass.simpleName}"}
  }
  println("HANDOFF ${if(firstTimeout) "FIRST_TIMEOUT" else "CLEANUP_TIMEOUT"} $label; $snapshot")
  firstTimeout=false
  throw AssertionError("Timed out: $label; listener=$status; $snapshot")
 }
 private fun reflected(target:Any?,name:String):Any?=runCatching {
  if(target==null) null else {
   val type=if(target is Class<*>) target else target.javaClass
   val field=type.getDeclaredField(name);field.isAccessible=true
   field.get(if(target is Class<*>) null else target)
  }
 }.getOrNull()
 private fun boundedSnapshot(vm:SarahViewModel?,native:Capture?,wrapper:HeldCleanupCapture?,handoff:VisibleCommandHandoff?,recording:Job?,scope:CoroutineScope):String {
  val service=reflected(HeySarahListenerService::class.java,"instance")
  val session=reflected(service,"session") as? ListenerSession
  val cleanup=reflected(service,"listenerCleanup") as? ListenerCleanup
  val warmup=reflected(service,"modelWarmup") as? ListenerModelWarmup<*>
  val worker=reflected(service,"worker") as? Thread
  val teardown=reflected(service,"teardown") as? ServiceTeardown
  val activeHandoff=reflected(service,"visibleCommand") as? VisibleCommandHandoff
  val owner=reflected(AudioArbiter,"owner")
  val ownerKind=when(owner) {null->"none";is Capture->"Capture";is ListenerSession->"ListenerSession";else->"other"}
  val allowedKeys=setOf("foreground","listener","phase","canCapture","leaseHeld","vmEpoch","leaseEpoch","releaseCount","health","healthCurrent","lastHealthFailure")
  val vmSnapshot=vm?.diagnosticSnapshot(BuildConfig.VERSION_CODE.toLong())?.lines()?.filter {it.substringBefore('=') in allowedKeys}?.joinToString(",") ?: "absent"
  val statusCategory=vm?.ui?.value?.status?.let {when {
   it.startsWith("Recording discarded")->"discarded"
   it.startsWith("Starting microphone")->"startingMic"
   it.startsWith("Microphone recording")->"recording"
   it.startsWith("Recording ended without speech")->"noSpeech"
   it.startsWith("Microphone interrupted")->"interrupted"
   it.startsWith("30-second")->"captureCap"
   it.startsWith("Wake handoff")->"handoffRejected"
   else->"other"
  }} ?: "absent"
  val children=scope.coroutineContext[Job]?.children?.toList().orEmpty()
  return listOf(
   "audioIdle=${AudioArbiter.idle()}","audioOwner=$ownerKind","visible=${HeySarahListenerService.visible}",
   "servicePresent=${service!=null}","serviceClosed=${reflected(service,"closed")}",
   "serviceStopped=${teardown?.stopped}","serviceDestroyed=${teardown?.destroyed}",
   "consentPresent=${(reflected(HeySarahListenerService::class.java,"optedStart") as? Long)?.let {it!=0L}}",
   "listenerCleanup=${cleanup?.complete}","sessionReleased=${session?.released}",
   "workerPresent=${worker!=null}","workerAlive=${worker?.isAlive}","workerState=${worker?.state?.name}",
   "warmPresent=${warmup!=null}","warmComplete=${warmup?.complete}",
   "warmCancelled=${reflected(warmup,"cancelled")}","warmTaken=${reflected(warmup,"taken")}",
   "warmConstructed=${reflected(warmup,"finishedConstruction")}","warmClean=${reflected(warmup,"cleanupSucceeded")}",
   "warmClosing=${reflected(warmup,"closeInProgress")}","warmCloseFailed=${reflected(warmup,"closeFailed")}",
   "nativeRelease=${native?.releaseComplete}","nativeCapped=${native?.capped}","nativeSpeech=${native?.speechDetected}",
   "nativeEndpoint=${native?.endpointReached}","nativeStopping=${reflected(native,"stopping")}","nativeInterrupted=${reflected(native,"interrupted")}",
   "wrapperEntered=${wrapper?.entered?.get()}","wrapperNativeExited=${wrapper?.nativeExited?.get()}",
   "wrapperExited=${wrapper?.wrapperExited?.get()}","wrapperGatePending=${wrapper?.gatePending?.get()}",
   "handoffAck=${handoff?.cleanupComplete}","handoffOwned=${handoff?.owned()}",
   "serviceHandoffAck=${activeHandoff?.cleanupComplete}","serviceHandoffOwned=${activeHandoff?.owned()}",
   "vmStatusCategory=$statusCategory","vmManualPending=${reflected(vm,"manualPending")}",
   "captureJobPresent=${reflected(vm,"captureJob")!=null}","recordingActive=${recording?.isActive}",
   "recordingCancelled=${recording?.isCancelled}","recordingCompleted=${recording?.isCompleted}","scopeActive=${scope.isActive}",
   "childrenActive=${children.count {it.isActive}}","childrenCancelled=${children.count {it.isCancelled}}",
   "vm={$vmSnapshot}").joinToString(";")
 }
 private class Ram(initial:JSONObject=JSONObject()):StateStore {
  private var state=JSONObject(initial.toString())
  override fun load()=JSONObject(state.toString())
  override fun save(value:JSONObject) {state=JSONObject(value.toString())}
  override fun reset() {state=JSONObject()}
 }
 private class NoNetworkWire:BridgePort {
  val submissions=AtomicInteger()
  override fun health()=JSONObject().put("protocol",2).put("ready",true)
  override fun create():String=error("Unexpected create")
  override fun submit(conversation:String,request:String,wav:ByteArray):String {submissions.incrementAndGet();error("Unexpected submit: fixture never speaks or sends")}
  override fun lookup(request:String):JSONObject=error("Unexpected lookup")
  override fun poll(turn:String):JSONObject=error("Unexpected poll")
  override fun cancel(turn:String):JSONObject=error("Unexpected cancel")
  override fun confirm(turn:String,conversation:String,nonce:String,hash:String,accept:Boolean):JSONObject=error("Unexpected confirmation")
  override fun audio(turn:String):ByteArray=error("Unexpected audio")
 }
 private class SyntheticReplyWire:BridgePort {
  val conversation=Identity.new();val turn=Identity.new();var posts=0;var cancels=0
  override fun health()=JSONObject().put("protocol",2).put("ready",true)
  override fun create():String=error("Unexpected create")
  override fun submit(conversation:String,request:String,wav:ByteArray):String {posts++;return turn}
  override fun poll(turn:String)=JSONObject().put("id",this.turn).put("conversation",conversation).put("state","done").put("audio",true).put("detail","Synthetic test reply")
  override fun cancel(turn:String):JSONObject {cancels++;return poll(turn).put("audio",false)}
  override fun audio(turn:String)=Wav.encode(ByteArray(640000)) // 20-second in-memory silence, not TTS.
  override fun lookup(request:String):JSONObject=error("Unexpected lookup")
  override fun confirm(turn:String,conversation:String,nonce:String,hash:String,accept:Boolean):JSONObject=error("Unexpected confirmation")
 }
 private class HeldCleanupCapture(val native:Capture,private val gate:()->CompletableDeferred<Unit>?):AudioCapture {
  val entered=AtomicBoolean();val nativeExited=AtomicBoolean();val wrapperExited=AtomicBoolean();val gatePending=AtomicBoolean()
  override val capped get()=native.capped
  override val speechDetected get()=native.speechDetected
  override val endpointReached get()=native.endpointReached
  override suspend fun record() {
   entered.set(true)
   try {native.record()} finally {
    nativeExited.set(true)
    try {withContext(NonCancellable) {
     val pending=gate();gatePending.set(pending?.isCompleted==false);pending?.await()
    }} finally {gatePending.set(false);wrapperExited.set(true)}
   }
  }
  override fun stop()=native.stop()
  override fun discard()=native.discard()
  override fun finish()=native.finish()
 }
 @Test fun realListenerManualCleanupRearmAndStopWithoutStoredPairing() {
  assertEquals("phone",BuildConfig.FLAVOR);assertEquals(69,BuildConfig.VERSION_CODE)
  assertEquals("Hey Sarah",BuildConfig.WAKE_PHRASE);assertFalse(BuildConfig.LENOVO_NOISE_TRIAL);assertFalse(BuildConfig.CLARIFICATION_FOLLOWUP)
  assertFalse("Custom runner must suppress production state initialization",app is SarahApplication)
  assertEquals("Preexisting listener is protected","off",HeySarahListenerService.status.value)
  assertTrue("Preexisting audio owner is protected",AudioArbiter.idle());assertFalse(OffscreenOwnership.held())
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
  val wire=NoNetworkWire();val ready=AtomicBoolean();val captures=AtomicInteger()
  var held:CompletableDeferred<Unit>?=null;var native:Capture?=null
  var diagnosticWrapper:HeldCleanupCapture?=null;var diagnosticHandoff:VisibleCommandHandoff?=null;var diagnosticRecording:Job?=null
  var primaryFailure:Throwable?=null
  var model:SarahViewModel?=null;var blank:SarahViewModel?=null;var cancellationModel:SarahViewModel?=null
  val playbackAck=CompletableDeferred<Boolean>()
  var scenario:ActivityScenario<MainActivity>?=null;var startedListener=false;var injected=false
  val silence=object:AudioPlayback {override fun play(bytes:ByteArray)=error("Unexpected playback");override fun stop() {}}
  val callbacks=object:Application.ActivityLifecycleCallbacks {
   override fun onActivityPreCreated(activity:Activity,savedInstanceState:Bundle?) {
    if(activity is MainActivity) {
     check(!injected);injected=true
     val vm=SarahViewModel(app,Ram(),{_,_,_->error("Blank UI must not construct Bridge")},{_->error("Blank UI must not capture")},{silence},scope,Dispatchers.IO)
     blank=vm
     // Before MainActivity.onCreate can evaluate its lazy ViewModel delegate.
     val field=MainActivity::class.java.getDeclaredField("vm\$delegate");field.isAccessible=true
     field.set(activity,lazyOf(vm))
    }
   }
   override fun onActivityCreated(a:Activity,b:Bundle?) {}
   override fun onActivityStarted(a:Activity) {}
   override fun onActivityResumed(a:Activity) {}
   override fun onActivityPaused(a:Activity) {}
   override fun onActivityStopped(a:Activity) {}
   override fun onActivitySaveInstanceState(a:Activity,b:Bundle) {}
   override fun onActivityDestroyed(a:Activity) {}
  }
  timeoutSnapshot={boundedSnapshot(cancellationModel ?: model,native,diagnosticWrapper,diagnosticHandoff,diagnosticRecording ?: reflected(model,"captureJob") as? Job,scope)}
  fun captureReady()=if(diagnosticWrapper==null) model?.ui?.value?.status?.startsWith("Microphone recording")==true else ready.get()
  app.registerActivityLifecycleCallbacks(callbacks)
  try {
   scenario=ActivityScenario.launch(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
   assertTrue("Activity VM was replaced before onCreate",injected)
   main {
    assertFalse(blank!!.ui.value.hasConfig)
    HeySarahListenerService.onWake={false} // No accidental keyword may start offscreen/personal work.
    val memory=Ram(JSONObject().put("origin","https://fixture.invalid").put("token","test-only-ephemeral-placeholder".repeat(2)).put("conversation",Identity.new()).put("phase","ready"))
    model=SarahViewModel(app,memory,{_,_,_->wire},{_->
     captures.incrementAndGet();ready.set(false);diagnosticRecording=null
     val capture=Capture(app,{scope.launch {model?.routeInterrupted()}},true)
     capture.eligibility={HeySarahListenerService.visible && AudioEligibility.allowed(app,false) &&
      (HeySarahListenerService.status.value=="off" || HeySarahListenerService.visibleHandoff()?.owned()==true)}
     capture.onMicReady={ready.set(true)};native=capture
     // Exercise unwrapped production Capture (including eligibility + release ACK)
     // normally. The wrapper exists only for the intentionally held-ACK scenario.
     diagnosticWrapper=if(held!=null) HeldCleanupCapture(capture) {held} else null
     diagnosticWrapper ?: capture
    },{silence},scope,Dispatchers.IO,{wake->AudioEligibility.allowed(app,wake)},
     beforePlayback={HeySarahListenerService.awaitIdle()},abortWindow={HeySarahListenerService.stop(app)},awaitPollSlot={})
    model!!.onForeground()
   }
   await("RAM model authenticated without real bridge") {model!!.ui.value.canCapture && HeySarahListenerService.visible}
   // OFF remains OFF after real command recorder release and Discard before speech.
   main {model!!.startCapture()}
   await("off native capture ready") {model!!.ui.value.phase=="recording" && captureReady() && !AudioArbiter.idle()}
   main {diagnosticRecording=reflected(model,"captureJob") as? Job;model!!.discard()}
   await("off capture cleanup acknowledged") {native!!.releaseComplete && AudioArbiter.idle() && HeySarahListenerService.status.value=="off"}
   assertEquals(0,wire.submissions.get())
   // Real KWS recorder/engine are armed. A tap releases both before real command capture.
   main {startedListener=true;HeySarahListenerService.start(app,true)}
   await("first native wake listener ready") {HeySarahListenerService.status.value=="Wake listening" && HeySarahListenerService.cleanupSnapshot().first==false && !AudioArbiter.idle()}
   var serviceIdentity:Any?=null
   fun instance():Any? {val f=HeySarahListenerService::class.java.getDeclaredField("instance");f.isAccessible=true;return f.get(null)}
   main {serviceIdentity=instance();model!!.startCapture();model!!.startCapture()}
   await("on listener native cleanup precedes manual recording") {model!!.ui.value.phase=="recording" && captureReady() && HeySarahListenerService.cleanupSnapshot().first==true && !AudioArbiter.idle()}
   assertEquals(2,captures.get());assertEquals(0,wire.submissions.get())
   main {
    assertSame(serviceIdentity,instance());diagnosticHandoff=HeySarahListenerService.visibleHandoff();diagnosticRecording=reflected(model,"captureJob") as? Job
    println("HANDOFF BEFORE_DISCARD at=${SystemClock.elapsedRealtime()}; ${timeoutSnapshot()}")
    model!!.discard()
    println("HANDOFF AFTER_DISCARD at=${SystemClock.elapsedRealtime()}; ${timeoutSnapshot()}")
   }
   await("discard rearmed same FGS after native command cleanup") {native!!.releaseComplete && HeySarahListenerService.status.value=="Wake listening" && HeySarahListenerService.cleanupSnapshot().first==false}
   main {assertSame(serviceIdentity,instance())}
   // Stop during a deliberately held coroutine cleanup ACK must defeat the late resume.
   held=CompletableDeferred()
   main {model!!.startCapture()}
   await("second on manual native capture ready") {model!!.ui.value.phase=="recording" && captureReady() && HeySarahListenerService.cleanupSnapshot().first==true}
   var stale:VisibleCommandHandoff?=null
   main {stale=HeySarahListenerService.visibleHandoff();diagnosticHandoff=stale;diagnosticRecording=reflected(model,"captureJob") as? Job;model!!.discard()}
   await("real capture released while command ACK intentionally pending") {native!!.releaseComplete && AudioArbiter.idle() && stale?.cleanupComplete==false && HeySarahListenerService.status.value!="Wake listening"}
   main {HeySarahListenerService.stop(app);held!!.complete(Unit)}
   await("Stop wins over delayed command cleanup") {HeySarahListenerService.status.value=="off" && AudioArbiter.idle() && stale?.cleanupComplete==true}
   main {stale!!.complete(true)}
   Thread.sleep(300)
   main {assertEquals("off",HeySarahListenerService.status.value);assertTrue(AudioArbiter.idle())}
   assertEquals(3,captures.get());assertEquals(0,wire.submissions.get());assertFalse(OffscreenOwnership.held())
   // Actual service-stage cancellation and native Playback ACK, using only RAM/fake wire.
   // Injected speech is transport/control coverage, not AudioRecord speech or a live submit.
   val replyWire=SyntheticReplyWire();val syntheticEndpoint=CompletableDeferred<Unit>()
   val syntheticMic=object:AudioCapture {
    override val capped=false
    override val speechDetected=true
    override val endpointReached=true
    override suspend fun record() {syntheticEndpoint.await()}
    override fun stop() {syntheticEndpoint.complete(Unit)}
    override fun discard() {syntheticEndpoint.complete(Unit)}
    override fun finish()=Wav.encode(ByteArray(8000))
   }
   main {
    val ram=Ram(JSONObject().put("origin","https://fixture.invalid").put("token","test-only-ephemeral-placeholder".repeat(2)).put("conversation",replyWire.conversation).put("phase","ready"))
    cancellationModel=SarahViewModel(app,ram,{_,_,_->replyWire},{syntheticMic},{done->Playback(app,done)},scope,Dispatchers.IO,
     {wake->AudioEligibility.allowed(app,wake)},beforePlayback={HeySarahListenerService.awaitIdle()},
     abortWindow={HeySarahListenerService.stop(app)},awaitPollSlot={},releasePlayback={p->
      assertTrue("Native playback release must succeed",(p as Playback).stopAndAwait())
      playbackAck.await()
     })
    cancellationModel!!.onForeground()
   }
   await("synthetic cancel model authenticated") {cancellationModel!!.ui.value.canCapture}
   main {HeySarahListenerService.start(app,true)}
   await("cancel scenario real listener ready") {HeySarahListenerService.status.value=="Wake listening"}
   main {cancellationModel!!.startCapture()}
   await("cancel scenario listener cleanup acknowledged") {cancellationModel!!.ui.value.phase=="recording" && HeySarahListenerService.cleanupSnapshot().first==true}
   main {syntheticEndpoint.complete(Unit)}
   await("synthetic reply native playback active") {cancellationModel!!.ui.value.phase=="playing" && !AudioArbiter.idle()}
   var cancelling:VisibleCommandHandoff?=null
   main {cancelling=HeySarahListenerService.visibleHandoff();diagnosticHandoff=cancelling;cancellationModel!!.cancelTurn()}
   await("real service accepts bounded cancelling stage while native ACK pending") {
    cancellationModel!!.ui.value.phase=="cancelling" && HeySarahListenerService.status.value=="cancelling" &&
     cancelling?.cleanupComplete==false && AudioArbiter.idle()
   }
   main {playbackAck.complete(true)}
   await("fast terminal cancel rearmed only after playback ACK") {HeySarahListenerService.status.value=="Wake listening" && cancelling?.cleanupComplete==true}
   assertEquals(1,replyWire.posts);assertEquals(1,replyWire.cancels)
   main {HeySarahListenerService.stop(app)}
   await("cancel scenario explicitly stopped") {HeySarahListenerService.status.value=="off" && AudioArbiter.idle()}
   println("HANDOFF PASS runtime complete; native captures=3; real network requests=0; synthetic submit=1; synthetic cancel=1; listener off")
  } catch(primary:Throwable) {
   primaryFailure=primary
   runCatching {main {println("HANDOFF PRIMARY_FAILURE category=${primary.javaClass.simpleName}; ${timeoutSnapshot()}")}}
    .onFailure {primary.addSuppressed(it)}
   throw primary
  } finally {
   var cleanupFailure:Throwable?=null
   fun cleanup(label:String,action:()->Unit) {
    try {action()} catch(failure:Throwable) {
     println("HANDOFF CLEANUP_FAILURE step=$label category=${failure.javaClass.simpleName}")
     val original=primaryFailure ?: cleanupFailure
     if(original!=null) original.addSuppressed(failure) else cleanupFailure=failure
    }
   }
   cleanup("release-test-gates") {held?.complete(Unit);playbackAck.complete(false)}
   cleanup("stop-owned-work") {main {cancellationModel?.onBackground();model?.onBackground();if(startedListener) HeySarahListenerService.stop(app);HeySarahListenerService.onWake=null}}
   cleanup("native-release") {if(startedListener) await("finally listener and native audio released",30_000) {HeySarahListenerService.status.value=="off" && AudioArbiter.idle()}}
   cleanup("activity") {scenario?.close()}
   cleanup("callbacks") {app.unregisterActivityLifecycleCallbacks(callbacks)}
   cleanup("scope") {scope.cancel()}
   if(primaryFailure==null) cleanupFailure?.let {throw it}
  }
 }
}
