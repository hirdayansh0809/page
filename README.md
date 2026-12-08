# Pager – read, edit & print PDF / Word / Excel / Text on Android

Maintainer: Ni30

## Get the APK (no PC setup)
1. Create a free GitHub repo and upload this folder.
2. Open the **Actions** tab -> "Build APK" runs automatically -> download `Pager-apk` -> unzip -> `app-release.apk`.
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
- Dependabot is enabled to keep GitHub Actions and libraries (incl. PDFBox-Android) updated.

## Signing
The workflow builds a signed **release** APK with the key in `app/pager-release.jks` - no GitHub secrets needed.
Because the key is the same every time, new builds install over old ones. The key is public (it is in the repo),
so for Google Play publishing create your own private key instead.

## Create PDF
- **From images**: Home -> Create PDF -> From images. Pick photos/scans, reorder, choose A4 or image-size pages.
- **From Word**: Home -> Create PDF -> From Word / Excel / text file. The .docx is rendered with its own formatting
  (styles, fonts, colours, lists, tables, images, page size & margins) and sent to the print window: choose "Save as PDF".
  Not supported: headers/footers, footnotes, floating-object positions, banded table styles, custom tab stops.
  Fonts that are not on the phone are replaced by the closest serif/sans/mono font.
- In the Word editor, "Print / PDF" uses the same exact-layout renderer (including your edits).
