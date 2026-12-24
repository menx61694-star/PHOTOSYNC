package com.photosync.uploader

import android.app.Application

class PhotoSyncApplication : Application() {
    lateinit var localServer: LocalServer
        private set

    override fun onCreate() {
        super.onCreate()
        // Create the embedded server wrapper lazily here; MainActivity owns start/stop.
        // This keeps socket binding out of Application startup.
        localServer = LocalServer(this, 18000)
    }

}
