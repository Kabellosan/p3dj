#!/usr/bin/env bash
# One-time setup, run by the app's owner in Google Cloud Shell. Makes the robot account that lets this
# repository's GitHub Actions (and nothing else) send test versions to Google Play. No key file is made:
# GitHub proves who it is each time. Free, no billing account needed. Safe to run again.
set -euo pipefail

PROJECT=radio-dj-px-7k3q
REPO_ID=1466391839            # Kabellosan/p3dj; the number stays the same if the repository is renamed
ROBOT=play-upload@$PROJECT.iam.gserviceaccount.com
export CLOUDSDK_CORE_DISABLE_PROMPTS=1

step() { echo; echo "== $*"; }
retry() { for _ in 1 2 3 4 5 6 7 8; do "$@" && return; echo "   not ready yet, trying again in 10 s"; sleep 10; done; "$@"; }

step "1/4 Project"
gcloud projects describe $PROJECT >/dev/null 2>&1 || gcloud projects create $PROJECT --name="Radio DJ Px"
NUMBER=$(gcloud projects describe $PROJECT --format='value(projectNumber)')

step "2/4 Switching on the services it needs (takes a minute)"
retry gcloud services enable androidpublisher.googleapis.com iam.googleapis.com iamcredentials.googleapis.com \
  sts.googleapis.com --project=$PROJECT

step "3/4 Robot account"
gcloud iam service-accounts describe $ROBOT --project=$PROJECT >/dev/null 2>&1 ||
  retry gcloud iam service-accounts create play-upload --display-name="Play uploads from GitHub" --project=$PROJECT

step "4/4 Letting GitHub use it"
pool=(--location=global --project=$PROJECT)
gcloud iam workload-identity-pools describe github "${pool[@]}" >/dev/null 2>&1 ||
  retry gcloud iam workload-identity-pools create github --display-name="GitHub" "${pool[@]}"
gcloud iam workload-identity-pools providers describe p3dj --workload-identity-pool=github "${pool[@]}" >/dev/null 2>&1 ||
  retry gcloud iam workload-identity-pools providers create-oidc p3dj --workload-identity-pool=github "${pool[@]}" \
    --issuer-uri=https://token.actions.githubusercontent.com \
    --attribute-mapping="google.subject=assertion.sub,attribute.repository_id=assertion.repository_id" \
    --attribute-condition="assertion.repository_id == '$REPO_ID'"
retry gcloud iam service-accounts add-iam-policy-binding $ROBOT --project=$PROJECT \
  --role=roles/iam.workloadIdentityUser \
  --member="principalSet://iam.googleapis.com/projects/$NUMBER/locations/global/workloadIdentityPools/github/attribute.repository_id/$REPO_ID" >/dev/null

echo
echo "ALL DONE. Send Claude this number: $NUMBER"
