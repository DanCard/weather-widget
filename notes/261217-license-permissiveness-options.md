# License permissiveness options (Linux and app stores)

Date: 2026-12-17. Status: discussion notes; no license change made yet. Not legal advice.

## User Prompts

1. I'd like to make the license for use on linux more permissive.  Thoughts?
2. does switching to GPL-3.0 prohibit people from releasing derivative works on playstore and or apple app store?
3. I prefer stronger guarantees that won't allow people commercial distribution
4. write above to notes/ dir

## 1. Current license on Linux

[LICENSE](../LICENSE) is a custom "Source-Available, Non-Commercial" license. In practice:

| Who | Today |
|---|---|
| Someone running it at home | ✅ Allowed (personal use) |
| Someone running it on a **work** desktop | ❌ Technically not allowed. "Any commercial purpose" probably covers using it at a job. |
| Debian/Ubuntu packagers | Only the Debian `non-free` archive. Debian main, Ubuntu universe and Fedora all require a free license. |
| Flathub / AUR | OK, since verbatim redistribution is allowed, but listed as proprietary |
| Someone who wants to fix a bug and share it | ❌ Derivative works are banned, so no public forks and no patched builds |

Background:

- The "non-commercial" clause probably costs the most users on Linux. It doesn't stop companies from
  selling the code. It stops people from running a free weather widget on their work laptop.
- A license that applies only "on Linux" is awkward. `:shared` holds most of the logic and is the same
  code on Android and desktop. Open-source licenses can't restrict use by platform (OSI's definition,
  item 10, and Debian's guidelines both forbid it).
- The author is the sole copyright holder, so the code can be relicensed at any time. The same code
  can also be licensed two ways, for example one license for the public and separate terms for the
  Play Store build.

### Three options, from smallest change to biggest

1. **Allow any use, keep everything else.** Change §2b to "use for any purpose, including commercial
   and internal business use." Keep the bans on selling and on derivative works.
2. **Allow non-commercial forks.** Switch to something like PolyForm Noncommercial or CC BY-NC-SA.
   People could share modified versions. It's still non-free, so no Debian main or Fedora.
3. **Go open source with GPL-3.0-or-later.** Qualifies for Debian main, Ubuntu universe, Fedora and a
   free-software listing on Flathub. It's copyleft: forks must publish their source. Dependencies
   (Compose, Ktor, sqlite-jdbc, kotlinx) are Apache-2.0, which is compatible with GPL**v3** but not
   GPLv2. MIT or Apache-2.0 would let someone ship a closed fork with ads.

### Things to decide either way

- **API keys:** if any provider keys are bundled into desktop builds, the providers' terms for those
  keys still apply. Forks would need their own keys.
- **Contributions:** add a contributor agreement (CLA) or require a DCO sign-off before accepting
  outside pull requests, to keep the option of relicensing later.
- **Files to update:** `LICENSE`, the badge and License section in `README.md`, the license wording in
  `fastlane/metadata/android/en-US/full_description.txt`, and the `.deb` copyright metadata if
  packaging generates one.

## 2. Does GPL-3.0 stop derivatives on Google Play or the Apple App Store?

**Google Play: no.** The GPL allows distribution through any channel, including selling copies.
A fork can be published on Play if it provides the complete corresponding source code under GPL-3.0,
includes the license and keeps the copyright notices, and adds no extra restrictions on users. **The
GPL won't stop a fork with ads on Play.** It only guarantees that the fork's source stays open.

**Apple App Store: in practice, yes.** Section 10 of GPL-3.0 says a distributor may not impose
"further restrictions" on recipients. Apple's App Store Usage Rules (device limits, DRM, no
redistribution) are such restrictions. In 2010–2011 the FSF raised this conflict and Apple removed
GNU Go and VLC from the store.

- It's not self-enforcing. A GPL app can sit on the App Store until a copyright holder complains to
  Apple.
- The copyright holder can publish their own version anywhere. The GPL limits other people.
- GPL-3.0 section 7 allows an "additional permission," such as an App Store exception.
- Without a CLA, outside contributors' GPL code would need their consent before it ships under the
  author's own non-GPL terms.
- A third party distributing a GPL fork of the Android app with proprietary Google libraries (for
  example Play Services) would be in a gray area, because the GPL's "System Library" exception
  doesn't clearly cover them.

**What actually protects against cheap clones is trademark.** The GPL doesn't grant trademark
rights. A notice like "'Weather Widget' and its icon may not be used for modified versions without
permission" forces forks to rebrand. Firefox and Thunderbird take this approach.

## 3. Requirement: no commercial distribution

GPL-3.0, or any open-source license, doesn't fit this requirement. Every license that meets the Open
Source Definition must allow commercial distribution (OSD item 6, "no discrimination against fields
of endeavor"). The answer is a **source-available, non-commercial** license, which is what we already
have. The question is which parts to loosen.

### Proposal: separate *use* from *distribution*

| | Today | Proposed |
|---|---|---|
| Run it, at home or at work | Personal only | ✅ Any purpose |
| Modify it | Private only | ✅ Allowed |
| Share modified versions for free | ❌ | ✅ Free of charge, under this same license, with source, **under a different name and icon** |
| Sell it, charge subscriptions, add ads or in-app purchases, bundle it into a paid product | ❌ | ❌ Still banned |
| Distro packaging (Debian non-free, AUR, Flathub) | ✅ | ✅ Unchanged |
| LLM training | ✅ | ✅ Unchanged |

Notes:

- Off-the-shelf non-commercial licenses don't make this split. PolyForm Noncommercial and CC BY-NC-SA
  restrict commercial *use* as well, which brings back the "can't run it at work" problem. Creative
  Commons also advises against using its licenses for software. A small edit to the existing license
  fits better.
- Define "commercial" broadly. The common loophole is a fork that's "free" but supported by ads, so
  the definition should name ads, tracking/data sales, in-app purchases, subscriptions, donation walls
  that gate features, and bundling into a paid product.
- The rename requirement protects the brand. A free fork can't pose as the original app, so a bad
  fork can't damage its reputation.

### Trade-offs

- It remains non-free. Debian main, Ubuntu universe and Fedora stay closed. Debian non-free, AUR and
  Flathub (listed as proprietary) still work.
- Fewer people will contribute, because developers are wary of NC licenses.
- Enforcement is up to the author, through DMCA or store takedown requests to Google or Apple.

### Open decision before drafting

Should free, non-commercial forks be allowed in **app stores** like Google Play and Apple's App Store?

- **Allow:** more open. Someone could publish a free, ad-free, renamed variant.
- **Disallow:** strongest control. Only the author publishes to app stores, so nothing on Play
  competes with the official listing.

Next step after deciding: update `LICENSE`, the README badge and License section, and the Play Store
description to match. A lawyer's review of the final text is worth it.
