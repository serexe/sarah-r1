package com.serexe.sarah

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Build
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
 * TEST APK ONLY. Real Capture/Playback/KWS/AudioRecord, blank pre-onCreate Activity VM,
 * separate RAM-authenticated command VM. No Vault/Bridge/schedule/private-state reads.
 * No keyword injection, real upload, backend answer or acoustic clarification proof.
 */
@RunWith(AndroidJUnit4::class)
class LenovoCoreRuntimeTest {
 private val instrumentation=InstrumentationRegistry.getInstrumentation()
 private val app get()=instrumentation.targetContext.applicationContext as Application
 private fun main(block:()->Unit)=instrumentation.runOnMainSync(block)
 private fun reflected(target:Any?,name:String):Any?=runCatching {
  if(target==null) null else {
   val type=if(target is Class<*>) target else target.javaClass
   val field=type.getDeclaredField(name);field.isAccessible=true
   field.get(if(target is Class<*>) null else target)
  }
 }.getOrNull()
 private fun instance():Any?=reflected(HeySarahListenerService::class.java,"instance")
 private var snapshot:()->String={"snapshot=not-configured"}
 private var firstTimeout=true
 private fun await(label:String,timeout:Long=60_000,predicate:()->Boolean) {
  val end=SystemClock.elapsedRealtime()+timeout
  while(SystemClock.elapsedRealtime()<end) {
   var ready=false;main {ready=predicate()}
   if(ready) {println("LENOVO_CORE PASS $label");return}
   Thread.sleep(20)
  }
  var diagnostic=""
  main {diagnostic=runCatching {snapshot()}.getOrElse {"snapshotFailure=${it.javaClass.simpleName}"}}
  println("LENOVO_CORE ${if(firstTimeout) "FIRST_TIMEOUT" else "CLEANUP_TIMEOUT"} $label; $diagnostic")
  firstTimeout=false
  throw AssertionError("Timed out: $label; $diagnostic")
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
  override fun submit(conversation:String,request:String,wav:ByteArray):String {submissions.incrementAndGet();error("Unexpected submit")}
  override fun lookup(request:String):JSONObject=error("Unexpected lookup")
  override fun poll(turn:String):JSONObject=error("Unexpected poll")
  override fun cancel(turn:String):JSONObject=error("Unexpected cancel")
  override fun confirm(turn:String,conversation:String,nonce:String,hash:String,accept:Boolean):JSONObject=error("Unexpected confirmation")
  override fun audio(turn:String):ByteArray=error("Unexpected audio")
 }
 @Test fun realLenovoCapturePlaybackAndNovaListenerRejectManualTakeoverWithoutStoredPairing() {
  assertTrue("Pre-onCreate isolation needs API 29+",Build.VERSION.SDK_INT>=29)
  assertEquals("lenovo",BuildConfig.FLAVOR);assertEquals(70,BuildConfig.VERSION_CODE)
  assertEquals("Nova",BuildConfig.WAKE_PHRASE);assertEquals("NOVA",BuildConfig.WAKE_RESULT_ALIAS)
  assertEquals(.24f,BuildConfig.WAKE_KEYWORD_THRESHOLD,0f)
  assertTrue(BuildConfig.CLARIFICATION_FOLLOWUP);assertTrue(BuildConfig.LENOVO_NOISE_TRIAL)
  assertFalse(manualWakeSwitching());assertFalse(app is SarahApplication)
  assertEquals("Preexisting listener is protected","off",HeySarahListenerService.status.value)
  assertNull("Preexisting service is protected",instance())
  assertTrue("Preexisting audio owner is protected",AudioArbiter.idle());assertFalse(OffscreenOwnership.held())
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
  val wire=NoNetworkWire();val captures=AtomicInteger();val playbackStarted=AtomicBoolean()
  var native:Capture?=null;var model:SarahViewModel?=null;var blank:SarahViewModel?=null
  var playback:Playback?=null;var playbackJob:Job?=null
  var scenario:ActivityScenario<MainActivity>?=null
  var startedListener=false;var injected=false;var callbacksRegistered=false;var primaryFailure:Throwable?=null
  val silence=object:AudioPlayback {override fun play(bytes:ByteArray)=error("Unexpected VM playback");override fun stop() {}}
  val callbacks=object:Application.ActivityLifecycleCallbacks {
   override fun onActivityPreCreated(activity:Activity,savedInstanceState:Bundle?) {
    if(activity is MainActivity) {
     check(!injected);injected=true
     val vm=SarahViewModel(app,Ram(),{_,_,_->error("Blank UI must not construct Bridge")},{_->error("Blank UI must not capture")},{silence},scope,Dispatchers.IO)
     blank=vm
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
  snapshot={
   val service=instance()
   val session=reflected(service,"session") as? ListenerSession
   val cleanup=reflected(service,"listenerCleanup") as? ListenerCleanup
   val teardown=reflected(service,"teardown") as? ServiceTeardown
   val owner=reflected(AudioArbiter,"owner")
   val ownerKind=when(owner) {null->"none";is Capture->"Capture";is ListenerSession->"ListenerSession";else->"other"}
   val phase=model?.ui?.value?.phase?.takeIf {it in setOf("ready","recording","done","error","uncertain","cancelled")} ?: "other"
   listOf("listener=${HeySarahListenerService.status.value}","servicePresent=${service!=null}",
    "serviceStopped=${teardown?.stopped}","serviceDestroyed=${teardown?.destroyed}",
    "listenerCleanup=${cleanup?.complete}","sessionReleased=${session?.released}",
    "audioIdle=${AudioArbiter.idle()}","audioOwner=$ownerKind","offscreenHeld=${OffscreenOwnership.held()}",
    "nativeRelease=${native?.releaseComplete}","captures=${captures.get()}","phase=$phase",
    "playbackStarted=${playbackStarted.get()}","playbackJobCompleted=${playbackJob?.isCompleted}",
    "scopeActive=${scope.isActive}").joinToString(";")
  }
  try {
   app.registerActivityLifecycleCallbacks(callbacks);callbacksRegistered=true
   scenario=ActivityScenario.launch(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
   assertTrue("Activity VM replaced before onCreate",injected)
   main {
    assertFalse(blank!!.ui.value.hasConfig)
    // Exactly like PHONE: accidental KWS detection cannot open offscreen/personal work.
    HeySarahListenerService.onWake={false}
    val ram=Ram(JSONObject().put("origin","https://fixture.invalid").put("token","test-only-ephemeral-placeholder".repeat(2)).put("conversation",Identity.new()).put("phase","ready"))
    model=SarahViewModel(app,ram,{_,_,_->wire},{_->
     captures.incrementAndGet()
     Capture(app,{scope.launch {model?.routeInterrupted()}},true).also {native=it}
    },{silence},scope,Dispatchers.IO,{wake->AudioEligibility.allowed(app,wake)},
     beforePlayback={HeySarahListenerService.awaitIdle()},abortWindow={HeySarahListenerService.stop(app)},awaitPollSlot={})
    model!!.onForeground()
   }
   await("RAM authentication without real bridge") {model!!.ui.value.canCapture && HeySarahListenerService.visible}
   main {model!!.startCapture()}
   await("OFF real capture ready") {model!!.ui.value.phase=="recording" && model!!.ui.value.status.startsWith("Microphone recording") && !AudioArbiter.idle()}
   main {model!!.discard()}
   await("Discard native cleanup ACK while listener remains OFF") {native!!.releaseComplete && AudioArbiter.idle() && HeySarahListenerService.status.value=="off"}
   assertEquals(1,captures.get());assertEquals(0,wire.submissions.get())
   // Straight native playback segment: synthetic in-memory silence, no backend or submit.
   main {
    playback=Playback(app) {}
    playback!!.eligibility={scope.isActive && HeySarahListenerService.visible && AudioEligibility.allowed(app,false)}
    playbackJob=scope.launch(Dispatchers.IO) {playback!!.play(Wav.encode(ByteArray(640000)));playbackStarted.set(true)}
   }
   await("synthetic native playback owns audio") {playbackStarted.get() && !AudioArbiter.idle()}
   main {playback!!.stop()}
   assertTrue("Native Playback release ACK",runBlocking {withTimeout(10_000) {withContext(Dispatchers.IO) {playback!!.stopAndAwait()}}})
   await("native playback cancellation released audio") {AudioArbiter.idle() && playbackJob!!.isCompleted}
   main {startedListener=true;HeySarahListenerService.start(app,true)}
   await("Nova real KWS listener ready") {HeySarahListenerService.status.value=="Wake listening" && HeySarahListenerService.cleanupSnapshot().first==false && !AudioArbiter.idle()}
   var serviceIdentity:Any?=null
   main {
    serviceIdentity=instance();assertNotNull(serviceIdentity)
    model!!.startCapture();model!!.startCapture()
    assertEquals("Wake listening",HeySarahListenerService.status.value)
    assertSame(serviceIdentity,instance());assertEquals(1,captures.get())
    assertNull(HeySarahListenerService.visibleHandoff());assertEquals(false,HeySarahListenerService.cleanupSnapshot().first)
   }
   Thread.sleep(300)
   main {
    assertSame(serviceIdentity,instance());assertEquals("Wake listening",HeySarahListenerService.status.value)
    assertEquals(1,captures.get());assertFalse(AudioArbiter.idle());assertFalse(OffscreenOwnership.held())
    HeySarahListenerService.stop(app)
   }
   await("explicit Stop releases Nova recorder/model/effect and audio owner") {HeySarahListenerService.status.value=="off" && AudioArbiter.idle() && instance()==null}
   assertEquals(1,captures.get());assertEquals(0,wire.submissions.get());assertFalse(OffscreenOwnership.held())
   println("LENOVO_CORE PASS runtime complete; native capture=1; native synthetic playback cancelled; manual takeover rejected; real network requests=0; listener off")
  } catch(primary:Throwable) {
   primaryFailure=primary
   runCatching {main {println("LENOVO_CORE PRIMARY_FAILURE category=${primary.javaClass.simpleName}; ${snapshot()}")}}
    .onFailure {primary.addSuppressed(it)}
   throw primary
  } finally {
   var cleanupFailure:Throwable?=null
   fun cleanup(label:String,action:()->Unit) {
    try {action()} catch(failure:Throwable) {
     println("LENOVO_CORE CLEANUP_FAILURE step=$label category=${failure.javaClass.simpleName}")
     val original=primaryFailure ?: cleanupFailure
     if(original!=null) original.addSuppressed(failure) else cleanupFailure=failure
    }
   }
   cleanup("stop-owned-work") {main {model?.onBackground();native?.discard();playback?.stop();if(startedListener) HeySarahListenerService.stop(app);HeySarahListenerService.onWake=null}}
   cleanup("playback-release") {playback?.let {p->assertTrue(runBlocking {withTimeout(10_000) {withContext(Dispatchers.IO) {p.stopAndAwait()}}})}}
   cleanup("native-release") {await("finally native audio and listener released",30_000) {AudioArbiter.idle() && (!startedListener || HeySarahListenerService.status.value=="off") && native?.releaseComplete!=false}}
   cleanup("activity") {scenario?.close()}
   cleanup("callbacks") {if(callbacksRegistered) app.unregisterActivityLifecycleCallbacks(callbacks)}
   cleanup("scope") {scope.cancel()}
   if(primaryFailure==null) cleanupFailure?.let {throw it}
  }
 }
}
