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
) {
Column(Modifier.fillMaxSize()) {
  Row(Modifier.fillMaxWidth().padding(start=24.dp,end=12.dp,top=12.dp),verticalAlignment=Alignment.CenterVertically) {
   Column(Modifier.weight(1f)) {
    Text("SARAH",style=MaterialTheme.typography.titleMedium,letterSpacing=2.sp)
    Text(if(ui.canCapture) "● Connected" else if(ui.phase in setOf("recording","finalizing","uploading","polling","reply_audio_pending","playing","confirming","cancelling")) "Voice session" else "○ Connection needs attention",style=MaterialTheme.typography.labelSmall,color=Color(0xffb9b1c7))
   }
   TextButton(onClick=onSettings,modifier=Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp).semantics {contentDescription="Connection and settings"}) {Text("⚙",fontSize=24.sp)}
  }
  if(scheduleReadError) Text("Local timers unavailable. Existing timer state not confirmed.",modifier=Modifier.fillMaxWidth().padding(horizontal=24.dp),style=MaterialTheme.typography.bodySmall)
  if(counting.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(horizontal=24.dp,vertical=4.dp)) {
   Text("Current timers",style=MaterialTheme.typography.labelLarge)
   Column(Modifier.fillMaxWidth().heightIn(max=190.dp).verticalScroll(rememberScrollState())) {
    counting.forEach {entry ->
     Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
       Text(entry.title,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
       Text(if(!entry.scheduled) "Scheduling pending · ${TimerCountdown.remaining(entry.dueMillis,now)}"
        else TimerCountdown.remaining(entry.dueMillis,now),style=MaterialTheme.typography.labelMedium)
      }
      TextButton(onClick={scope.launch {
       onAlertError(withContext(Dispatchers.IO) {runCatching {localSchedule(context).cancel(entry.id,kind="timer")}.getOrDefault(false).not()})
      }},modifier=Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp)) {Text("Cancel")}
     }
    }
   }
  }
  if(ringing.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(horizontal=24.dp,vertical=8.dp)) {
   Text("Local alert ringing",style=MaterialTheme.typography.labelLarge)
   ringing.forEach {entry ->
    Button(onClick={scope.launch {
     onAlertError(withContext(Dispatchers.IO) {runCatching {localSchedule(context).dismiss(entry.id)}.getOrDefault(false).not()})
    }},modifier=Modifier.fillMaxWidth().heightIn(min=56.dp)) {
     Text("■ Stop ${entry.kind} · ${entry.title.take(40)}",maxLines=2,overflow=TextOverflow.Ellipsis)
    }
   }
  }
  if(alertError) Text("Local stop not confirmed. Check current timers or notification; do not repeat uncertain writes.",modifier=Modifier.fillMaxWidth().padding(horizontal=24.dp),style=MaterialTheme.typography.bodySmall)
  BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(horizontal=24.dp,vertical=8.dp)) {
   val actionMaxHeight=maxHeight*.70f
   Column(Modifier.fillMaxSize(),horizontalAlignment=Alignment.CenterHorizontally) {
    Text(state,color=MaterialTheme.colorScheme.primary,style=MaterialTheme.typography.titleSmall)
    CompanionWaveform(ui.phase,vm,Modifier.weight(1f).fillMaxWidth())
    // Only exceptional/large-font action content scrolls. No outer screen scrolling.
    Column(Modifier.widthIn(max=340.dp).heightIn(max=actionMaxHeight).verticalScroll(rememberScrollState())) {
     if(ui.phase in setOf("error","uncertain","ready")) Text(ui.status,style=MaterialTheme.typography.bodySmall)
     // Keep the returned answer visible even if native playback/download failed.
     if(!ui.responseText.isNullOrBlank() && ui.phase in setOf("done","error","uncertain","cancelled")) {
      Text("SARAH SAYS",style=MaterialTheme.typography.labelMedium)
      Text(ui.responseText,style=MaterialTheme.typography.bodyLarge)
     }
     ActionPanel(ui,vm,onMic,denied,onPermissions)
     if(ui.phase in setOf("finalizing","uploading","reply_audio_pending","cancelling","creating")) {
      OutlinedButton(onClick={},enabled=false,modifier=Modifier.heightIn(min=48.dp)) {Text("■ Stop unavailable during $state")}
     }
    }
   }
  }
  Surface(shape=RoundedCornerShape(topStart=26.dp,topEnd=26.dp),color=MaterialTheme.colorScheme.surface) {
   Column(Modifier.fillMaxWidth().padding(horizontal=24.dp,vertical=8.dp)) {
    TextButton(onClick={onHistory()},modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)) {
     Text("History",modifier=Modifier.weight(1f),textAlign=TextAlign.Start)
     Text(if(expanded) "⌄" else "›")
    }
    HorizontalDivider(color=Color(0xff393143))
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
     TextButton(onClick=if(listener=="off") onListener else onSettings,modifier=Modifier.weight(1f).heightIn(min=48.dp)) {Text("“${WakePhrase.display}”",modifier=Modifier.weight(1f),textAlign=TextAlign.Start);Text(if(listener=="off") "Off  ›" else "$listener  ›")}
     if(listener!="off") TextButton(onClick=onStopListener,modifier=Modifier.heightIn(min=48.dp)) {Text("Stop microphone")}
    }
   }
  }
 }
}
