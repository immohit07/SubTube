package com.immohit07.subtube

import android.app.Application
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SubTubeApp : Application() {
    companion object {
        lateinit var appContext: android.content.Context
        val initDeferred = CompletableDeferred<Result<Unit>>()
    }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        appScope.launch {
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                initDeferred.complete(Result.success(Unit))
            } catch (e: Exception) {
                initDeferred.complete(Result.failure(e))
            }
        }
    }
}
