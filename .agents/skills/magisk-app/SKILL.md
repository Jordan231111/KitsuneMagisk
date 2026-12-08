---
name: magisk-app
description: Develop and verify KitsuneMagisk’s Android manager, shared runtime, stub and instrumentation.
---

# KitsuneMagisk Android app

`:apk` contains the Compose manager. Keep UI state and actions in the existing screen and view-model structure. Shared services, preferences, database and resources live in `:core`. `:shared` contains code shared across APKs. The lightweight loader uses `:stub` and `:stub-res`. The separate instrumented test APK is built by `:test`. Gradle plugins live in the `build-logic` included build.

Use `:apk-legacy` and the original Kitsune manager to check labels, entry points, eligibility, cancellation and persisted settings. Keep the legacy manager buildable when changing shared APIs. Put user-visible text in the appropriate module’s Android resources and preserve its existing translations. Verify the visible path in debug and the optimized release build, including after an error or denied permission.

From the repository root, `./build.py all` builds the native payloads, manager, stub and test APK together. From `app/`, run `../scripts/env.py ./gradlew :apk:lintDebug :stub:lintDebug` for focused lint or `../scripts/env.py ./gradlew :apk-legacy:assembleDebug` to check the legacy consumer. `./build.py test` builds the instrumentation APK. Device execution and signing are covered in the [device guide](../../../docs/device-qualification.md) and [release procedure](../../../docs/release.md).
