# BAB PDF STUDIO

Android app to scan, manage and share office PDFs, without advertisements.
AICA Level 2, Batch No. 126, Group No. 2.

## Features (version 1.1)
- Camera scan and gallery import, image clean-up filters
- Create, merge, split, extract and reorder PDF pages
- Compress to a chosen size
- Searchable text (on-device OCR, English)
- Client-wise folders in `Documents/BAB PDF STUDIO/`
- Send to Laptop over the local network, protected by a PIN (connection is not encrypted)

Android 7.0 or later. The camera scanner needs Google Play services.
Screens and on-phone behaviour of version 1.1 should be tested on a device before wider use.

## Build
`gradle assembleDebug` builds a test APK.

A signed release needs the private key, which is **not** in this repository:
1. Copy `bab.jks` to `app/bab.jks`.
2. Set the environment variable `BAB_KEYSTORE_PASSWORD`, or add it to `~/.gradle/gradle.properties`.
3. Run `gradle assembleRelease`.

For GitHub Actions, add these under Settings > Secrets and variables > Actions:
- `KEYSTORE_BASE64`: the output of `base64 -w0 app/bab.jks`
- `BAB_KEYSTORE_PASSWORD`: the key password

## Documents
The project presentation is in [`docs/`](docs/).
