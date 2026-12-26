# PDF Compressor

An Android app (8.0 and later) that makes PDFs smaller entirely on the phone. PDFs are never
uploaded; the app only goes online to check for its own updates, and works without a connection.

**Download:** <https://github.com/vishnusathyanesan/malayalam-live-tv/releases/download/pdf-compressor/PdfCompressor.apk>

Choose a PDF in the app, or send one to it from another app's share menu. Pick a level, then save
or share the smaller copy. The original is never changed.

## How it works

- **Images** are scaled to the resolution they are shown at and saved as JPEG, only when that is
  clearly smaller: Light 220 dpi, Balanced 150 dpi, Strong 100 dpi (`CompressionLevel.kt`).
- **Text, fonts, links and bookmarks** are kept. Their data is only packed tighter, without loss.
- **Structure**: unused objects are dropped, identical images and fonts are stored once, and the
  file is written with compressed object streams (`CompactPdfWriter.kt`).
- The result is reopened and its pages counted before it is offered.

## Limits

- Password-protected or restricted PDFs are refused.
- A digital signature is not valid in the compressed copy; the app says so.
- CMYK, JPEG 2000 and black-and-white fax-type images are kept as they are.

## Updates

The app checks for a newer version each time it opens and offers to install it; the button at the
bottom checks on demand. Android always asks to confirm, and the first time to allow installs from
this app.

The *Build PDF Compressor* workflow publishes each build to the fixed `pdf-compressor` release,
replacing the APK there. The version is in the release title, which the app reads. The release must
never be marked "latest": Malayalam Live TV looks for its own updates there. Both apps are signed
with `signing/release.p12`, unlocked by the `SIGNING_PASSWORD` secret.

## Build

Needs JDK 17 or later and the Android SDK (platform 35):

    ./gradlew testDebugUnitTest assembleRelease

The APK is `app/build/outputs/apk/release/app-release.apk`, signed with the building machine's
debug key, so it cannot replace a downloaded one.

Set `PDF_TEST_OUTPUT` to an existing folder to keep the PDFs and screenshots the tests produce.
