package io.github.itzaeksia.tartarus

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import io.github.itzaeksia.tartarus.data.Engine
import io.github.itzaeksia.tartarus.data.Settings
import io.github.itzaeksia.tartarus.data.Stats
import io.github.itzaeksia.tartarus.update.FilterUpdateWorker

class TartarusApp : Application() {
    lateinit var settings: Settings
        private set
    lateinit var stats: Stats
        private set
    lateinit var engine: Engine
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        settings = Settings(this)
        stats = Stats(this)
        engine = Engine(this, settings)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, getString(R.string.channel_status), NotificationManager.IMPORTANCE_LOW),
        )
        FilterUpdateWorker.schedule(this, settings.updateHours)
    }

    companion object {
        const val CHANNEL_STATUS = "status"
        lateinit var instance: TartarusApp
            private set
    }
}
