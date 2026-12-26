# PDF Compressor

An Android app (8.0 and later) that makes PDFs smaller entirely on the phone. It has no internet
permission, so files cannot leave the device through it.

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

## Build

Needs JDK 17 or later and the Android SDK (platform 35):

    ./gradlew testDebugUnitTest assembleRelease

The APK is `app/build/outputs/apk/release/app-release.apk`. It is signed with the building
machine's debug key, so an APK built elsewhere will not install over it. Use your own key before
publishing. On GitHub, the *Build PDF Compressor* workflow attaches an APK to each run.

Set `PDF_TEST_OUTPUT` to an existing folder to keep the PDFs and screenshots the tests produce.
