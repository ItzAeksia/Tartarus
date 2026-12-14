# Contributing

Thanks for helping. A few rules first.

## Non-negotiable

- **No paid allowlisting, ever.** See [GOVERNANCE.md](GOVERNANCE.md). Any change that lets ads through for anyone's benefit but the user's will be closed.
- **No telemetry.** Nothing leaves the device unless the user sends it themselves.
- **GPLv3.** By contributing you agree your work is released under it.

## Reporting a missed ad or a broken site/app

Open an issue with:

- the app or site,
- what got through (or what broke),
- the domain from the Activity tab, if you have it (tap the entry, then "Copy domain").

Don't include full URLs, account names or anything personal.

## Filter changes

- `filters/sources.txt`: lists we compile. Lists must be free and must not sell allowlisting.
- `filters/never-allow.txt`: domains that only serve ads or tracking. No list can unblock these.
- `filters/unbreak.txt`: functional domains (login, payment, CDN, connectivity) that must always resolve. Never add an ad or tracker domain here; the build rejects it.
- `filters/must-resolve.txt`: the breakage test suite. Add essential domains for apps that broke.

## Code

- `cargo fmt`, `cargo clippy -- -D warnings` and `cargo test` must pass.
- Keep changes small and focused. Explain the why in the pull request.
- Every push runs Linux tests only. APKs build on version tags, to keep CI minutes down.
