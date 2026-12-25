package com.antigravity.smartremote

import android.content.Context

object RemoteClients {
    @Volatile private var tvInstance: SamsungClient? = null
    @Volatile private var senatorInstance: SenatorClient? = null

    fun tv(ctx: Context): SamsungClient =
        tvInstance ?: synchronized(this) {
            tvInstance ?: SamsungClient(ctx.applicationContext).also { tvInstance = it }
        }

    fun senator(ctx: Context): SenatorClient =
        senatorInstance ?: synchronized(this) {
            senatorInstance ?: SenatorClient(ctx.applicationContext).also { senatorInstance = it }
        }
}
