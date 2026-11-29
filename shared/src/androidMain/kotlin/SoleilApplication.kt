package com.example.soleilracingproject

import android.app.Application
import android.content.Context
import com.google.android.gms.maps.MapsInitializer
import com.example.soleilracingproject.di.initKoin
import com.example.soleilracingproject.di.appModule
import com.example.soleilracingproject.di.sharedModule
import com.example.soleilracingproject.features.hud.data.RecordingNotifier
import org.koin.dsl.module

class MainApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        try {
            MapsInitializer.initialize(this, MapsInitializer.Renderer.LATEST) { }
        } catch (_: Exception) {
            try {
                MapsInitializer.initialize(this, MapsInitializer.Renderer.LEGACY) { }
            } catch (_: Exception) { }
        }

        initKoin {
            modules(
                module { single<Context> { this@MainApplication } },
                module { single<RecordingNotifier> { AndroidRecordingNotifier(get()) } },
                appModule,
                sharedModule
            )
        }
    }
}