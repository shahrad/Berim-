# Code signing policy

> **Draft, pending approval.** Berim's Windows builds are not signed
> yet. This policy takes effect only if and when the SignPath
> Foundation accepts Berim into its free open-source signing
> program; until then it describes the intended arrangement, not a
> current fact. See [windows-signing.md](windows-signing.md).

Free code signing provided by [SignPath.io](https://about.signpath.io),
certificate by [SignPath Foundation](https://signpath.org).

## Team roles

- Committers and reviewers: [NEEDS MAINTAINER INPUT: name the
  GitHub account(s) trusted to modify the source without additional
  review, and who reviews outside contributions.]
- Approvers: [NEEDS MAINTAINER INPUT: name who approves each
  signing request before a release is signed. Every release needs
  manual approval.]

All team members use multi-factor authentication for GitHub and
SignPath.

## What is signed

Only binaries built by this repository's own GitHub Actions workflows
from this source tree: the Berim Windows executable, helper,
libraries, installer and uninstaller. Bundled upstream open-source
binaries (Xray, Aether, Wintun) are included unsigned in the signed
installer and are never signed with Berim's certificate.

## Privacy policy

Berim is a free, open-source app for access to the free internet
without a personal server. It has no account system and no
advertising. Connection traffic goes to the servers the user
chooses or the public configurations the app fetches at the user's
request; the project itself operates no relay and collects no
telemetry. [NEEDS MAINTAINER INPUT: confirm this statement covers
every network behavior of the Windows build, including update
checks and announcement fetches, before publishing.]
