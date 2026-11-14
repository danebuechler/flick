package org.flick.android

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import org.flick.android.gesture.GestureConfig
import org.flick.android.net.Repository
import org.flick.android.service.Notifier

class FlickApp : Application() {
    lateinit var repo: Repository
        private set
    lateinit var gesture: GestureConfig
        private set

    override fun onCreate() {
        super.onCreate()
        gesture = runCatching { GestureConfig.fromJson(assets.open("gesture.json").bufferedReader().readText()) }
            .getOrDefault(GestureConfig())
        Notifier.createChannels(this)
        repo = Repository(this)
        repo.start()
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = repo.onForeground()
        })
    }
}
