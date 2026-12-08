package com.serexe.sarah

import android.content.Context
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable internal fun FlavorResponseScreen(
 ui:SarahViewModel.Ui,listener:String,vm:SarahViewModel,state:String,expanded:Boolean,onHistory:()->Unit,
 onSettings:()->Unit,onListener:()->Unit,onStopListener:()->Unit,onMic:()->Unit,
 denied:Boolean,onPermissions:()->Unit,counting:List<ScheduleEntry>,ringing:List<ScheduleEntry>,
 now:Long,scheduleReadError:Boolean,alertError:Boolean,onAlertError:(Boolean)->Unit,
 scope:kotlinx.coroutines.CoroutineScope,context:Context
) = LenovoResponseScreen(ui,listener,vm,state,expanded,onHistory,onSettings,onListener,onStopListener,onMic,
 denied,onPermissions,counting,ringing,now,scheduleReadError,alertError,onAlertError,scope,context)

/** Lenovo-only A2: the phone retains its previous screen and controls. */
@Composable internal fun LenovoResponseScreen(
 ui:SarahViewModel.Ui,listener:String,vm:SarahViewModel,state:String,expanded:Boolean,onHistory:()->Unit,
 onSettings:()->Unit,onListener:()->Unit,onStopListener:()->Unit,onMic:()->Unit,
 denied:Boolean,onPermissions:()->Unit,counting:List<ScheduleEntry>,ringing:List<ScheduleEntry>,
 now:Long,scheduleReadError:Boolean,alertError:Boolean,onAlertError:(Boolean)->Unit,
 scope:kotlinx.coroutines.CoroutineScope,context:Context
) {
 val lavender=MaterialTheme.colorScheme.primary
 val caption=ui.responseText
 // Server returns the whole answer before chunk playback, not a text stream.
 // Reveal advances only while the real MediaPlayer position advances. This is
 // deliberately approximate pacing, NOT word/audio alignment.
 var playedMs by remember(caption) {mutableLongStateOf(0L)}
 LaunchedEffect(ui.phase,caption) {
  if(ui.phase=="playing" && !caption.isNullOrBlank()) {
   var previous=0
   while(true) {
    val position=vm.playbackPositionMs()
    if(position>previous) playedMs+=(position-previous).toLong()
    previous=position
    delay(80)
   }
  }
 }
 val visibleAnswer=when {
  caption.isNullOrBlank()->null
  ui.phase in setOf("playing","polling")->caption.take((playedMs*18L/1000L).coerceIn(0L,caption.length.toLong()).toInt())
  else->caption
 }
 Column(Modifier.fillMaxSize()) {
  Row(Modifier.fillMaxWidth().padding(start=24.dp,end=12.dp,top=8.dp),verticalAlignment=Alignment.CenterVertically) {
   Text("SARAH",style=MaterialTheme.typography.titleMedium,letterSpacing=2.sp,modifier=Modifier.weight(1f))
   TextButton(onClick=onSettings,modifier=Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp).semantics {contentDescription="Connection and settings"}) {Text("⚙",fontSize=24.sp)}
  }
  if(scheduleReadError) Text("Local timers unavailable. Existing timer state not confirmed.",modifier=Modifier.padding(horizontal=20.dp),style=MaterialTheme.typography.bodySmall)
  if(counting.isNotEmpty() || ringing.isNotEmpty()) Column(Modifier.fillMaxWidth().heightIn(max=142.dp).verticalScroll(rememberScrollState()).padding(horizontal=20.dp)) {
   counting.forEach {entry-> Row(verticalAlignment=Alignment.CenterVertically) {
    Text("${entry.title} · ${TimerCountdown.remaining(entry.dueMillis,now)}",modifier=Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis)
    TextButton(onClick={scope.launch {onAlertError(withContext(Dispatchers.IO) {runCatching {localSchedule(context).cancel(entry.id,kind="timer")}.getOrDefault(false).not()})}},modifier=Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp)) {Text("Cancel")}
   }}
   ringing.forEach {entry->Button(onClick={scope.launch {onAlertError(withContext(Dispatchers.IO) {runCatching {localSchedule(context).dismiss(entry.id)}.getOrDefault(false).not()})}},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)) {Text("■ Stop ${entry.kind} · ${entry.title.take(40)}",maxLines=1)}}
  }
  if(alertError) Text("Local stop not confirmed. Check current timers; do not repeat uncertain writes.",modifier=Modifier.padding(horizontal=20.dp),style=MaterialTheme.typography.bodySmall)
  Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal=22.dp),horizontalAlignment=Alignment.CenterHorizontally) {
   Text(state,color=lavender,style=MaterialTheme.typography.titleSmall,modifier=Modifier.padding(top=8.dp))
   // The playback-driven waveform is unchanged; only its containing layout moves.
   CompanionWaveform(ui.phase,vm,Modifier.weight(.52f).fillMaxWidth())
   Column(Modifier.weight(.48f).fillMaxWidth().verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally) {
    if(caption!=null) {
     Text("SARAH SAYS",color=lavender,style=MaterialTheme.typography.labelMedium)
     Spacer(Modifier.height(12.dp))
     Text(visibleAnswer.orEmpty(),style=MaterialTheme.typography.titleLarge,textAlign=TextAlign.Center,lineHeight=29.sp)
    } else if(ui.phase !in setOf("ready","done")) Text(ui.status,style=MaterialTheme.typography.bodyMedium,textAlign=TextAlign.Center)
    if(caption!=null && ui.phase in setOf("error","uncertain","cancelled")) Text(ui.status,style=MaterialTheme.typography.bodySmall,textAlign=TextAlign.Center)
    if(denied) {Text("Microphone denied. Enable permission in Android settings.",style=MaterialTheme.typography.bodySmall);TextButton(onClick=onPermissions,modifier=Modifier.heightIn(min=48.dp)) {Text("Open app settings")}}
    if(ui.phase=="recording") Text("Recording · adaptive pause. Discard with footer; Stop & send sends once.",style=MaterialTheme.typography.bodySmall,textAlign=TextAlign.Center)
    if(ui.phase in setOf("uncertain","confirming","polling","finalizing","uploading","reply_audio_pending","cancelling","creating","disconnected") || ui.phase=="error" && !ui.canCapture) {
     ActionPanel(ui,vm,onMic,denied,onPermissions)
    }
   }
  }
  Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surface,modifier=Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=6.dp)) {
   Row(Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=5.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
    Column(Modifier.weight(1f)) {
     Text(if(ui.canCapture) "● Connected" else if(listener!="off" || ui.phase in setOf("recording","playing","polling")) "● Voice session" else "○ Connection",style=MaterialTheme.typography.labelSmall,maxLines=1,overflow=TextOverflow.Ellipsis)
     Text(when {ui.phase=="recording"->"Recording now";listener=="off"->"Microphone off";ui.phase=="playing"->"Wake paused during reply";listener=="Wake listening"->"Wake ready · mic on";else->"Wake: $listener"},style=MaterialTheme.typography.labelSmall,color=Color(0xffa99fb8),maxLines=1,overflow=TextOverflow.Ellipsis)
    }
    OutlinedButton(onClick=when {listener!="off"->onStopListener;ui.phase=="recording"->vm::discard;else->onListener},modifier=Modifier.heightIn(min=48.dp).semantics {contentDescription=when {listener!="off"->"Stop microphone";ui.phase=="recording"->"Discard recording";else->"Enable persistent ${WakePhrase.display} microphone"}},contentPadding=PaddingValues(horizontal=7.dp)) {
     Text(when {listener!="off"->"Stop mic";ui.phase=="recording"->"Discard";else->"Wake off"},style=MaterialTheme.typography.labelSmall,maxLines=1)
    }
    val canTalk=ui.hasConfig && ui.canCapture && listener=="off" && ui.phase in setOf("ready","done","error","cancelled")
    Button(onClick=when(ui.phase) {"playing"->vm::stopAudio;"recording"->vm::send;else->onMic},enabled=ui.phase in setOf("playing","recording") || canTalk,modifier=Modifier.heightIn(min=48.dp),contentPadding=PaddingValues(horizontal=10.dp)) {
     Text(when(ui.phase) {"playing"->"■ Stop";"recording"->"■ Stop & send";"ready","done","error","cancelled"->"Tap to talk";else->"Working"},style=MaterialTheme.typography.labelMedium,maxLines=1)
    }
    TextButton(onClick=onHistory,modifier=Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp).semantics {contentDescription=if(expanded) "Close history" else "History"},contentPadding=PaddingValues(0.dp)) {Text("History ›",style=MaterialTheme.typography.labelSmall,maxLines=1)}
   }
  }
 }
}
