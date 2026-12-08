package com.serexe.sarah

/** Phone-only admission. Lenovo's opt-in, capture and follow-up policies stay unchanged. */
internal fun manualWakeSwitching()=BuildConfig.FLAVOR=="phone"
internal fun manualTapAvailable(listener:String)=listener=="off" || manualWakeSwitching() && listener=="Wake listening"

/** Fixed diagnostic vocabulary; never forward arbitrary UI/server phase text. */
internal fun manualCommandStage(phase:String)=when(phase) {
 "recording"->"starting-command-mic"
 "playing"->"speaking"
 "ready"->"discarded"
 "confirming"->"confirmation-required"
 "finalizing","reply_audio_pending","cancelling","uploading","polling","done","error","cancelled","uncertain"->phase
 else->"error"
}

/** Main-thread one-shot request. A tap is not recorder cleanup or renewed wake consent. */
internal class ManualListenerHandoff {
 private var receive:((VisibleCommandHandoff?)->Boolean)?=null
 val pending get()=receive!=null
 fun request(callback:(VisibleCommandHandoff?)->Boolean,releaseListener:()->Boolean):Boolean {
  if(pending) return false
  receive=callback
  if(releaseListener()) return true
  receive=null
  return false
 }
 fun dispatch(clean:Boolean,eligible:Boolean,command:()->VisibleCommandHandoff):Boolean {
  if(!clean) return false
  val callback=receive ?: return false
  receive=null
  if(!eligible) {callback(null);return false}
  val handoff=command()
  val accepted=runCatching {callback(handoff)}.getOrDefault(false)
  if(!accepted) handoff.complete(false)
  return accepted
 }
 fun cancel() {val callback=receive;receive=null;callback?.invoke(null)}
}
