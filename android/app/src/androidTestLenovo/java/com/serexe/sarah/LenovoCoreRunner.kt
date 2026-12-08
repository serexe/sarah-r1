package com.serexe.sarah

import android.app.Application
import android.content.Context
import androidx.test.runner.AndroidJUnitRunner

/** TEST APK ONLY: never initialize production Vault/schedule/cache reconciliation. */
class LenovoCoreRunner:AndroidJUnitRunner() {
 override fun newApplication(cl:ClassLoader,className:String,context:Context):Application =
  super.newApplication(cl,Application::class.java.name,context)
}
