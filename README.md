# NOC

**An AI agent that lives on your Android phone — with its own Linux, kept away from the phone.**

NOC is a coding agent and chat assistant that runs on-device. It reads and edits files,
runs commands, drives a browser and works through real projects from a phone, no PC
required. Its shell does not run against the device by default: it runs inside an
**isolated Alpine Linux sandbox** (`PRoot` + a separate root filesystem), so installs,
builds and throwaway experiments cannot touch `/sdcard`, other apps or Android system paths.

Author: **[Lord8Mysteries](https://github.com/fikoudaniel30-spec)** · License: MIT
(see [LICENSE](LICENSE) and [NOTICE.md](NOTICE.md))

---

## Why another agent app

NOC is a **fork of [AndroidHarness](https://github.com/Sanuu7/AndroidHarness)** (MIT), the
best-built on-device coding agent for Android, extended with the feature set of
**[OpenMinis](https://github.com/OpenMinis/OpenMinis)** (GPL-3.0) and a sandbox-first
execution model. Features were reimplemented here; no OpenMinis source was copied, so the
whole repository stays MIT.

| | NOC |
|---|---|
| App shell | AndroidHarness base: Kotlin, Jetpack Compose, single APK |
| Isolation | **New**: Alpine or Debian rootfs entered through PRoot — nothing from the phone is bound |
| Package manager | **New**: `apk add` (Alpine) or `apt-get install` (Debian), independent of Android |
| Agent tools | Harness toolset (files, git, shell, browser, skills, subagents) + `sandbox` |
| Package id | `dev.lord8mysteries.noc` (debug: `.debug`, installs next to the original app) |

## The sandbox

```
/sdcard, /data, other apps   ✗  not mounted, not reachable
/dev, /proc, /sys            ✓  bound (kernel facilities every userspace needs)
/share                       ✓  two-way bridge: app files/sandbox/share
/work                        ✓  a copy of a project, so the real files are never written
rootfs                       ✓  Alpine 3.22, musl, aarch64 or x86_64
```

* First use installs PRoot (through the app's Termux package layer) and unpacks a pinned,
  SHA-256-verified image: **Alpine 3.22.8** (~4 MB) or **Debian 12 bookworm** (~95 MB).
  Each image lives in its own directory, selectable in Settings → Environment.
* The agent's `sandbox` tool runs commands there (`apk add python3 nodejs git …`,
  `gcc`, `make`, anything Alpine ships).
* `Reset` deletes the rootfs and starts clean; the shared folder survives.
* Settings → Environment → **Isolated Linux sandbox** installs it and lets you run a
  command by hand.

**Honest limits.** PRoot is a fake-root tracer, not a hypervisor: processes still run under
the app's UID and SELinux domain. What the sandbox guarantees is *filesystem and toolchain
isolation* — the agent cannot read your photos or your other apps, and cannot break the
phone's system by installing packages. It is not a defence against malicious code that
targets Android itself; for that, run without Shizuku/root and treat the whole app as the
boundary.

## Status

Early. The base app builds and runs; the sandbox ships in this repository and is being
hardened. See [docs/FEATURE-MERGE.md](docs/FEATURE-MERGE.md) for the feature-by-feature
plan against AndroidHarness and OpenMinis, and [docs/SANDBOX.md](docs/SANDBOX.md) for the
runtime design.

## Build

```bash
# JDK 21 and Android SDK 37; NDK 27.2.12479018 for the PTY/local-model native code
./gradlew :app:assembleDebug
```

The `NOC debug build` workflow does this on every push to `main` and publishes the APK as a
release tagged `noc-<run number>`.

## Credits

NOC stands on MIT-licensed [AndroidHarness](https://github.com/Sanuu7/AndroidHarness) by
Sanuu, and takes its product direction from
[OpenMinis](https://github.com/OpenMinis/OpenMinis). The sandbox runs
[PRoot](https://github.com/proot-me/proot) inside an
[Alpine Linux](https://alpinelinux.org) root filesystem. Every project keeps its own
license; see [NOTICE.md](NOTICE.md).
