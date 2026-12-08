package com.serexe.sarah

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner

/** TEST APK ONLY: do not run SarahApplication's schedule/cache reconciliation on paired state. */
class PhoneHandoffRunner:AndroidJUnitRunner() {
 override fun newApplication(cl:ClassLoader,className:String,context:Context):Application =
  super.newApplication(cl,Application::class.java.name,context)
}
