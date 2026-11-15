package com.example.healthdatacollector.background

import android.content.Context
import com.example.healthdatacollector.collection.LocalCollector

/** Application-context singleton: Activity recreation must not own sensor lifetime. */
object CollectionRuntime {
    private var instance: LocalCollector? = null
    @Synchronized fun get(c: Context): LocalCollector = instance ?: LocalCollector(c.applicationContext).also { instance = it }
}
