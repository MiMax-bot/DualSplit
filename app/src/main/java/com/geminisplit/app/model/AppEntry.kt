package com.geminisplit.app.model

import android.graphics.drawable.Drawable

data class AppEntry(
    val label: String,
    val packageName: String,
    val activityName: String,
    val icon: Drawable?,
    val isPinned: Boolean = false
) {
    val componentName: String
        get() = "$packageName/$activityName"
}
