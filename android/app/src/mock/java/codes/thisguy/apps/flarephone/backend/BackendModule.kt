package codes.thisguy.apps.flarephone.backend

import android.content.Context
import codes.thisguy.apps.flarephone.appContainer
import codes.thisguy.apps.flarephone.media.LoopbackRemotePeer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

/** mock flavor: an in-process [FakeBackendApi] whose "SFU" is a loopback PeerConnection. */
object BackendModule {
    @Suppress("UNUSED_PARAMETER")
    fun create(context: Context, client: OkHttpClient): BackendApi = FakeBackendApi(
        CoroutineScope(SupervisorJob() + Dispatchers.Default), { LoopbackRemotePeer(context) }, context.filesDir,
        onSignIn = { SeedHistory.addTo(context, context.appContainer.vault.db()) },
    )
}
