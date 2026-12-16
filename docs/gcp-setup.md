# Google Cloud setup for voice entries (phase 1)

Phase 1 records a voice entry on the phone and keeps the audio in a private
Cloud Storage bucket for good. Nothing is transcribed or written to the
journal yet; that is phase 2.

```
phone ──(Google ID token)──▶ backend on Cloud Run ──▶ signed upload URL
phone ──(PUT .m4a with that URL)──────────────────▶ gs://<bucket>/recordings/2026/12/16/20261216T100500_<id>.m4a
```

The phone never holds cloud credentials. The backend checks that the caller
is signed in with an allowed Google account, then hands out a URL that is good
for 15 minutes and can only create one new object; it can't read, overwrite
or delete anything.

These steps are one-time. They create billable resources in your project, so
they are written for you to run rather than run automatically.

## 0. Pick names

```bash
export PROJECT_ID=your-gcp-project      # the project that holds LogLife's OAuth clients
export REGION=us-central1
export BUCKET=loglife-recordings-$PROJECT_ID   # bucket names are global; change if taken
export ALLOWED_EMAILS=you@gmail.com            # the Google account you sign in to LogLife with
export WEB_CLIENT_ID=401844581698-7cdsqunp7ebuiu8kbir5ko7jq63mraa0.apps.googleusercontent.com
gcloud config set project "$PROJECT_ID"
```

`WEB_CLIENT_ID` is the value of `GoogleAuthManager.WEB_CLIENT_ID` in the app.
In **APIs & Services > Credentials** it should be listed as a
**Web application** client, in the same project as the app's Android client.
The phone's ID token is issued for this client, and the backend rejects any
other.

## 1. Turn on the APIs

```bash
gcloud services enable \
  run.googleapis.com \
  cloudbuild.googleapis.com \
  artifactregistry.googleapis.com \
  iamcredentials.googleapis.com \
  storage.googleapis.com
```

`iamcredentials` is what lets the backend sign upload URLs without a key file.

## 2. Create the recordings bucket

```bash
gcloud storage buckets create "gs://$BUCKET" \
  --location="$REGION" \
  --uniform-bucket-level-access \
  --public-access-prevention \
  --enable-autoclass \
  --soft-delete-duration=30d
```

- **Private**: public access prevention is on, and access is by IAM only.
- **Kept indefinitely**: no lifecycle rule, so nothing is ever deleted
  automatically. Soft delete keeps anything deleted by hand recoverable for
  30 days.
- **Autoclass** moves recordings nobody touches to cheaper storage classes on
  its own. Speech at 64 kbps is about half a megabyte a minute.

## 3. Create the backend's service account

```bash
gcloud iam service-accounts create loglife-backend --display-name="LogLife backend"
export SA="loglife-backend@$PROJECT_ID.iam.gserviceaccount.com"

# Can create new objects in this bucket only (no read, no delete).
gcloud storage buckets add-iam-policy-binding "gs://$BUCKET" \
  --member="serviceAccount:$SA" --role=roles/storage.objectCreator

# Can sign URLs as itself. Cloud Run has no private key, so signing goes
# through the IAM signBlob API, which needs this role on its own account.
gcloud iam service-accounts add-iam-policy-binding "$SA" \
  --member="serviceAccount:$SA" --role=roles/iam.serviceAccountTokenCreator
```

A signed URL can do only what its signer can do, so upload URLs inherit the
create-only limit.

## 4. Deploy the backend

```bash
cd backend
PROJECT_ID=$PROJECT_ID REGION=$REGION BUCKET=$BUCKET \
  WEB_CLIENT_ID=$WEB_CLIENT_ID ALLOWED_EMAILS=$ALLOWED_EMAILS ./deploy.sh
```

The last line it prints is the service URL, like
`https://loglife-backend-abc123-uc.a.run.app`.

The service is deployed with `--allow-unauthenticated` on purpose: Cloud
Run's own sign-in check expects a token made for the service URL, which
Google Sign-In on Android doesn't produce. The backend checks the app's
Google ID token itself and only answers the accounts in `ALLOWED_EMAILS`.

Check it's up:

```bash
curl "$(gcloud run services describe loglife-backend --region $REGION --format 'value(status.url)')/healthz"
# {"status":"ok"}
```

If the first deploy fails with a Cloud Build permission error, the project's
default build service account is missing a role; the error names it, and
granting that role and rerunning `deploy.sh` is enough.

## 5. Point the app at it

Add the service URL to `local.properties` in the repo root (this file is not
committed):

```properties
loglife.backendUrl=https://loglife-backend-abc123-uc.a.run.app
```

Then build and install as usual (`./gradlew installDebug`).

## 6. Try it

1. Open LogLife and sign in (if uploads later say "Sign in again", sign out
   in Settings and back in, so Google issues the new ID token).
2. Tap **Record**, allow the microphone (and notifications, for the Stop
   button), speak for a few seconds and tap **Stop**. You can also lock the
   phone while recording and stop from the notification.
3. The voice entry card says the recording is uploading, then
   "All recordings uploaded".
4. See it in the bucket:

   ```bash
   gcloud storage ls -r "gs://$BUCKET/recordings/"
   gcloud storage objects describe "gs://$BUCKET/recordings/…/….m4a" --format="yaml(metadata)"
   ```

Offline recordings wait on the phone and upload by themselves once there's a
connection.

## Running the backend tests

```bash
cd backend
python3 -m venv .venv && . .venv/bin/activate
pip install -r requirements-dev.txt
pytest -q
```
