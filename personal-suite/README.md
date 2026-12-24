# personal-suite

Personal Android launcher and built-in app suite. One APK; each built-in app is its own Activity
with its own task affinity, so it shows up separately in Recents.

## Modules

| Module | Role |
| --- | --- |
| `:app` | Manifest, launcher (HOME) and settings Activities, app registration |
| `:core` | Theme, shared prefs (DataStore), app registry, installed-app catalog, search (providers, engine), tabs/split-view framework, appearance settings |
| `:feature:*` | One module per built-in app; each declares its own Activity and `AppEntry` |

`minSdk 29`, `targetSdk 36`. Kotlin, Jetpack Compose, Material 3.

## Build

Open in Android Studio and sync. To generate the Gradle wrapper (jar and scripts), run the `wrapper`
task from the Gradle tool window (Tasks > build setup) and commit the result.

## Adding a built-in app

1. Create `:feature:<name>` with an Activity (own `taskAffinity` in its manifest) and an `AppEntry`.
2. Add the module to `settings.gradle.kts` and `:app`'s dependencies.
3. Add its entry to the list in `SuiteApplication`.

## RainRoute weather widget

A widget the launcher draws itself, not an Android app widget. Settings > Launcher > Widgets > Add widgets > **RainRoute weather**. It sits in the same grid as other widgets (columns 1 to all, height 160 to 720 dp, removable in the same list) and is stored as placement id `-1001`, so existing saved widgets are untouched. Only one can be placed.

- Data comes from the RainRoute app (`com.personal.rainroute`) over its content provider `com.personal.rainroute.weather`: `get` on every change notification, `refresh` on start and every 30 minutes, and the refresh button. It works with no network code of its own. If RainRoute is missing or has no forecast yet, the widget says so.
- Taller shows more: current weather and a warning from 160 dp, wind/AQI/UV from 190 dp, humidity/pressure/visibility from 260 dp, day tabs and the hourly strip with the current hour highlighted from 330 dp, and graphs (temperature, rain chance, wind, UV, air quality; tap or drag to read a point) from 440 dp. Tap the top to open RainRoute.
- Code: `launcher/RainRouteData.kt` (reader and JSON parser), `launcher/RainRouteWidget.kt` (the Compose UI); `core/prefs/Appearance.kt` defines the reserved ids.
