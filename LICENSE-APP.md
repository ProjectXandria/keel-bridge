# KEEL Bridge Android App — Staged Source-Available Terms

> **Staged draft, not legal advice.** This file summarizes the intended
> terms for the KEEL Bridge Android app (`android/`, package
> `app.keelbridge`) so reviewers can see the shape of the deal. It is not
> a finished legal instrument. It needs review by a qualified lawyer
> before publication, and the published terms may change as a result of
> that review. Do not rely on this draft as legal advice.

## What is covered

These terms cover the Android app only. The SDKs, MCP server, mock,
schemas, prompts, and tools are MIT-licensed; see `LICENSE-MIT`. If there
is a conflict for those components, `LICENSE-MIT` governs them.

## What you may do

- **Read and audit** the app source, including for security review, and
  publish good-faith findings about it.
- **Use the app personally** on phones you own or control, under the
  free core at no charge, and with Pro features unlocked by a valid
  license key (currently $30 one-time for a perpetual key; a monthly
  subscription may be offered later, and one-time keys remain perpetual).
- **Build the app from source for your own personal use**, including
  local modifications for that use.
- **Share unmodified copies** of the free app for personal, non-commercial
  purposes, with these terms and all notices intact, and without charging
  for the app itself.

## What you may not do

- **No commercial redistribution.** Do not sell, rent, sublicense, or
  bundle the app, or a modified version of it, as a product or as part of
  a paid product, without separate written permission.
- **No competing service.** Do not use the app source to offer a hosted,
  managed, or commercial service that competes with KEEL Bridge, without
  separate written permission.
- **No license circumvention for distribution.** Do not distribute builds
  that remove or bypass the Pro license check, the consent architecture
  (guard pill, autonomy lease, elevated categories, hard-nevers), or the
  audit logging, presented as KEEL Bridge or as a drop-in replacement.
- **Name reserved.** "KEEL Bridge" and the pin logo mark are reserved.
  Forks, rebuilds, and redistributions must use a different name and logo
  and must not imply endorsement. Nominative references ("works with
  KEEL Bridge") are fine.

## License keys

Pro keys (`KB1...`) are verified offline by the app. A one-time key is
perpetual. If subscription keys are offered later and one expires, Pro
features lock and the free core keeps working. Keys are for the buyer's
own use; do not publish or resell keys.

## No warranty

THE APP IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE, AND NONINFRINGEMENT. IN NO EVENT SHALL
THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES, OR
OTHER LIABILITY ARISING FROM THE USE OF THE APP. The app can control a
phone through accessibility services; you are responsible for how you
configure allowlists, blocked-apps lists, tokens, and autonomy settings.
See `SECURITY.md` for the threat model.

## Copyright

Copyright (c) KEEL Bridge contributors. All rights not expressly granted
above are reserved.

## Before publication (maintainer checklist)

- [ ] Lawyer review of these terms, including enforceability, consumer
      law, and refund interaction with the storefront.
- [ ] Confirm the copyright holder wording for publication.
- [ ] Confirm whether a time-delayed conversion to a permissive license
      will be offered. Until published terms say so, none is promised.
