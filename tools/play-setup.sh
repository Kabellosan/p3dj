#!/usr/bin/env bash
# One-time setup, run by the app's owner in Google Cloud Shell. Makes the robot account that lets this
# repository's GitHub Actions (and nothing else) send test versions to Google Play. No key file is made:
# GitHub proves who it is each time. Free, no billing account needed. Safe to run again.
#
# Afterwards, invite the robot's address in Play Console (Users and permissions), for this app only, with:
#   View app information, Release apps to testing tracks, and, until the app has been published for the
#   first time, Edit and delete draft apps. Without the last one Google refuses the final step (403).
set -Eeuo pipefail

PROJECT=radio-dj-px-7k3q
REPO_ID=1466391839            # Kabellosan/p3dj; the number stays the same if the repository is renamed
ROBOT=play-upload@$PROJECT.iam.gserviceaccount.com
export CLOUDSDK_CORE_DISABLE_PROMPTS=1

NOW=start
step() { NOW=$1; echo; echo "== $1"; }
trap 'echo; echo "STOPPED at: $NOW. Send Claude a screenshot of this."' ERR

# Tries for up to 2 minutes, because Google needs a moment before new things can be used.
retry() {
  for _ in {1..12}; do "$@" && return; echo "   not ready yet, trying again in 10 s"; sleep 10; done
  return 1
}
# ensure NAME CHECK-COMMAND -- CREATE-COMMAND: makes it unless it's there. Looks again before every try,
# since a create can report an error and still have worked.
ensure() {
  local name=$1 check=(); shift
  while [ "$1" != -- ]; do check+=("$1"); shift; done; shift
  echo "   $name"
  for _ in {1..12}; do
    "${check[@]}" >/dev/null 2>&1 && return
    "$@" || echo "   not ready yet, trying again"
    sleep 5
  done
  "${check[@]}"
}

# All in one function, so that bash has read the whole script before gcloud can touch its input.
main() {
  step "1/4 Project"
  ensure "project $PROJECT" gcloud projects describe $PROJECT -- \
    gcloud projects create $PROJECT --name="Radio DJ Px"
  NUMBER=$(gcloud projects describe $PROJECT --format='value(projectNumber)')

  step "2/4 Switching on the services it needs (takes a minute)"
  retry gcloud services enable androidpublisher.googleapis.com iam.googleapis.com iamcredentials.googleapis.com \
    sts.googleapis.com --project=$PROJECT

  step "3/4 Robot account"
  ensure "$ROBOT" gcloud iam service-accounts describe $ROBOT --project=$PROJECT -- \
    gcloud iam service-accounts create play-upload --display-name="Play uploads from GitHub" --project=$PROJECT

  step "4/4 Letting GitHub use it"
  pool=(--location=global --project=$PROJECT)
  ensure "GitHub sign-in, part 1" gcloud iam workload-identity-pools describe github "${pool[@]}" -- \
    gcloud iam workload-identity-pools create github --display-name="GitHub" "${pool[@]}"
  ensure "GitHub sign-in, part 2" \
    gcloud iam workload-identity-pools providers describe p3dj --workload-identity-pool=github "${pool[@]}" -- \
    gcloud iam workload-identity-pools providers create-oidc p3dj --workload-identity-pool=github "${pool[@]}" \
      --issuer-uri=https://token.actions.githubusercontent.com \
      --attribute-mapping="google.subject=assertion.sub,attribute.repository_id=assertion.repository_id" \
      --attribute-condition="assertion.repository_id == '$REPO_ID'"
  echo "   permission for this repository"
  retry gcloud iam service-accounts add-iam-policy-binding $ROBOT --project=$PROJECT \
    --role=roles/iam.workloadIdentityUser --format=none \
    --member="principalSet://iam.googleapis.com/projects/$NUMBER/locations/global/workloadIdentityPools/github/attribute.repository_id/$REPO_ID"

  echo
  echo "ALL DONE. Send Claude this number: $NUMBER"
}
main </dev/null
