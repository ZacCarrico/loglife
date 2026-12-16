"""LogLife backend, phase 1: hand out signed upload URLs for voice recordings.

The Android app never holds Google Cloud credentials. It signs in with Google,
sends its ID token here, and gets back a short-lived signed URL that lets it
PUT one recording into the private recordings bucket. The audio is kept
indefinitely; nothing in this service deletes or overwrites a recording.

Configuration (environment variables):
  RECORDINGS_BUCKET        Bucket name, e.g. "loglife-recordings-1234". Required.
  ALLOWED_AUDIENCES        Comma-separated OAuth client IDs the app's ID token
                           may be issued for (the Web client ID passed to
                           requestIdToken). Required.
  ALLOWED_EMAILS           Comma-separated Google accounts allowed to upload.
                           Required, so a stranger with a Google account can't.
  SIGNED_URL_TTL_SECONDS   How long an upload URL stays valid. Default 900.
  MAX_UPLOAD_BYTES         Largest recording accepted. Default 200 MB.
"""

from __future__ import annotations

import dataclasses
import datetime as dt
import logging
import os
import re
from typing import Callable, Mapping, Protocol

from flask import Flask, jsonify, request

log = logging.getLogger("loglife")

UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
ALLOWED_CONTENT_TYPES = {"audio/mp4", "audio/m4a", "audio/aac"}
GOOGLE_ISSUERS = {"accounts.google.com", "https://accounts.google.com"}


@dataclasses.dataclass(frozen=True)
class Config:
    bucket: str
    allowed_audiences: frozenset[str]
    allowed_emails: frozenset[str]
    url_ttl_seconds: int = 900
    max_upload_bytes: int = 200 * 1024 * 1024

    @staticmethod
    def from_env(env: Mapping[str, str] = os.environ) -> "Config":
        def csv(name: str) -> frozenset[str]:
            values = {v.strip() for v in env.get(name, "").split(",") if v.strip()}
            if not values:
                raise RuntimeError(f"{name} must be set")
            return frozenset(values)

        bucket = env.get("RECORDINGS_BUCKET", "").strip()
        if not bucket:
            raise RuntimeError("RECORDINGS_BUCKET must be set")
        return Config(
            bucket=bucket,
            allowed_audiences=csv("ALLOWED_AUDIENCES"),
            allowed_emails=frozenset(e.lower() for e in csv("ALLOWED_EMAILS")),
            url_ttl_seconds=int(env.get("SIGNED_URL_TTL_SECONDS", "900")),
            max_upload_bytes=int(env.get("MAX_UPLOAD_BYTES", str(200 * 1024 * 1024))),
        )


class AuthError(Exception):
    """The caller is not signed in, or not someone allowed to upload."""


class UrlSigner(Protocol):
    def __call__(
        self, bucket: str, object_name: str, headers: dict[str, str], ttl_seconds: int
    ) -> str: ...


TokenVerifier = Callable[[str], Mapping[str, object]]


def google_token_verifier() -> TokenVerifier:
    """Checks the signature and expiry of a Google ID token."""
    from google.auth.transport import requests as google_requests
    from google.oauth2 import id_token

    session = google_requests.Request()

    def verify(token: str) -> Mapping[str, object]:
        # Audience is checked by the caller against ALLOWED_AUDIENCES.
        return id_token.verify_oauth2_token(token, session, audience=None)

    return verify


def gcs_url_signer() -> UrlSigner:
    """Signs V4 PUT URLs with the service's own identity.

    On Cloud Run there is no private key, so signing goes through the IAM
    signBlob API. The runtime service account needs
    roles/iam.serviceAccountTokenCreator on itself (see docs/gcp-setup.md).
    """
    import google.auth
    from google.auth.transport import requests as google_requests
    from google.cloud import storage
    from google.oauth2 import service_account

    credentials, project = google.auth.default(
        scopes=["https://www.googleapis.com/auth/cloud-platform"]
    )
    client = storage.Client(project=project, credentials=credentials)

    def sign(bucket: str, object_name: str, headers: dict[str, str], ttl_seconds: int) -> str:
        if not credentials.valid:
            credentials.refresh(google_requests.Request())
        blob = client.bucket(bucket).blob(object_name)
        kwargs: dict[str, object] = {}
        if not isinstance(credentials, service_account.Credentials):
            # No private key here (Cloud Run, gcloud user login): sign via IAM.
            kwargs = {
                "service_account_email": credentials.service_account_email,
                "access_token": credentials.token,
            }
        return blob.generate_signed_url(
            version="v4",
            expiration=dt.timedelta(seconds=ttl_seconds),
            method="PUT",
            headers=headers,
            **kwargs,
        )

    return sign


def check_caller(claims: Mapping[str, object], config: Config) -> str:
    """Returns the caller's email if the token claims allow an upload."""
    if claims.get("iss") not in GOOGLE_ISSUERS:
        raise AuthError("token not issued by Google")
    if claims.get("aud") not in config.allowed_audiences:
        raise AuthError("token issued for another app")
    email = str(claims.get("email", "")).lower()
    if not email or claims.get("email_verified") not in (True, "true"):
        raise AuthError("token has no verified email")
    if email not in config.allowed_emails:
        raise AuthError("account not allowed")
    return email


def object_name_for(recording_id: str, recorded_at: dt.datetime) -> str:
    """recordings/2026/12/16/20261216T100500_<id>.m4a, in the phone's local time.

    The name depends only on the recording, so a retried upload of the same
    recording targets the same object, and the bucket's no-overwrite
    precondition turns a duplicate into a harmless 412.
    """
    stamp = recorded_at.strftime("%Y%m%dT%H%M%S")
    return f"recordings/{recorded_at:%Y/%m/%d}/{stamp}_{recording_id}.m4a"


def parse_upload_request(body: object, config: Config) -> dict[str, object]:
    if not isinstance(body, dict):
        raise ValueError("body must be a JSON object")

    recording_id = str(body.get("recording_id", "")).lower()
    if not UUID_RE.match(recording_id):
        raise ValueError("recording_id must be a UUID")

    try:
        recorded_at = dt.datetime.fromisoformat(str(body.get("recorded_at", "")))
    except ValueError as exc:
        raise ValueError("recorded_at must be an ISO-8601 timestamp") from exc
    if recorded_at.tzinfo is None:
        raise ValueError("recorded_at must include a UTC offset")

    content_type = str(body.get("content_type", "audio/mp4"))
    if content_type not in ALLOWED_CONTENT_TYPES:
        raise ValueError(f"content_type must be one of {sorted(ALLOWED_CONTENT_TYPES)}")

    duration_ms = body.get("duration_ms", 0)
    size_bytes = body.get("size_bytes", 0)
    if not isinstance(duration_ms, int) or duration_ms < 0:
        raise ValueError("duration_ms must be a non-negative integer")
    if not isinstance(size_bytes, int) or not 0 < size_bytes <= config.max_upload_bytes:
        raise ValueError(f"size_bytes must be between 1 and {config.max_upload_bytes}")

    return {
        "recording_id": recording_id,
        "recorded_at": recorded_at,
        "content_type": content_type,
        "duration_ms": duration_ms,
        "size_bytes": size_bytes,
    }


def create_app(
    config: Config | None = None,
    verify_token: TokenVerifier | None = None,
    sign_url: UrlSigner | None = None,
    now: Callable[[], dt.datetime] = lambda: dt.datetime.now(dt.timezone.utc),
) -> Flask:
    app = Flask(__name__)
    config = config or Config.from_env()
    verify_token = verify_token or google_token_verifier()
    sign_url = sign_url or gcs_url_signer()

    def authenticate() -> str:
        header = request.headers.get("Authorization", "")
        if not header.startswith("Bearer "):
            raise AuthError("missing bearer token")
        try:
            claims = verify_token(header.removeprefix("Bearer ").strip())
        except Exception as exc:  # expired, bad signature, malformed
            raise AuthError("invalid token") from exc
        return check_caller(claims, config)

    @app.errorhandler(AuthError)
    def on_auth_error(exc: AuthError):
        log.warning("auth rejected: %s", exc)
        return jsonify(error="unauthorized"), 401

    @app.get("/healthz")
    def healthz():
        return jsonify(status="ok")

    @app.post("/v1/recordings/upload-url")
    def upload_url():
        email = authenticate()
        try:
            req = parse_upload_request(request.get_json(silent=True), config)
        except ValueError as exc:
            return jsonify(error=str(exc)), 400

        object_name = object_name_for(req["recording_id"], req["recorded_at"])
        # Every header here is part of the signature, so the app must send
        # them exactly. x-goog-if-generation-match: 0 means "only create";
        # GCS answers 412 instead of overwriting an existing recording.
        headers = {
            "Content-Type": req["content_type"],
            "x-goog-if-generation-match": "0",
            "x-goog-meta-recording-id": req["recording_id"],
            "x-goog-meta-recorded-at": req["recorded_at"].isoformat(),
            "x-goog-meta-duration-ms": str(req["duration_ms"]),
        }
        url = sign_url(config.bucket, object_name, headers, config.url_ttl_seconds)
        expires_at = now() + dt.timedelta(seconds=config.url_ttl_seconds)
        log.info("upload url issued for %s object=%s", email, object_name)
        return jsonify(
            upload_url=url,
            method="PUT",
            headers=headers,
            object_name=object_name,
            gcs_uri=f"gs://{config.bucket}/{object_name}",
            expires_at=expires_at.isoformat(),
        )

    return app


if __name__ == "__main__":  # local run: python main.py
    logging.basicConfig(level=logging.INFO)
    create_app().run(host="0.0.0.0", port=int(os.environ.get("PORT", "8080")))
