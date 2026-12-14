# Governance

## The rule that can't change

Tartarus will never let ads through in exchange for money, favours, traffic or anything else.

- There is no "Acceptable Ads"-style programme and no paid exception, and none can be added.
- No advertiser, ad network, ad-tech company or publisher acting on their behalf may sponsor the project.
- Filter lists that sell allowlisting are never added. Allow rules from third-party lists are logged in every build report, and any rule touching a core ad or tracker domain (`filters/never-allow.txt`) is stripped automatically.
- The only allowlist that can let an ad through is the one a user builds on their own device.

A pull request, fork policy or maintainer decision that weakens this rule will be rejected. If this project is ever taken over by someone who breaks it, the GPLv3 licence means anyone can fork the last honest version.

## Funding

Donations only (GitHub Sponsors, Ko-fi), with no strings attached.

## Decisions

The project is led by ItzAeksia. Changes to filter policy (`filters/`) are reviewed in public pull requests, and every filter build publishes its report (`report.md` on the [filters release](https://github.com/ItzAeksia/Tartarus/releases/tag/filters)).
