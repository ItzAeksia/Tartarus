# Security policy

Tartarus sees every DNS lookup on your phone and ships signed filter updates, so security bugs matter more here than in most apps.

## Reporting a vulnerability

Please **don't** open a public issue. Use GitHub's private reporting instead:
[Report a vulnerability](https://github.com/ItzAeksia/Tartarus/security/advisories/new).

Include what's affected (app version, Android version), how to reproduce it, and what an attacker could do with it. You'll get a reply as soon as possible, and credit in the fix's release notes unless you'd rather not.

## In scope

- Anything that leaks lookups, browsing data or app usage off the device
- Ways to get the app to accept an unsigned or tampered filter bundle
- Ways for a website or app to switch filtering off or detect the user through Tartarus
- Weaknesses in the build or release pipeline (signing keys, CI workflows)

## Out of scope

- An ad that gets through: that's a [missed ad report](https://github.com/ItzAeksia/Tartarus/issues/new?template=missed-ad.yml)
- A site or app that breaks: that's a [breakage report](https://github.com/ItzAeksia/Tartarus/issues/new?template=broken.yml)
- Bugs in uBlock Origin or GeckoView themselves: report those upstream
