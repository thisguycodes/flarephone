# flarephone.app

Static files on Cloudflare, deployed by GitHub Actions on every change to `main`:

- `/pair`: the link in the code with which another phone gets the messages. A camera app opens it in Flarephone. This
  page is for a phone without the app, or with the app only in the work profile. What follows the `#` never reaches the server.
- `/.well-known/assetlinks.json`: lets Android open that link in the app. The fingerprints are those of Google Play's
  three app signing keys: the classical one for older phones, and the classical and the post-quantum one of the
  hybrid signature that Android 17 checks. A new application id needs an entry of its own.
