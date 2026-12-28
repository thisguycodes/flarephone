package codes.thisguy.apps.flarephone.media

import org.webrtc.PeerConnection

internal fun PeerConnection.PeerConnectionState?.toMediaState(): MediaConnectionState = when (this) {
    null, PeerConnection.PeerConnectionState.NEW -> MediaConnectionState.NEW
    PeerConnection.PeerConnectionState.CONNECTING -> MediaConnectionState.CONNECTING
    PeerConnection.PeerConnectionState.CONNECTED -> MediaConnectionState.CONNECTED
    PeerConnection.PeerConnectionState.DISCONNECTED -> MediaConnectionState.DISCONNECTED
    PeerConnection.PeerConnectionState.FAILED -> MediaConnectionState.FAILED
    PeerConnection.PeerConnectionState.CLOSED -> MediaConnectionState.CLOSED
}

/**
 * Folds per-session states into the engine state. The worst session wins: a call is only CONNECTED
 * when every session is, since losing either direction makes it unusable.
 */
internal fun aggregateMediaState(sessions: Collection<MediaConnectionState>): MediaConnectionState = when {
    sessions.isEmpty() -> MediaConnectionState.NEW
    // Sessions are only ever closed by the engine as a whole; one closing underneath us is a failure.
    sessions.all { it == MediaConnectionState.CLOSED } -> MediaConnectionState.CLOSED
    sessions.any { it == MediaConnectionState.FAILED || it == MediaConnectionState.CLOSED } -> MediaConnectionState.FAILED
    sessions.any { it == MediaConnectionState.DISCONNECTED } -> MediaConnectionState.DISCONNECTED
    sessions.all { it == MediaConnectionState.CONNECTED } -> MediaConnectionState.CONNECTED
    sessions.all { it == MediaConnectionState.NEW } -> MediaConnectionState.NEW
    else -> MediaConnectionState.CONNECTING
}
