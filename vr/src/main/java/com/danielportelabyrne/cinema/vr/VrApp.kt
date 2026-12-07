package com.danielportelabyrne.cinema.vr

import android.app.Application
import com.danielportelabyrne.cinema.vr.data.VrModel
import com.danielportelabyrne.cinema.vr.device.VrPlatform
import com.danielportelabyrne.cinema.vr.update.VrUpdater

class VrApp : Application() {
    lateinit var model: VrModel
        private set

    override fun onCreate() {
        super.onCreate()
        model = VrModel(VrPlatform(this), VrUpdater(this))
    }
}
