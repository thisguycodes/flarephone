package codes.thisguy.apps.flarephone.backend

import kotlinx.serialization.json.Json

/**
 * The single JSON configuration for everything that speaks the backend wire format (REST bodies,
 * the call event WebSocket, error bodies, tests).
 */
val BackendJson: Json = Json {
    ignoreUnknownKeys = true
    classDiscriminator = "type"
    // `platform = "android"` and other defaults must reach the server.
    encodeDefaults = true
    // Optional fields are omitted rather than sent as null; absent ones decode to null.
    explicitNulls = false
    // An enum value added server-side later degrades to the field default instead of failing.
    coerceInputValues = true
}
