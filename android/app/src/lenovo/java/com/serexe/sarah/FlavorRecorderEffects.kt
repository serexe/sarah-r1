package com.serexe.sarah

/** Lenovo's existing per-recorder trial; same fallback and release policy. */
internal object FlavorRecorderEffects {
 fun attach(sessionId:Int,lane:String):RecorderEffect=NoiseSuppressionTrial.attach(sessionId,lane)
}
