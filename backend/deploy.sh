#!/usr/bin/env bash
# Builds and deploys the LogLife backend to Cloud Run.
# Run the one-time setup in docs/gcp-setup.md first. This script only deploys
# the service; it does not create buckets, service accounts or permissions.
set -euo pipefail

: "${PROJECT_ID:?set PROJECT_ID}"
: "${REGION:=us-central1}"
: "${BUCKET:?set BUCKET (the recordings bucket name)}"
: "${WEB_CLIENT_ID:?set WEB_CLIENT_ID (the OAuth Web client ID the app uses)}"
: "${ALLOWED_EMAILS:?set ALLOWED_EMAILS (your Google account email)}"
SERVICE_ACCOUNT="loglife-backend@${PROJECT_ID}.iam.gserviceaccount.com"

cd "$(dirname "$0")"

# gcloud's env-var flag splits on commas, so use ^@^ as the separator to keep
# comma-separated lists intact.
gcloud run deploy loglife-backend \
  --project "$PROJECT_ID" \
  --region "$REGION" \
  --source . \
  --service-account "$SERVICE_ACCOUNT" \
  --allow-unauthenticated \
  --min-instances 0 \
  --max-instances 2 \
  --set-env-vars "^@^RECORDINGS_BUCKET=${BUCKET}@ALLOWED_AUDIENCES=${WEB_CLIENT_ID}@ALLOWED_EMAILS=${ALLOWED_EMAILS}"

gcloud run services describe loglife-backend \
  --project "$PROJECT_ID" --region "$REGION" --format 'value(status.url)'
