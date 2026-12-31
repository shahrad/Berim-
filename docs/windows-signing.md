# Windows signing: where Berim stands

Berim is a fork of [WayOut](https://github.com/justVisiting992/WayOut)
(AGPL-3.0-only; attribution stays in the README and About screen).
The Android app is signed with Berim's own key. The Windows app is
not signed yet, and this page states exactly why and what unblocks it.

## The blocker

The Windows signing pin in `windows/scripts/pins.env`
(`WINDOWS_SIGNING_CERT_THUMBPRINT` / `WINDOWS_SIGNING_CERT_SHA256`,
mirrored in `windows/src/Berim.App/Provenance.cs`) is still the
upstream self-signed WayOut certificate (CN=WayOut). Berim does not
hold that private key, and must never ship a build signed as WayOut.

A signed release therefore fails on purpose:

- `windows/scripts/package-windows.ps1` and
  `windows/scripts/sign-windows.ps1` refuse to package a release
  without the `WINDOWS_CERT_BASE64` / `WINDOWS_CERT_PASSWORD`
  secrets, and refuse any certificate that does not match the pin.
- The `Build Windows` workflow names this blocker before packaging
  when a signed release is requested without those secrets.

Unsigned builds are unaffected: push and manual `Build Windows` runs
package `v0.0.0-dev` assets unsigned, and Android releases
(`Build Berim` with `platforms=android`) do not involve Windows
signing at all. The one publishable unsigned road is explicit:
`Build Berim` with `platforms=windows-unsigned-beta` and a version
ending in `-windows-beta` publishes a Windows-only prerelease whose
notes state plainly that the assets carry no code signature and
Windows will warn about an unknown publisher. It never uses the
upstream identity, and the signed road above stays exactly as
strict as before. A release tag builds both platforms signed, so
do not tag a release until Windows signing exists.

## The road out

1. Get Berim's own Windows signing identity. The intended route is
   the free SignPath Foundation program for open-source projects
   (certificate issued to SignPath Foundation, signing through
   SignPath.io from the public CI build). A self-signed Berim
   certificate is the fallback; it keeps SmartScreen warnings.
2. Replace the pin in `windows/scripts/pins.env` and the two
   constants in `windows/src/Berim.App/Provenance.cs` together,
   in one commit, with the new identity's fingerprints.
3. Set the matching `WINDOWS_CERT_BASE64` and
   `WINDOWS_CERT_PASSWORD` repository secrets (only if the chosen
   route uses a local PFX; SignPath signing replaces this step with
   its GitHub Action and artifact configuration).
4. Run `Build Windows` manually and confirm it is green end to end
   (static gates, tests, unsigned package, installer smoke test).
5. Only then run a signed release and verify the setup, exe, helper
   and uninstaller signatures against the new pin.

Until step 5 is verified in a real run, the Windows build is not
claimed fixed or releasable.
