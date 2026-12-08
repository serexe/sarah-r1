package com.serexe.sarah

import android.app.Application
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture

/** Actual production ViewModel and capability transitions, synthetic IO only. Runs in BOTH flavors. */
class SharedPreservationTest {
 private class Memory(initial:JSONObject):StateStore {
  var value=JSONObject(initial.toString())
  override fun load()=JSONObject(value.toString())
  override fun save(value:JSONObject) {this.value=JSONObject(value.toString())}
  override fun reset() {value=JSONObject()}
 }
 private class Wire(val chunks:Boolean):BridgePort {
  val conversation=Identity.new();val turn=Identity.new()
  var posts=0;var fetches=0;var lookups=0;var cancels=0;var failFetch=false
  val answer="The returned answer remains readable when speech is unavailable."
  override fun health()=JSONObject().put("protocol",2).put("ready",true)
  override fun create()=conversation
  override fun submit(conversation:String,request:String,wav:ByteArray):String {posts++;return turn}
  override fun lookup(request:String):JSONObject {lookups++;return row()}
  fun row()=JSONObject().put("id",turn).put("conversation",conversation).put("state",if(chunks) "speaking" else "done")
   .put("detail",answer).put("transcript","Synthetic question").put("audio",true).also {
    if(chunks) it.put("audio_chunks",JSONObject().put("count",1))
   }
  override fun poll(turn:String)=row()
  override fun cancel(turn:String):JSONObject {cancels++;return row().put("state","done")}
  override fun confirm(turn:String,conversation:String,nonce:String,hash:String,accept:Boolean)=error("No confirmation")
  override fun audio(turn:String):ByteArray {fetches++;if(failFetch) throw IllegalStateException("Synthetic fetch failure");return byteArrayOf(1)}
  override fun audioChunk(turn:String,seq:Int)=audio(turn)
 }
 private class Mic:AudioCapture {
  val end=CompletableDeferred<Unit>();var releaseGate:CompletableDeferred<Unit>?=null;var released=false
  override val capped=false
  override val endpointReached=true
  override suspend fun record() {try {end.await()} finally {withContext(NonCancellable) {releaseGate?.await();released=true}}}
  override fun stop() {}
  override fun discard() {end.complete(Unit)}
  override fun finish():ByteArray {check(released);return Wav.encode(ByteArray(8000))}
 }
 private class Fixture(chunks:Boolean=false) {
  val wire=Wire(chunks);val mic=Mic();val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
  val memory=Memory(JSONObject().put("origin","https://fixture.invalid").put("token","x".repeat(48)).put("conversation",wire.conversation).put("phase","ready"))
  var starts=0;var failStart=false;var stops=0;var aborts=0;var done:((Boolean)->Unit)?=null
  var alive=true;var completed=0;var resolved:Boolean?=null
  var playbackAck:CompletableDeferred<Boolean>?=null
  val handoff=VisibleCommandHandoff({alive}) {completed++;resolved=it}
  val vm=SarahViewModel(Application(),memory,{_,_,_->wire},{_->starts++;mic},{callback->done=callback;object:AudioPlayback {
   override fun play(bytes:ByteArray) {if(failStart) throw IllegalStateException("Synthetic native start failure")}
   override fun stop() {stops++}
  }},scope,Dispatchers.Unconfined,{true},abortWindow={aborts++;handoff.stop()},awaitPollSlot={},releasePlayback={playbackAck?.await() ?: true})
  init {HeySarahListenerService.status.value="off";vm.onForeground();assertTrue(vm.ui.value.canCapture)}
  fun capture(wake:Boolean=false) {
   if(wake) {HeySarahListenerService.status.value="released";assertTrue(vm.acceptWake(handoff))} else vm.startCapture()
  }
  fun assertText() {
   assertEquals(wire.answer,vm.ui.value.responseText)
   assertEquals(1,vm.ui.value.transcript.count {it.first=="S.A.R.A.H" && it.second==wire.answer})
   val saved=memory.value.getJSONArray("messages")
   assertTrue((0 until saved.length()).any {saved.getJSONObject(it).optString("text")==wire.answer})
   assertEquals(1,wire.posts)
  }
  fun close() {alive=false;mic.releaseGate?.complete(Unit);playbackAck?.complete(false);vm.onBackground();scope.cancel();HeySarahListenerService.status.value="off"}
 }
 @Test fun audioFetchFailureKeepsAnswerAndHistoryForManualAndWake() {
  for(chunks in listOf(false,true)) for(wake in listOf(false,true)) {
   val f=Fixture(chunks)
   try {
    f.wire.failFetch=true;f.capture(wake);f.mic.end.complete(Unit)
    assertEquals("chunks=$chunks wake=$wake status=${f.vm.ui.value.status}",if(chunks && !wake) "uncertain" else "done",f.vm.ui.value.phase);f.assertText()
    assertEquals(1,f.wire.fetches);f.vm.send();assertEquals(1,f.wire.posts)
   } finally {f.close()}
  }
 }
 @Test fun playerStartFailureKeepsAnswerAndHistoryForManualAndWake() {
  for(chunks in listOf(false,true)) for(wake in listOf(false,true)) {
   val f=Fixture(chunks)
   try {f.failStart=true;f.capture(wake);f.mic.end.complete(Unit);f.assertText();assertEquals("chunks=$chunks wake=$wake status=${f.vm.ui.value.status}",if(chunks && !wake) "uncertain" else "done",f.vm.ui.value.phase)} finally {f.close()}
  }
 }
 @Test fun failedPlaybackCallbackKeepsAnswerAndHistoryForManualAndWake() {
  for(chunks in listOf(false,true)) for(wake in listOf(false,true)) {
   val f=Fixture(chunks)
   try {
    f.capture(wake);f.mic.end.complete(Unit);assertEquals("playing",f.vm.ui.value.phase)
    f.done!!(false);assertEquals("chunks=$chunks wake=$wake status=${f.vm.ui.value.status}",if(chunks && !wake) "uncertain" else "done",f.vm.ui.value.phase);f.assertText()
    f.vm.send();assertEquals(1,f.wire.posts)
   } finally {f.close()}
  }
 }
 @Test fun sharedWakeStopAcknowledgesLateCaptureAfterScopeCancellationWithoutResuming() {
  val f=Fixture();val ack=CompletableDeferred<Unit>();f.mic.releaseGate=ack
  try {
   f.capture(true);f.handoff.stop();f.scope.cancel()
   assertFalse(f.handoff.cleanupComplete);assertEquals(0,f.completed)
   ack.complete(Unit)
   assertTrue(f.mic.released);assertTrue(f.handoff.cleanupComplete);assertEquals(1,f.completed)
   assertEquals(false,f.resolved);assertEquals(0,f.wire.posts)
  } finally {ack.complete(Unit);f.close()}
 }
 @Test fun sharedWakeCancelWaitsForPlaybackReleaseAndStopCannotRearm() {
  for(stop in listOf(false,true)) {
   val f=Fixture();val ack=CompletableDeferred<Boolean>()
   try {
    f.capture(true);f.mic.end.complete(Unit);assertEquals("playing",f.vm.ui.value.phase)
    f.playbackAck=ack;f.vm.cancelTurn();assertFalse(f.handoff.cleanupComplete)
    if(stop) {f.handoff.stop();f.alive=false}
    ack.complete(true);assertEquals(1,f.completed);assertEquals(!stop,f.resolved)
    assertEquals(1,f.wire.posts);f.assertText()
   } finally {ack.complete(false);f.close()}
  }
 }
 @Test fun sharedCleanupObserverRetainsObligationPastBudgetAndCancellation()=runBlocking {
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.Unconfined)
  val ack=CompletableFuture<Boolean>();val native=CompletableDeferred<Unit>();var released=false;var completions=0
  val recording=scope.launch {try {awaitCancellation()} finally {withContext(NonCancellable) {native.await();released=true}}}
  recording.cancel();assertFalse(CommandCleanup.await(recording,{released},ack,timeoutMs=1))
  val observer=CommandCleanup.launchOwned(scope) {if(CommandCleanup.observeRelease(recording,{released},ack)) completions++}
  scope.cancel();native.complete(Unit);assertEquals(0,completions);ack.complete(true);observer.join();assertEquals(1,completions)
  assertFalse(CommandCleanup.observeRelease(null,{false},CompletableFuture.completedFuture(true)))
  assertFalse(CommandCleanup.observeRelease(null,{true},CompletableFuture.completedFuture(false)))
 }
 @Test fun flavorPolicyAndSourceBoundaryStayExplicit() {
  val phone=BuildConfig.FLAVOR=="phone"
  assertEquals(if(phone) "Hey Sarah" else "Nova",BuildConfig.WAKE_PHRASE)
  assertEquals(if(phone) "HEY_SARAH" else "NOVA",BuildConfig.WAKE_RESULT_ALIAS)
  assertEquals(if(phone) .25f else .24f,BuildConfig.WAKE_KEYWORD_THRESHOLD,0f)
  assertEquals(!phone,BuildConfig.CLARIFICATION_FOLLOWUP);assertEquals(!phone,BuildConfig.LENOVO_NOISE_TRIAL)
  assertEquals(phone,manualWakeSwitching());assertEquals(phone,manualTapAvailable("Wake listening"))
  val main=java.io.File("src/main/java/com/serexe/sarah/MainActivity.kt").readText()
  assertFalse(main.contains("LenovoResponseScreen"));assertFalse(main.contains("BuildConfig.FLAVOR"))
  if(phone) {
   assertThrows(ClassNotFoundException::class.java) {Class.forName("com.serexe.sarah.NoiseSuppressionTrial")}
   assertTrue(FlavorRecorderEffects.attach(1,"command").close())
  } else assertNotNull(Class.forName("com.serexe.sarah.NoiseSuppressionTrial"))
 }
}
