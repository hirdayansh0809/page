# Pager – read, edit & print PDF / Word / Excel / Text on Android

Maintainer: Ni30

## Get the APK (no PC setup)
1. Create a free GitHub repo and upload this folder.
2. Open the **Actions** tab -> "Build APK" runs automatically -> download `Pager-apk` -> unzip -> `app-debug.apk`.
3. Copy it to your phone, tap it, allow "install unknown apps".

## Or build locally
Open the folder in Android Studio -> Run, or Build > Build APK(s).

## Features
- PDF: read, edit text lines (long replacements: shrink-to-fit or widen cover) (original font and colour reused when possible; optional font file), add text, pen, highlight, white-out, move/rotate/delete pages, add blank pages, save copy, print
- DOCX: edits made inside the original file (tables, images, styles kept); bold / italic / heading; add/delete paragraphs; print
- XLSX: all sheets, original cell formatting kept, formulas preserved, add rows/cols; print
- TXT/CSV/MD: edit, save, print
- "Open with" from any file manager
- Print = Android's system print dialog (also "Save as PDF")

## Security notes
- No internet permission; files never leave the phone. Backups disabled.
- Opens only content:// files. Size limits protect against zip bombs / huge files.
- "Cover" and "Edit text" only hide old PDF text. Use **Redact** to remove text permanently (page becomes an image).
- Signed release build: add repo secrets KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD; otherwise CI builds a debug APK (test only).
- Dependabot is enabled to keep GitHub Actions and libraries (incl. PDFBox-Android) updated.

## Signed release APK (fewer install warnings)
1. On a computer with Java: `keytool -genkeypair -v -keystore docsaio.jks -alias docsaio -keyalg RSA -keysize 2048 -validity 10000`
2. Convert to text: Linux/Mac `base64 -w0 docsaio.jks` | Windows PowerShell `[Convert]::ToBase64String([IO.File]::ReadAllBytes("docsaio.jks"))`
3. GitHub repo -> Settings -> Secrets and variables -> Actions -> New repository secret:
   KEYSTORE_BASE64 (the text from step 2), KEYSTORE_PASSWORD, KEY_ALIAS (docsaio), KEY_PASSWORD
4. Actions -> Run workflow -> download `app-release.apk`.
Back up docsaio.jks and its passwords: if lost, you cannot publish updates over the installed app.
