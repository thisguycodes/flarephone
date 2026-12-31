#!/usr/bin/env bash
# One-time setup for publishing from GitHub Actions; see docs/PUBLISHING.md.
#
#   scripts/setup-publishing.sh <google account> <new Google Cloud project id>
#
# Creates the upload key and stores it as GitHub secrets, and lets this repository's main branch
# act as a Google service account without a stored Google key. Safe to run again: it keeps what
# exists. A new project's permissions can take several minutes to apply; if one is denied, wait and
# run it again.
set -euo pipefail

[ $# -eq 2 ] || { echo "usage: $0 <google account> <new Google Cloud project id>" >&2; exit 1; }
export CLOUDSDK_CORE_ACCOUNT=$1 CLOUDSDK_CORE_PROJECT=$2 CLOUDSDK_CORE_DISABLE_PROMPTS=1
repo=thisguycodes/flarephone
account=play-publisher@$2.iam.gserviceaccount.com

gcloud auth print-access-token >/dev/null || { echo "Run: gcloud auth login $1" >&2; exit 1; }
[ "$(gh api "repos/$repo" --jq .permissions.admin)" = true ] || { echo "gh needs an admin of $repo" >&2; exit 1; }
exists() { "$@" >/dev/null 2>&1; }

echo "== Google Cloud project $2"
exists gcloud projects describe "$2" || gcloud projects create "$2" --name=Flarephone
gcloud services enable androidpublisher.googleapis.com iamcredentials.googleapis.com sts.googleapis.com iam.googleapis.com
exists gcloud iam service-accounts describe "$account" ||
  gcloud iam service-accounts create play-publisher --display-name="Flarephone publisher"

echo "== Trust between GitHub and Google"
exists gcloud iam workload-identity-pools describe github --location=global ||
  gcloud iam workload-identity-pools create github --location=global
exists gcloud iam workload-identity-pools providers describe flarephone \
  --location=global --workload-identity-pool=github ||
  gcloud iam workload-identity-pools providers create-oidc flarephone \
  --location=global --workload-identity-pool=github \
  --issuer-uri=https://token.actions.githubusercontent.com \
  --attribute-mapping=google.subject=assertion.sub,attribute.repository_id=assertion.repository_id \
  --attribute-condition="assertion.repository_id == '$(gh api "repos/$repo" --jq .id)' && assertion.ref == 'refs/heads/main'"
pool=$(gcloud iam workload-identity-pools describe github --location=global --format='value(name)')
gcloud iam service-accounts add-iam-policy-binding "$account" \
  --role=roles/iam.workloadIdentityUser \
  --member="principalSet://iam.googleapis.com/$pool/attribute.repository_id/$(gh api "repos/$repo" --jq .id)" >/dev/null

echo "== Upload key"
if gh secret list -R "$repo" | grep -q '^UPLOAD_KEYSTORE_PASSWORD'; then
  echo "Keeping the existing one; Google Play accepts no other."
else
  tmp=$(mktemp -d)
  trap 'rm -rf "$tmp"' EXIT
  password=$(openssl rand -hex 24)
  openssl req -x509 -newkey rsa:4096 -nodes -days 10950 -subj "/CN=Flarephone upload key" \
    -keyout "$tmp/key.pem" -out "$tmp/cert.pem" 2>/dev/null
  openssl pkcs12 -export -name upload -inkey "$tmp/key.pem" -in "$tmp/cert.pem" \
    -keypbe AES-256-CBC -certpbe AES-256-CBC -macalg sha256 -passout "pass:$password" -out "$tmp/upload.p12"
  base64 < "$tmp/upload.p12" | tr -d '\n' | gh secret set UPLOAD_KEYSTORE -R "$repo"
  printf %s "$password" | gh secret set UPLOAD_KEYSTORE_PASSWORD -R "$repo"
fi

gh variable set PLAY_IDENTITY_PROVIDER -R "$repo" --body "$pool/providers/flarephone"
gh variable set PLAY_SERVICE_ACCOUNT -R "$repo" --body "$account"

echo
echo "Done. Service account to invite in the Play Console: $account"
