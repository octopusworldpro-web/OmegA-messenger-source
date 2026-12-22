# OmegA-FCA documentation

This directory documents the current source in `octopusworldpro-web/OmegA-FCA-test`, working branch `investigation/autoseen/logout`. The package metadata on this branch is `0.2.6-beta.6`.

## Current documentation

- [API and compatibility](API.md) — public entry points, API areas, compatibility and validation rules.
- [Architecture](ARCHITECTURE.md) — source ownership, runtime flow, E2EE components and integration boundaries.
- [Authentication](AUTHENTICATION.md) — accepted session input, login behavior and secret-handling rules.
- [Humanizer configuration](HUMANIZER-CONFIG.md) — delay, cooldown and runtime option behavior.
- [Compatibility contract](COMPATIBILITY.md) — project-owned guarantees and verification requirements.
- [0.2.6-beta.6 release gates](RELEASE-0.2.6-beta.6.md) — candidate metadata, evidence requirements and publish boundary.

## Historical record

- [Logout investigation](LOGOUT-INVESTIGATION.md) — dated investigation notes. Treat its findings as historical evidence, not as the current runtime status unless re-verified against current source and logs.

## Source of truth

When documentation conflicts, use this order:

1. Current implementation on the working branch.
2. Tests that exercise that implementation.
3. CI results for the exact commit under review.
4. Authorized live runtime evidence for Facebook/Messenger behavior.
5. Documentation and historical investigation notes.

A test, mock, build, type check or package dry-run proves only the behavior it actually exercises. It does not prove live Facebook acceptance.

## Safety

Never include session cookies, AppState, passwords, 2FA seeds, API keys, private keys or populated runtime configuration in documentation. Do not bypass account challenges. Keep normal FCA login independent from optional E2EE initialization failures.
