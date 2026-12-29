# AH Player

Native Android video player for AnimeHub, built with Jetpack Compose and AndroidX Media3.

## AnimeHub launch contract

Open this URI to launch playback:

`ahplayer://play?url=https%3A%2F%2Fexample.com%2Fvideo.m3u8&title=Episode%201`

Optional Android intent extras:
- `headersJson`: JSON object of HTTP request headers.
- `subtitleUrl`: subtitle URL (SRT, VTT, or supported text subtitle format).
- `subtitleMimeType`: optional MIME type, e.g. `application/x-subrip`.
- `subtitleText`: subtitle text content.
- `subtitleLanguage`: language label, defaults to `ar`.

AnimeHub should launch an Android VIEW intent with the URI above and attach optional extras.

## Build

Open in Android Studio with JDK 17 and Gradle 8.9 or newer.
