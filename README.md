<img src="android/store/en-US/images/icon.png" alt="" width="128">

# Flarephone

A phone app for Android whose calls run over Cloudflare Realtime (SIP dial-in and WebRTC), with SMS
and MMS relayed by a backend.

| Path | What |
|---|---|
| [`android/`](android/README.md) | The Android app. Runs without a server in its `mock` flavor. |
| [`backend/`](backend/README.md) | The backend: a Cloudflare Worker with one Durable Object per person |
| [`web/`](web/README.md) | The website flarephone.app: the page behind the link in a pairing code |
| [`docs/backend-api.yaml`](docs/backend-api.yaml) | OpenAPI 3.1: the contract between the app and the backend (normative) |
| [`docs/backend-api.md`](docs/backend-api.md) | Call and message flows, and what the backend does at Cloudflare and the phone provider |

The backend has a demo in place of the phone network: no text or call reaches a real phone yet. File
references to `docs/backend-api.*` in the code are relative to this directory.
