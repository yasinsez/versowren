package com.leafmark.reader.core

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        library = Library(this)
    }
    companion object {
        lateinit var prefs: Prefs private set
        lateinit var library: Library private set
    }
}
