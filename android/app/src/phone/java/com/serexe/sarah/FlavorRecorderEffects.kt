package com.serexe.sarah

/** Phone records unchanged PCM. No platform audio-effect implementation is linked. */
internal object FlavorRecorderEffects {
 private val none=RecorderEffect {true}
 fun attach(@Suppress("UNUSED_PARAMETER") sessionId:Int,@Suppress("UNUSED_PARAMETER") lane:String):RecorderEffect=none
}
