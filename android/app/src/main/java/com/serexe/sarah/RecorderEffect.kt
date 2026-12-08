package com.serexe.sarah

/** Recorder-owner release acknowledgement. Effects never own the microphone lease. */
internal fun interface RecorderEffect {
 fun close():Boolean
}
