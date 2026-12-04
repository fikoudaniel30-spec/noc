# NOTICE

NOC is distributed under the MIT license (see `LICENSE`).

## Upstream

NOC is a fork of **AndroidHarness** — Copyright (c) 2026 Sanuu7 —
<https://github.com/Sanuu7/AndroidHarness>, MIT. The fork keeps the original
copyright notice, and upstream commits keep their authors. `git remote add
upstream https://github.com/Sanuu7/AndroidHarness.git` still merges cleanly for
any file this project has not touched.

## Product inspiration

Feature direction comes from **OpenMinis** — <https://github.com/OpenMinis/OpenMinis>,
GPL-3.0. **No OpenMinis source code is copied into this repository**: features
(on-device Linux sandbox as a first-class runtime, skills, memory, device tools)
were designed and written independently for NOC, which is why NOC can stay MIT.
Do not paste GPL-3.0 code from that project here — it would relicense the whole app.

## Third-party components invoked at runtime

| Component | License | How NOC uses it |
|---|---|---|
| [PRoot](https://github.com/proot-me/proot) | GPL-2.0 | Separate executable, installed at runtime from the Termux package repository; NOC invokes it as a program and does not link it. Source available from the project. |
| [Alpine Linux](https://alpinelinux.org) minirootfs | Various (MIT-ish per package) | Root filesystem unpacked into app storage; each package ships its own license inside the image. |
| [Termux](https://github.com/termux) packages | Various | The `proot`, `bash`, `git`, `python` packages the base app installs into its own prefix. |

## Bundled dependencies

Android, AndroidX, Jetpack Compose, OkHttp, Kotlin, kotlinx.serialization and Apache
Commons Compress are used under their respective licenses; the full list is generated
by Gradle in `app/build/reports/licenses` when that task is run.
