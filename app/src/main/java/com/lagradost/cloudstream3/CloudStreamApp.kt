@file:Suppress("unused")

package com.lagradost.cloudstream3

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import java.lang.ref.WeakReference

/**
 * Minimal SANY-owned compatibility entry point for CloudStream extensions
 * that resolve the CloudStream application class. SANY remains the Android
 * Application; this adapter only exposes the host context and UA value.
 */
class CloudStreamApp {
    companion object {
        @JvmStatic
        var cfUserAgent: String = USER_AGENT

        private var contextRef: WeakReference<Context>? = null

        @JvmStatic
        var context: Context?
            get() = contextRef?.get()
            set(value) {
                contextRef = value?.let { WeakReference(it.applicationContext ?: it) }
            }

        @JvmStatic
        fun getContext(): Context? = context

        @JvmStatic
        fun Context.getActivity(): Activity? = when (this) {
            is Activity -> this
            is ContextWrapper -> baseContext.getActivity()
            else -> null
        }
    }
}
