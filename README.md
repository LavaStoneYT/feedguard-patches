# feedguard-patches

Custom [Morphe](https://github.com/MorpheApp/morphe-patches) patches for the Reddit
Android app, adding two opt-in patches:

- **Daily post quota** — limit how many posts are shown per day.
- **Porn trigger filter** — hide posts and comments that an AI safety model flags as
  porn triggers.

This repository is a **modified fork of
[MorpheApp/morphe-patches](https://github.com/MorpheApp/morphe-patches)** (GPL-3.0,
`dev` branch). It is not affiliated with the Morphe project. See `NOTICE` for the
GPLv3 Section 7 terms (user notice preservation, origin marking, no trademark rights)
that apply to this code and to any binary built from it.

Compatibility is declared **only for Reddit 2026.37.0** (`com.reddit.frontpage`,
versionCode 2637021), the only version this was built and patched against. The
patches can still be applied to other versions with the CLI's `--force` flag, but
the fingerprints may not match.

## The patches

### Daily post quota

- The **home, popular, latest and other main feed tabs share one counter**. Search
  results (posts and comments) have a counter of their own. **Subreddit and profile
  feeds are unaffected.**
- Each unique post is counted **once, on the day it is first shown**. Ads, shelves,
  and posts hidden by the keyword/flair/porn trigger filters are never counted, also
  after choosing View anyway.
- The counted post ids and the local date are persisted. On every read, the stored
  date is compared with today's local date and the count resets when the day changed.
  There are no timers. Force-stopping and relaunching the app keeps the count.
- At the quota: no new posts and no pagination. Pull to refresh and auto refresh
  cannot bypass the quota (the persisted count is the gate; auto refresh is skipped
  entirely). Already counted posts still render.
- When the quota is reached, an **end card dialog** is shown: on the home feed an
  animated checkmark, an animated "You've reached the end", and suggested communities
  from the app's own recommendations (the recommendation source and the subreddits of
  the served posts); on search, the text only. The animation runs once per day; the
  date is persisted, and later cards are static.

Settings (Morphe settings → Daily limits):

| Setting | Default |
| --- | --- |
| Daily post quota (0 is off) | 0 |
| Daily search quota (0 is off) | 0 |

### Porn trigger filter

- Scans every post (title, body, flair, images including galleries, GIFs/videos) and
  comment (text, GIFs in rich text) **wherever they are shown**: feeds, search
  results, post pages, replies. The context of a post is its subreddit, title, body,
  flair and domain. The context of a comment adds its parent chain of up to three
  comments, and the subreddit and title of its post.
- Every component is asked one yes/no question: "Could this be a porn trigger
  (explicit, nude or sexually suggestive)?" — with instructions to be very strict
  while keeping it accurate. The item is hidden when any component's P(yes) is at or
  above the user's threshold (default 0.10).
- One call per component: the post's text is a single component; each image, video
  and GIF is scanned on its own. Images are downloaded, downscaled to about 512
  pixels, and sent as base64 data, never as URLs. Videos use the host's MP4/WebM
  (Reddit `packagedMp4Url`/`fallBackUrl`, or the preview video) up to 2 videos,
  16 MiB and about 60 seconds. A GIF without an MP4 of the host is sent as its
  first frame.
- Providers (both are decision models, no text generation):
  - **Primary for text and images**: `gemini-decision-1`
    (`POST https://generativelanguage.googleapis.com/v1beta/decisions`, API key
    header). A safety block or a refusal counts as P(yes) = 1.
  - **Fallback for text and images, only provider for videos/GIFs**: Cloudflare
    Workers AI `clef` / `clef-omni`
    (`POST https://api.cloudflare.com/client/v4/accounts/<id>/ai/run/@cf/cloudflare/clef[-omni]`).
- Scans run async as items load, with about 8 second timeouts and about 4 concurrent
  requests. Failed components are retried with exponential backoff.
- The raw P(yes) of each component is persisted per item, keyed by **item id and the
  hash of the scanned content** — changing the threshold or the provider keys never
  triggers a rescan of already scanned content; changed content is scanned again.
- **Fail closed**: until an item is scanned, and when its scan fails after retries,
  it stays hidden. Items that Reddit marks NSFW are hidden at once, without an API
  call (this is a toggle).
- How items are hidden: posts are reported as NSFW to the app (model layer hook of
  `Link.getOver18`), so Reddit's native sensitive content blur hides the media, with
  no visible thumbnail, and the native "tap to view" acts as **View anyway**. Hidden
  comments are collapsed, and expanding them acts as **View anyway**. Hidden search
  result comments are removed from the results.
- The **API keys come from the app settings** (Gemini key; Cloudflare token and
  account ID) and are stored **encrypted with a key of the Android Keystore**. They
  are never logged and never baked into the APK or the .mpp file. The settings screen
  discloses that the text and media of posts and comments are sent to Google and
  Cloudflare, and has a **Test keys** button that sends one benign request per
  provider.

Settings (Morphe settings → Porn trigger filter):

| Setting | Default |
| --- | --- |
| Porn trigger filter | off |
| Hide threshold | 0.10 |
| Hide Reddit NSFW at once | on |
| Gemini API key | empty (stored encrypted) |
| Cloudflare API token | empty (stored encrypted) |
| Cloudflare account ID | empty (stored encrypted) |

At least one provider's keys must be set. When the Gemini key is set, Gemini answers
text and images and clef is the fallback; videos always go to clef-omni, so a working
Cloudflare token and account ID are required for video posts.

## Build

Requires JDK 21, the Android SDK (platform 36, build-tools 36.0.0) and a GitHub token
with `read:packages`.

```bash
git clone <this repository>
cd feedguard-patches

# GitHub Packages authentication. Alternatively set GITHUB_ACTOR and GITHUB_TOKEN.
cat > ~/.gradle/gradle.properties <<EOF
gpr.user = <github account name>
gpr.key = <token with read:packages>
EOF

./gradlew :patches:buildAndroid
```

The bundle is written to `patches/build/libs/patches-<version>.mpp`. A ready-built
bundle for Reddit 2026.37.0 is in `dist/`.

## Patch

Use Morphe Desktop (tested with v2.4.0). The patch bundle needs the two new patches
enabled explicitly, they are opt-in:

```bash
java -jar morphe-desktop-2.4.0-all.jar patch \
  -p dist/feedguard-patches-2026.37.0.mpp \
  -e "Daily post quota" \
  -e "Porn trigger filter" \
  -e "Start as guest" \
  -o reddit-patched.apk \
  reddit-2026.37.0.apkm
```

The `.apkm` bundle from APKMirror is patched directly. After patching, install the
output APK on a device or emulator (the bundle includes arm64-v8a, armeabi-v7a and
x86_64). All 67 upstream Reddit patches for 2026.37.0 still apply together with the
two new ones.

The Reddit 2026.37.0 APKM bundle used for development had the SHA-256
`4014a4d357b291f896723b9e72d763b483d410e83351ed04adf5005217df1a8f`. No Reddit
binaries are committed to this repository.

## Settings in the app

Open Reddit's own settings. The Morphe row (added by the mandatory settings patch)
opens the Morphe settings, with the new **Daily limits** and **Porn trigger filter**
screens. The porn trigger filter screen includes the privacy disclosure and the key
fields.

## Limits

- Compatibility is declared for Reddit 2026.37.0 only. The `getOver18` hook and the
  feed element fingerprints were verified against exactly this build.
- Counting happens at the modern feed element processor (the same hook point as the
  keyword/flair filters, placed after them in the hook chain). Old-style `Listing`
  feeds, which carry no feed type, are not counted; subreddit and profile feeds are
  exempt anyway.
- The end card is a styled dialog over the feed, not an in-feed card: the extension
  is View-based Java and cannot inject Compose feed cards at the model layer.
- For posts, the filter's "Hidden by filter" state uses Reddit's native NSFW
  presentation (blurred media, "sensitive content", tap to view). The label reads as
  Reddit's own sensitive content notice rather than a custom "Hidden by filter"
  caption, and the "Scanning" and "Couldn't scan" states are not visually distinct.
  Reddit may still prefetch an image in order to blur it.
- Search result comments are removed while hidden, so View anyway for them means:
  wait for the scan to finish or lower the threshold, then refresh. The texts of
  search comment elements are captured through the feed element text hooks, same as
  the keyword filter.
- A revealed item (View anyway) is revealed for the current render; the filter
  reapplies on the next feed or comment tree load.
- Comment GIFs are scanned from the comment rich text when it carries image URLs;
  comment images embedded in rich text are best effort.
- Link preview images are scanned through the post's preview video, thumbnail and
  URL; `preview.images` stills are not extracted separately.
- `mediaMetadata` images are not sent; single image posts are covered by the post URL
  and thumbnail.
- The quota consults the porn trigger filter's state so hidden posts are not counted;
  this is independent of the hook chain order.
- The patch order dependency: the porn trigger filter matches the feed element text
  constructor fingerprints with small match windows, because the keyword filter patch
  (which runs first, alphabetically) injects instructions between the text fields.

## Repository layout

Only hand-written sources are committed. Generated files (`patches-list.json`,
`patches-bundle.json`, `CHANGELOG.md`) are never hand-edited; the build regenerates
them. No API keys or Reddit binaries are committed.

```
patches/src/main/kotlin/app/morphe/patches/reddit/misc/quota/           # quota patch
patches/src/main/kotlin/app/morphe/patches/reddit/misc/contentfilter/   # filter patch
extensions/reddit/src/main/java/app/morphe/extension/reddit/patches/DailyQuotaPatch.java
extensions/reddit/src/main/java/app/morphe/extension/reddit/patches/PornTriggerFilterPatch.java
extensions/reddit/src/main/java/app/morphe/extension/reddit/patches/contentfilter/
extensions/reddit/src/main/java/app/morphe/extension/reddit/settings/   # settings additions
extensions/reddit/stub/                                                # compile stubs
patches/src/main/resources/addresources/values/reddit/strings.xml      # strings
dist/                                                                  # built .mpp
```

## License

GPL-3.0 with the additional Section 7 requirements in `NOTICE`, inherited from
MorpheApp/morphe-patches.
