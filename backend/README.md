# api.flarephone.app

The backend of the app: a Cloudflare Worker and one Durable Object for each person. The contract is
[`docs/backend-api.yaml`](../docs/backend-api.yaml).

The other party is a demo (`src/demo.ts`). Everybody has the same two invented numbers, and nothing reaches a real phone:

| | |
|---|---|
| Call any number | is answered after 3 s; you hear yourself, by way of Cloudflare's media server |
| Call +1 202 555 0101 | the same, and it calls you back 10 s after you hang up |
| Call +1 202 555 0102, 0103 | is busy; never answers |
| Text any number | delivered after 2 s, a reply after 5 s |
| Text `call me` | that number calls you 10 s after the delivery |
| Text +1 202 555 0104 | fails |

Keypad tones and attachments are answered `501` for now.

| File | What |
|---|---|
| `src/index.ts` | Sign-in with Google, and the way to the object of the person |
| `src/person.ts` | The object: devices, queues, the one alarm for all limits |
| `src/tokens.ts` | The rules of the device token |
| `src/messages.ts` | Sending, status, receiving |
| `src/calls.ts` | The states of a call and its event streams |
| `src/sfu.ts` | The requests to Cloudflare's media server (Realtime SFU). The sound never passes through this code |
| `src/phone.ts`, `src/demo.ts` | What a phone provider has to do, and the demo |
| `src/seal.ts`, `src/push.ts`, `src/api.ts` | HPKE, FCM, the types and checks of the contract |

`sealFor` in `src/seal.ts` seals a message in two parts, but in one for a phone whose app is older than that. Both halves of this, there and in
the app's `Message.toRecord`, can go 30 days after every phone has a newer version.

The database holds sealed entries, public keys, hashes of tokens, ids and times. No number, text or name is stored or
logged. Whoever adds a log line must keep it that way.

## Working on it

    npm ci
    npm run check    # makes worker-configuration.d.ts, then checks the types
    npm test         # in workerd, without a network
    npm run dev      # on http://localhost:8787, with an invented Google and media server: see test/local.ts

Google, FCM and the media server are replaced in `test/fakes.ts` and `test/sfu.ts`. The latter checks every request and reply
against `test/sfu-api.json`, an extract of
[Cloudflare's definition of the API](https://developers.cloudflare.com/realtime/static/realtime-api-2024-05-21.yaml). The
Google login of the Worker (`federated_credentials`) works only when deployed.

## Setting it up, once

1. **Media server**: [create an SFU app](https://developers.cloudflare.com/realtime/sfu/get-started/#create-an-sfu-app). Its
   App ID goes into `wrangler.jsonc` (`SFU_APP_ID`), its App Secret into the Worker secret `SFU_SECRET`.
2. **Google project** with Firebase:
   - an OAuth client of the type *Web application*. Its id is `GOOGLE_CLIENT_ID`, and the app is built with the same one.
   - the Firebase Cloud Messaging API, and a service account with the role `roles/firebasecloudmessaging.admin`.
   - a workload identity provider that trusts this Worker, and may act as the service account, as
     [Cloudflare describes](https://developers.cloudflare.com/workers/configuration/federated-credentials/google-cloud/). So
     there is no key file.

   Client id, project, provider and service account go into `wrangler.jsonc`. They are public, but not secret.
3. **Worker secrets**, here in this directory. A deployment keeps them, and fails if one is missing:

       npx wrangler secret put SFU_SECRET
       npx wrangler secret put ALLOWED_DOMAINS

The address api.flarephone.app is attached to the Worker by hand and never by a deployment.

## Deploying

[`backend.yml`](../.github/workflows/backend.yml) tests every commit, also with the app's own code
([`LocalBackendTest`](../android/app/src/test/java/codes/thisguy/apps/flarephone/LocalBackendTest.kt)), as a part of
[`android.yml`](../.github/workflows/android.yml): the app is published only if the backend is in order. Every push to
`main` deploys it, so that the published app never meets an older backend; started by hand, it deploys the backend alone. It
fails if api.flarephone.app does not answer afterwards. It needs the secret `CLOUDFLARE_API_TOKEN` in GitHub > Settings >
Secrets and variables > Actions: an account token for *Specified Workers* > `flarephone-api` and `flarephone-web`, *Editor*.

A deployment cuts the event streams of calls. The app opens them again, and calls go on; an invented party that has not answered
yet is lost.

## Who may sign in

Everybody with an account of the Google Workspace domains in `ALLOWED_DOMAINS`, separated by spaces. To change it, run
`npx wrangler secret put ALLOWED_DOMAINS` with the **whole** new list. The ID token names the domain (`hd`) only for accounts that
the organization manages, so a private Google account with such an address stays out.

If the OAuth consent screen of the Google project is *Internal*, only accounts of its organization can sign in at all.

The domain counts when somebody signs in. A phone that is signed in stays so, also after the domain is taken off the list or
the Google account is closed: its token renews itself. What waits for a device is deleted 30 days after its last contact.
