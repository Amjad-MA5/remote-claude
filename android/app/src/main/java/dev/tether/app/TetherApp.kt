package dev.tether.app

import android.app.Application
import android.content.Context
import dev.tether.app.data.Store
import dev.tether.app.notify.Notifier

class TetherApp : Application() {
    lateinit var store: Store
        private set
    lateinit var notifier: Notifier
        private set

    override fun onCreate() {
        super.onCreate()
        store = Store(this)
        notifier = Notifier(this, store)
    }
}

val Context.tether: TetherApp get() = applicationContext as TetherApp
