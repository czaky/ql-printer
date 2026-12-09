# F-Droid submission

QL-Printer is a zero-dependency, non-Gradle project: `build.sh` compiles with `aapt2`, `javac`, `d8`
and `zipalign`. For F-Droid it runs in **unsigned mode** (`UNSIGNED=1`), which stops after `zipalign`
and leaves `build/aligned.apk`; F-Droid signs the APK itself. The packaging is deterministic
(fixed zip timestamps, sorted entries), so two builds are byte-identical.

## Pieces in this repo
- `fastlane/metadata/android/<locale>/` — title, short/full description (en-US, de-DE, es-ES, pl-PL, ru-RU)
  and `changelogs/<versionCode>.txt`. F-Droid reads these from the tagged source. Add a new
  `changelogs/<versionCode>.txt` for every release.
- `fdroid/org.qlprint.yml` — draft fdroiddata metadata (build recipe, update checks).

## Submitting (needs a GitLab account)
1. Fork https://gitlab.com/fdroid/fdroiddata and clone it.
2. Copy `fdroid/org.qlprint.yml` to `metadata/org.qlprint.yml`.
3. Optional local check with `fdroidserver`: `fdroid readmeta`, `fdroid rewritemeta org.qlprint`,
   `fdroid lint org.qlprint`, then `fdroid build -v -l org.qlprint` (needs an Android SDK
   with `platforms;android-35` and `build-tools;34.0.0`).
4. Commit as `New app: org.qlprint`, push, open a merge request using the *App inclusion* template
   and tick the checklist. F-Droid CI builds and lints the app; reviewers follow up in the MR.
5. After merge the app appears in the F-Droid repo within a few days; later tags are picked up
   automatically (`UpdateCheckMode: Tags`, `AutoUpdateMode: Version`).

## Notes for reviewers / possible questions
- License: GPL-3.0-only. No proprietary libraries, no network libraries, no analytics, no ads.
- `res/raw/ql_label_net.bin` is the on-device label detector (weights only). Training code and the
  public datasets are documented in `docs/QLNET.md` and `tools/train_label_net.py`.
- Permissions: local-network printing (INTERNET, Wi-Fi state, multicast for mDNS), Bluetooth
  (connect/scan) for Bluetooth printers, notifications and overlay for the optional print preview popup.

## Same signature as GitHub/Obtainium builds (optional)
Uncomment `Binaries:` and `AllowedAPKSigningKeys:` in the YAML after confirming F-Droid's build is
byte-identical to the GitHub release APK. F-Droid will then ship the upstream-signed APK so users can
switch between F-Droid and Obtainium without reinstalling. Without it, F-Droid signs with its own key
and an installed GitHub/Obtainium build must be uninstalled once.
