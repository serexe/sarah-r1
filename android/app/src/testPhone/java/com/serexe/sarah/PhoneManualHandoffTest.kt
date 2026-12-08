package com.serexe.sarah

import android.app.Application
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Production ViewModel + handoff/session/completion. Explicit gates, no network or sleeps. */
class PhoneManualHandoffTest {
 private class Memory(initial:JSONObject):StateStore {
  var value=JSONObject(initial.toString());var writes=0
  override fun load()=JSONObject(value.toString())
  override fun save(value:JSONObject) {writes++;this.value=JSONObject(value.toString())}
  override fun reset() {value=JSONObject()}
 }
 private class Wire:BridgePort {
  val conversation=Identity.new();val turn=Identity.new()
  var posts=0;var lookups=0;var creates=0;var cancels=0;var healthy=true;var onSubmit:()->Unit={}
  var row=JSONObject().put("id",turn).put("conversation",conversation).put("state","done").put("audio",false)
  override fun health()=JSONObject().put("protocol",2).put("ready",healthy)
  override fun create():String {creates++;return conversation}
  override fun submit(conversation:String,request:String,wav:ByteArray):String {posts++;onSubmit();return turn}
  override fun lookup(request:String):JSONObject {lookups++;return row}
  override fun poll(turn:String)=row
  override fun cancel(turn:String):JSONObject {cancels++;return row}
  override fun confirm(turn:String,conversation:String,nonce:String,hash:String,accept:Boolean)=row
  override fun audio(turn:String)=byteArrayOf(1)
 }
 private class Mic:AudioCapture {
  val end=CompletableDeferred<Unit>();var releaseGate:CompletableDeferred<Unit>?=null
  var joined=false;var discarded=false
  override val capped=false
  override var speechDetected=true
  override var endpointReached=true
  override suspend fun record() {try {end.await()} finally {withContext(NonCancellable) {releaseGate?.await();joined=true}}}
  override fun stop() {}
  override fun discard() {discarded=true;end.complete(Unit)}
  override fun finish():ByteArray {check(joined);return Wav.encode(ByteArray(8000))}
 }
 private inner class Fixture(on:Boolean=true) {
  val wire=Wire();val mic=Mic();val request=ManualListenerHandoff()
  var listener=ListenerSession();var command:VisibleCommandHandoff?=null
  var consent=on;var eligible=true;var restarts=0;var finishes=0;var requests=0;var starts=0
  var soundDone:((Boolean)->Unit)?=null
  val modes=mutableListOf<Boolean>()
  var playbackReleaseGate:CompletableDeferred<Boolean>?=null
  val memory=Memory(JSONObject().put("origin","https://fixture.invalid").put("token","x".repeat(48)).put("conversation",wire.conversation).put("phase","ready"))
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
  val vm=SarahViewModel(Application(),memory,{_,_,_->wire},{_->
   assertTrue("Listener must have released its audio owner before capture",AudioArbiter.idle());starts++;mic
  },{done->soundDone=done;object:AudioPlayback {override fun play(bytes:ByteArray) {};override fun stop() {}}},
   scope,Dispatchers.Unconfined,{wake->modes+=wake;eligible},rearmListener={error("No cold FGS restart")},abortWindow={stop()},awaitPollSlot={},
   manualHandoff={callback->requests++;request.request(callback) {listener.gate.hit()}.also {if(it) HeySarahListenerService.status.value="handing-off"}},releasePlayback={playbackReleaseGate?.await() ?: true})
  init {
   HeySarahListenerService.status.value="off";vm.onForeground();assertTrue(vm.ui.value.canCapture)
   if(on) {assertTrue(AudioArbiter.acquire(listener));assertTrue(listener.gate.start(true));HeySarahListenerService.status.value="Wake listening"}
  }
  fun stop() {consent=false;listener.stopListening();request.cancel();command?.stop()}
  fun release(clean:Boolean=true,admit:Boolean=true,wakeWinner:Boolean=false) {
   var dispatched=false
   listener.releaseAfter({clean},{consent},{
    dispatched=true
    fun capability():VisibleCommandHandoff {
     var resolved=false;val owner=listener
     val completion=ServiceCommandCompletion({owner.released && AudioArbiter.idle() && mic.joined},
      {ServiceRearmPolicy.allowed(true,!consent,false,1000,2000,true,eligible,resolved,persistent=true)},
      {restarts++;listener=ListenerSession();assertTrue(AudioArbiter.acquire(listener));listener.gate.start(true);HeySarahListenerService.status.value="Wake listening";true},
      {finishes++;HeySarahListenerService.status.value="off"})
     return VisibleCommandHandoff({consent},{resolved=it;completion.complete()}).also {command=it}
    }
    if(wakeWinner) assertTrue(vm.acceptWake(capability())) else request.dispatch(clean,admit) {capability()}
   })
   if(clean && !dispatched) {request.cancel();HeySarahListenerService.status.value="off"}
  }
  fun close() {consent=false;request.cancel();vm.onBackground();scope.cancel();AudioArbiter.release(listener);HeySarahListenerService.status.value="off"}
 }
 @Test fun offStaysOffAfterOneRequestAndPlayback() {
  val f=Fixture(false)
  try {
   f.wire.row.put("audio",true);f.vm.startCapture();f.vm.startCapture();f.mic.end.complete(Unit)
   assertEquals("playing",f.vm.ui.value.phase);f.soundDone!!(true);f.soundDone!!(true)
   assertEquals("off",HeySarahListenerService.status.value);assertEquals(1,f.starts);assertEquals(1,f.wire.posts);assertEquals(0,f.restarts)
  } finally {f.close()}
 }
 @Test fun onPausesOnceOnlyAfterListenerCleanupAndRearmsOnceAfterPlayback() {
  val f=Fixture()
  try {
   f.wire.row.put("audio",true);f.vm.startCapture();f.vm.startCapture()
   assertEquals("handing-off",f.vm.ui.value.phase);assertEquals(1,f.requests);assertEquals(0,f.starts)
   assertFalse(AudioArbiter.idle());f.release();f.vm.startCapture()
   assertEquals("recording",f.vm.ui.value.phase);assertEquals(1,f.starts)
   f.mic.end.complete(Unit);assertEquals("playing",f.vm.ui.value.phase);assertEquals(0,f.restarts)
   f.soundDone!!(true);f.soundDone!!(true);f.command!!.complete(true)
   assertEquals(1,f.restarts);assertEquals(1,f.wire.posts);assertFalse(f.modes.any {it})
  } finally {f.close()}
 }
 @Test fun stopAtHandoffPreventsLateCaptureAndRearm() {
  val f=Fixture()
  try {f.vm.startCapture();f.stop();f.release();f.release();assertEquals(0,f.starts);assertEquals(0,f.wire.posts);assertEquals(0,f.restarts)} finally {f.close()}
 }
 @Test fun stopAtRecordingWaitsForCleanupAndNeverSubmits() {
  val f=Fixture();val ack=CompletableDeferred<Unit>();f.mic.releaseGate=ack
  try {
   f.vm.startCapture();f.release();f.stop();assertFalse(f.command!!.cleanupComplete)
   ack.complete(Unit);assertTrue(f.command!!.cleanupComplete);assertEquals(1,f.finishes);assertEquals(0,f.restarts);assertEquals(0,f.wire.posts)
  } finally {ack.complete(Unit);f.close()}
 }
 @Test fun stopAtResponseOrPlaybackCompletionCannotResurrectOrResubmit() {
  for(playback in listOf(false,true)) {
   val f=Fixture()
   try {
    if(playback) f.wire.row.put("audio",true) else f.wire.onSubmit={f.stop()}
    f.vm.startCapture();f.release();f.mic.end.complete(Unit)
    if(playback) {assertEquals("playing",f.vm.ui.value.phase);f.stop();f.soundDone!!(true)}
    f.command!!.complete(true);assertEquals(0,f.restarts);assertEquals(1,f.wire.posts)
    assertEquals(if(playback) 1 else 0,f.wire.cancels)
   } finally {f.close()}
  }
 }
 @Test fun discardBeforeSpeechRestoresPriorOnOnlyAfterCleanupButOffStaysOff() {
  for(on in listOf(false,true)) {
   val f=Fixture(on);val ack=CompletableDeferred<Unit>();f.mic.releaseGate=ack;f.mic.speechDetected=false
   try {
    f.vm.startCapture();if(on) f.release();f.vm.discard()
    assertEquals(0,f.restarts);assertEquals(0,f.wire.posts);ack.complete(Unit)
    assertEquals(if(on) 1 else 0,f.restarts);assertEquals(if(on) "Wake listening" else "off",HeySarahListenerService.status.value)
   } finally {ack.complete(Unit);f.close()}
  }
 }
 @Test fun stopOrEligibilityLossDuringPendingDiscardRearmWinsOverStaleAck() {
  for(stop in listOf(true,false)) {
   val f=Fixture();val ack=CompletableDeferred<Unit>();f.mic.releaseGate=ack
   try {
    f.vm.startCapture();f.release();f.vm.discard();if(stop) f.stop() else f.eligible=false
    ack.complete(Unit);f.command!!.complete(true)
    assertEquals(0,f.restarts);assertEquals(0,f.wire.posts);assertEquals(1,f.finishes)
   } finally {ack.complete(Unit);f.close()}
  }
 }
 @Test fun tapAndKeywordInterleavingsProduceAtMostOneCaptureAndSubmit() {
  for(manualWins in listOf(true,false)) {
   val f=Fixture()
   try {
    if(!manualWins) assertTrue(f.listener.gate.hit())
    f.vm.startCapture()
    if(manualWins) {assertFalse(f.listener.gate.hit());f.release();assertFalse(f.vm.acceptWake(f.command))}
    else {assertFalse(f.request.pending);f.release(wakeWinner=true);assertFalse(f.vm.acceptWake(f.command))}
    f.mic.end.complete(Unit);f.vm.send();assertEquals(1,f.starts);assertEquals(1,f.wire.posts)
   } finally {f.close()}
  }
 }
 @Test fun failedListenerCleanupRetainsOwnerAndCannotCapture() {
  val f=Fixture()
  try {
   f.vm.startCapture();f.release(clean=false)
   assertFalse(AudioArbiter.idle());assertFalse(f.listener.released);assertEquals(0,f.starts)
   f.stop();assertFalse(AudioArbiter.idle());assertEquals(0,f.restarts);assertEquals(0,f.wire.posts)
  } finally {f.close()}
 }
 @Test fun eligibilityLossAtAdmissionOrFinalizationNeverSubmitsOrRearms() {
  for(admission in listOf(true,false)) {
   val f=Fixture()
   try {
    f.vm.startCapture();if(admission) {f.eligible=false;f.release(admit=false)} else {f.release();f.eligible=false;f.mic.end.complete(Unit)}
    assertEquals(0,f.wire.posts);assertEquals(0,f.restarts)
   } finally {f.close()}
  }
 }
 @Test fun backgroundAtHandoffRecordingOrResponseNeverRestarts() {
  for(stage in listOf("handing-off","recording","playing")) {
   val f=Fixture()
   try {
    f.wire.row.put("audio",true);f.vm.startCapture();if(stage!="handing-off") f.release();if(stage=="playing") f.mic.end.complete(Unit)
    assertEquals(stage,f.vm.ui.value.phase);f.vm.onBackground();if(stage=="handing-off") f.release() else f.soundDone!!(true)
    assertEquals(0,f.restarts);assertEquals(if(stage=="playing") 1 else 0,f.wire.posts);assertFalse(f.vm.ui.value.canCapture)
   } finally {f.close()}
  }
 }
 @Test fun uncertainSubmitPreservesIdentityAndNeverReplays() {
  val f=Fixture()
  try {
   f.wire.onSubmit={throw java.io.IOException("synthetic response loss")}
   f.vm.startCapture();f.release();f.mic.end.complete(Unit);assertEquals("uncertain",f.vm.ui.value.phase)
   val request=f.memory.value.getString("request");f.vm.startCapture();f.vm.send();f.command!!.complete(true)
   assertEquals(1,f.wire.posts);assertEquals(0,f.restarts);assertEquals(request,f.memory.value.getString("request"))
  } finally {f.close()}
 }
 @Test fun readOnlyHealthWhileListeningRecoversAuthenticationWithoutMutations() {
  val f=Fixture()
  try {
   val writes=f.memory.writes;f.wire.healthy=false;f.vm.reconnect();f.vm.startCapture();assertFalse(f.vm.ui.value.canCapture);assertEquals(0,f.requests)
   f.wire.healthy=true;f.vm.reconnect();assertTrue(f.vm.ui.value.canCapture);assertEquals(writes,f.memory.writes)
   f.vm.newConversation();f.vm.clearLocal();f.vm.resetPairing();assertEquals(writes,f.memory.writes);assertEquals(0,f.wire.creates);assertEquals(0,f.wire.posts)
  } finally {f.close()}
 }
 @Test fun fastTerminalCancelWaitsForPlaybackAckBeforeCompletingAndRearming() {
  for(terminal in listOf("done","cancelled")) {
   val f=Fixture();val ack=CompletableDeferred<Boolean>();val nativePlayer=Any()
   try {
    f.wire.row.put("audio",true);f.vm.startCapture();f.release();f.mic.end.complete(Unit)
    assertEquals("playing",f.vm.ui.value.phase);assertTrue(AudioArbiter.acquire(nativePlayer))
    f.playbackReleaseGate=ack;f.wire.row.put("state",terminal);f.vm.cancelTurn()
    assertEquals("cancelling",f.vm.ui.value.phase);assertFalse(f.command!!.cleanupComplete);assertEquals(0,f.restarts)
    AudioArbiter.release(nativePlayer);ack.complete(true)
    assertEquals(terminal,f.vm.ui.value.phase);assertTrue(f.command!!.cleanupComplete);assertEquals(1,f.restarts)
    f.command!!.complete(true);assertEquals(1,f.restarts);assertEquals(1,f.wire.posts)
   } finally {AudioArbiter.release(nativePlayer);ack.complete(false);f.close()}
  }
 }
 @Test fun explicitStopDuringPlaybackReleaseAckInvalidatesLateTerminalCancel() {
  val f=Fixture();val ack=CompletableDeferred<Boolean>()
  try {
   f.wire.row.put("audio",true);f.vm.startCapture();f.release();f.mic.end.complete(Unit)
   f.playbackReleaseGate=ack;f.vm.cancelTurn();assertEquals("cancelling",f.vm.ui.value.phase)
   f.stop();ack.complete(true);f.command!!.complete(true)
   assertEquals(0,f.restarts);assertEquals(1,f.wire.posts)
  } finally {ack.complete(false);f.close()}
 }
 @Test fun eventualCleanupRetainsCapabilityAfterShortWaitAndObserverCancellation()=runBlocking {
  val nativeGate=CompletableDeferred<Unit>();val playbackAck=java.util.concurrent.CompletableFuture<Boolean>()
  var captureReleased=false;var callbacks=0
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
  val recording=scope.launch {try {awaitCancellation()} finally {withContext(NonCancellable) {nativeGate.await();captureReleased=true}}}
  recording.cancel()
  assertFalse(CommandCleanup.await(recording,{captureReleased},playbackAck,timeoutMs=1))
  val observer=CommandCleanup.launchOwned(scope) {
   if(CommandCleanup.observeRelease(recording,{captureReleased},playbackAck)) callbacks++
  }
  scope.cancel() // ViewModel teardown must not erase the native cleanup obligation.
  assertFalse(observer.isCompleted);assertEquals(0,callbacks)
  nativeGate.complete(Unit)
  assertTrue(captureReleased);assertFalse(observer.isCompleted);assertEquals(0,callbacks)
  playbackAck.complete(true)
  observer.join();assertEquals(1,callbacks)
 }
 @Test fun scopeCancellationAndStopStillAcknowledgeLateCaptureButCannotResume() {
  val f=Fixture();val ack=CompletableDeferred<Unit>();f.mic.releaseGate=ack
  try {
   f.vm.startCapture();f.release();f.vm.discard();f.stop();f.scope.cancel()
   assertFalse(f.command!!.cleanupComplete);assertEquals(0,f.finishes)
   ack.complete(Unit)
   assertTrue(f.command!!.cleanupComplete);assertEquals(1,f.finishes);assertEquals(0,f.restarts);assertEquals(0,f.wire.posts)
  } finally {ack.complete(Unit);f.close()}
 }
 @Test fun completedCoroutineOrFailedPlaybackNeverFabricatesNativeCleanupAck()=runBlocking {
  assertFalse(CommandCleanup.observeRelease(null,{false},java.util.concurrent.CompletableFuture.completedFuture(true)))
  assertFalse(CommandCleanup.observeRelease(null,{true},java.util.concurrent.CompletableFuture.completedFuture(false)))
 }
 @Test fun allManualUiPhasesUseBoundedProductionStageLabels() {
  for(phase in listOf("handing-off","recording","finalizing","uploading","polling","reply_audio_pending","playing","cancelling","confirming","ready","done","error","cancelled","uncertain"))
   StageTrail.validate(manualCommandStage(phase))
  assertEquals("error",manualCommandStage("private-server-text"))
 }
 @Test fun phoneLaneFlagsAndUiPermissionAdmissionStayExplicit() {
  assertTrue(manualWakeSwitching());assertEquals("Hey Sarah",BuildConfig.WAKE_PHRASE)
  assertFalse(BuildConfig.CLARIFICATION_FOLLOWUP);assertFalse(BuildConfig.LENOVO_NOISE_TRIAL)
  assertTrue(manualTapAvailable("off"));assertTrue(manualTapAvailable("Wake listening"))
  for(stage in listOf("starting","handing-off","released","recording","speaking","stopping","cleanup-failed")) assertFalse(manualTapAvailable(stage))
  val source=java.io.File("src/main/java/com/serexe/sarah/MainActivity.kt").readText()
  assertTrue(source.contains("granted && manualTapAvailable(HeySarahListenerService.status.value)"));assertTrue(source.contains("enabled=manualTapAvailable(listening)"))
 }
}
