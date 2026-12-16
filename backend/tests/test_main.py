import datetime as dt
import sys
from pathlib import Path
from urllib.parse import parse_qs, urlparse

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import main  # noqa: E402

CLIENT_ID = "web-client.apps.googleusercontent.com"
EMAIL = "owner@example.com"
RECORDING_ID = "0b5c3f8e-6a2d-4c1e-9f7a-2d8e4b6c1a90"
FIXED_NOW = dt.datetime(2026, 12, 16, 16, 5, tzinfo=dt.timezone.utc)


def good_claims(**overrides):
    claims = {
        "iss": "https://accounts.google.com",
        "aud": CLIENT_ID,
        "email": EMAIL,
        "email_verified": True,
    }
    claims.update(overrides)
    return claims


@pytest.fixture
def config():
    return main.Config(
        bucket="test-bucket",
        allowed_audiences=frozenset({CLIENT_ID}),
        allowed_emails=frozenset({EMAIL}),
    )


@pytest.fixture
def signed_calls():
    return []


@pytest.fixture
def make_client(config, signed_calls):
    def factory(claims=None, verify_error=None):
        def verify(token):
            if verify_error:
                raise verify_error
            assert token == "good-token"
            return claims if claims is not None else good_claims()

        def sign(bucket, object_name, headers, ttl):
            signed_calls.append((bucket, object_name, dict(headers), ttl))
            return f"https://storage.googleapis.com/{bucket}/{object_name}?X-Goog-Signature=abc"

        app = main.create_app(config, verify_token=verify, sign_url=sign, now=lambda: FIXED_NOW)
        return app.test_client()

    return factory


def upload_body(**overrides):
    body = {
        "recording_id": RECORDING_ID,
        "recorded_at": "2026-12-16T10:05:00-06:00",
        "content_type": "audio/mp4",
        "duration_ms": 42_000,
        "size_bytes": 350_000,
    }
    body.update(overrides)
    return body


def post(client, body, token="good-token"):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    return client.post("/v1/recordings/upload-url", json=body, headers=headers)


def test_healthz(make_client):
    assert make_client().get("/healthz").get_json() == {"status": "ok"}


def test_issues_upload_url_in_local_date_folder(make_client, signed_calls):
    resp = post(make_client(), upload_body())
    assert resp.status_code == 200
    data = resp.get_json()

    expected = f"recordings/2026/12/16/20261216T100500_{RECORDING_ID}.m4a"
    assert data["object_name"] == expected
    assert data["gcs_uri"] == f"gs://test-bucket/{expected}"
    assert data["method"] == "PUT"
    assert data["expires_at"] == "2026-12-16T16:20:00+00:00"

    bucket, object_name, headers, ttl = signed_calls[0]
    assert (bucket, object_name, ttl) == ("test-bucket", expected, 900)
    # What the app is told to send is exactly what was signed.
    assert headers == data["headers"]
    assert headers["x-goog-if-generation-match"] == "0"
    assert headers["Content-Type"] == "audio/mp4"
    assert headers["x-goog-meta-recorded-at"] == "2026-12-16T10:05:00-06:00"


def test_same_recording_always_gets_same_object(make_client):
    client = make_client()
    first = post(client, upload_body()).get_json()["object_name"]
    second = post(client, upload_body()).get_json()["object_name"]
    assert first == second


def test_late_night_recording_uses_phone_date_not_utc(make_client):
    # 11:30 PM in Chicago is already the next day in UTC.
    data = post(make_client(), upload_body(recorded_at="2026-12-16T23:30:00-06:00")).get_json()
    assert data["object_name"].startswith("recordings/2026/12/16/20261216T233000_")


@pytest.mark.parametrize("token", [None, ""])
def test_rejects_missing_token(make_client, token):
    assert post(make_client(), upload_body(), token=token).status_code == 401


def test_rejects_invalid_token(make_client):
    client = make_client(verify_error=ValueError("Token expired"))
    resp = post(client, upload_body())
    assert resp.status_code == 401
    assert resp.get_json() == {"error": "unauthorized"}


@pytest.mark.parametrize(
    "claims",
    [
        good_claims(email="stranger@example.com"),
        good_claims(aud="someone-elses-app"),
        good_claims(iss="https://evil.example.com"),
        good_claims(email_verified=False),
        good_claims(email=""),
    ],
)
def test_rejects_callers_who_are_not_allowed(make_client, signed_calls, claims):
    assert post(make_client(claims=claims), upload_body()).status_code == 401
    assert signed_calls == []


def test_email_match_ignores_case(make_client):
    assert post(make_client(claims=good_claims(email="Owner@Example.com")), upload_body()).status_code == 200


@pytest.mark.parametrize(
    "overrides",
    [
        {"recording_id": "../../etc/passwd"},
        {"recording_id": "not-a-uuid"},
        {"recorded_at": "yesterday"},
        {"recorded_at": "2026-12-16T10:05:00"},  # no offset
        {"content_type": "text/html"},
        {"size_bytes": 0},
        {"size_bytes": 500 * 1024 * 1024},
        {"size_bytes": "big"},
        {"duration_ms": -1},
    ],
)
def test_rejects_bad_requests(make_client, signed_calls, overrides):
    resp = post(make_client(), upload_body(**overrides))
    assert resp.status_code == 400
    assert signed_calls == []


def test_rejects_non_object_body(make_client):
    client = make_client()
    resp = client.post(
        "/v1/recordings/upload-url",
        data="[]",
        content_type="application/json",
        headers={"Authorization": "Bearer good-token"},
    )
    assert resp.status_code == 400


def test_config_from_env_requires_everything():
    with pytest.raises(RuntimeError):
        main.Config.from_env({"RECORDINGS_BUCKET": "b", "ALLOWED_AUDIENCES": "a"})
    cfg = main.Config.from_env(
        {
            "RECORDINGS_BUCKET": "b",
            "ALLOWED_AUDIENCES": "a, c",
            "ALLOWED_EMAILS": "Me@Example.com",
            "SIGNED_URL_TTL_SECONDS": "300",
        }
    )
    assert cfg.allowed_audiences == {"a", "c"}
    assert cfg.allowed_emails == {"me@example.com"}
    assert cfg.url_ttl_seconds == 300


def test_real_v4_signature_covers_no_overwrite_header():
    """Signs offline with a throwaway key to check the URL GCS would get."""
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import rsa
    from google.cloud import storage
    from google.oauth2 import service_account

    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    ).decode()
    creds = service_account.Credentials.from_service_account_info(
        {
            "type": "service_account",
            "client_email": "signer@test-project.iam.gserviceaccount.com",
            "private_key": pem,
            "token_uri": "https://oauth2.googleapis.com/token",
        }
    )
    client = storage.Client(project="test-project", credentials=creds)
    blob = client.bucket("test-bucket").blob("recordings/2026/12/16/x.m4a")
    url = blob.generate_signed_url(
        version="v4",
        expiration=dt.timedelta(seconds=900),
        method="PUT",
        headers={"Content-Type": "audio/mp4", "x-goog-if-generation-match": "0"},
    )
    query = parse_qs(urlparse(url).query)
    signed = query["X-Goog-SignedHeaders"][0].split(";")
    assert "x-goog-if-generation-match" in signed
    assert "content-type" in signed
    assert query["X-Goog-Expires"] == ["900"]
