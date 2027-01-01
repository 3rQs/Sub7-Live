# Gemini 4 Live Translate deployment notes

## Current Android transport status

The Android capture path supplies raw little-endian PCM16, mono, 16 kHz audio in 100 ms frames. This matches the Gemini 4 Live Translate audio input specification.

The current Android WebSocket client still targets the Gemini Developer API endpoint and accepts an API key. It is **not** the documented Vertex AI WebSocket transport for Gemini 4 Live Translate. Do not treat a successful APK build as proof that the live translation service is connected.

## Required production transport

For the Google Cloud Vertex AI WebSocket route:

- WebSocket endpoint: `wss://aiplatform.googleapis.com/ws/google.cloud.aiplatform.v1.LlmBidiService/BidiGenerateContent`
- Model resource: `projects/PROJECT_ID/locations/global/publishers/google/models/gemini-4-live-translate`
- Authentication: OAuth 2.0 bearer token with Vertex AI permissions.
- Setup: enable input/output transcription, request AUDIO response modality, and set target language to `th`.
- Input audio: `audio/pcm;rate=16000`, PCM16 mono, 100 ms frames.

## Security and deployment gate

The production design must keep service-account credentials on a trusted server (for example, Cloud Run with an attached service account). Never put a service-account JSON key or long-lived OAuth token in the Android APK.

The Android app must connect to an authenticated backend WebSocket bridge. The bridge obtains short-lived Google credentials using Application Default Credentials and proxies the bidirectional Live API session.

Before deployment, configure:

1. A Google Cloud project ID.
2. Vertex AI API enabled and model access/quota.
3. A Cloud Run service account with the minimum Vertex AI permissions.
4. Cloud Run deployment and an HTTPS/WSS service URL.
5. An app-side backend URL and user authentication policy.

No project ID, Cloud Run URL, or deployment credentials are currently configured in this repository. Therefore the backend and device-to-cloud integration remain unverified and must not be represented as deployed.

## Verification boundary

A passing Gradle/CI build verifies compilation and unit tests only. It does not verify MediaProjection behavior on a physical Android device, OAuth, Vertex AI model access, WebSocket streaming, or live subtitle latency.
