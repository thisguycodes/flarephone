# flarephone.app

Static files on Cloudflare, deployed by GitHub Actions on every change to `main`:

- `/pair`: the link in the code that hands the backup key to another phone. The app opens it; this page is for
  browsers. What follows the `#` never reaches the server.
- `/.well-known/assetlinks.json`: lets Android open that link in the app. The fingerprint is that of Google Play's
  app signing key. A new application id needs an entry of its own.
