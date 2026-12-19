package com.lilithivey.ember

import android.app.Application
import android.util.Log

class EmberApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Pre-load the native lib so the first engine init doesn't eat the
        // classloader tax. Same trick TheRealEve uses; it works, keep it.
        try {
            System.loadLibrary("litertlm_jni")
        } catch (t: Throwable) {
            Log.w("EmberApp", "litertlm_jni pre-load: ${t.message}")
        }
    }
}
