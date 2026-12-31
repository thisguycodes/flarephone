# Publishing

Every push to `main` that passes the checks is published as a private Google Play app of the
`thisguy.codes` Workspace: `codes.thisguy.apps.flarephone.internal`. Phones update from Google Play.
It is the `mock` flavor until there is a backend; switching the job to `bundleProdInternal` later is an
ordinary update.

Private apps can never become public. A public release would use the main id,
`codes.thisguy.apps.flarephone`.

## Setup, once

1. **Keys and access.** With [`gcloud`](https://cloud.google.com/sdk/docs/install) signed in to the
   Workspace account and `gh` signed in as an admin of the repository:

   ```sh
   gcloud auth login you@thisguy.codes
   ```

   ```sh
   android/scripts/setup-publishing.sh you@thisguy.codes flarephone-publishing
   ```

   The second argument is the id of a new Google Cloud project; it must be unused worldwide. No Google
   key is stored: GitHub proves that a job runs on this repository's `main`. The upload key exists only
   as a GitHub secret. If it is lost, Google can reset it.

   If a permission is denied right after the project was created, wait ten minutes and run the script
   again; it keeps what exists.

2. **First bundle.** Run the _Android_ workflow on `main` (Actions > Android > Run workflow) and
   download its `flarephone-<number>` artifact. Unzip it. The run itself fails at its last step, because
   the app is not in Google Play yet.

3. **First upload.** In the [Admin console](https://admin.google.com): Apps > Web and mobile apps > Add
   app > Add private Android app > Create. Title `Flarephone`, upload the `.aab`, accept Play App Signing.
   Make it available to the entire organization and set auto-update to high priority.

4. **Let the workflow publish.** Open the app there again > Make advanced edits, which opens the Play
   Console. Users and permissions > Invite new user: the service account the script printed. Under App
   permissions add Flarephone with the permission to release to production.

From then on every push to `main` publishes. Until then the publish job fails, on purpose.

The build number is the workflow's run number, so versions always go up.
