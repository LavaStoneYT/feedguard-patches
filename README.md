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
- A post is counted **once, on the day it is really visible on the screen: when at
  least half of it is inside the viewport**, never when it is merely bound, prefetched
  or paginated. Ads, shelves, and posts hidden by the keyword/flair/porn trigger
  filters are never counted, also after choosing View anyway.
- The counted post ids and the local date are persisted. On every read, the stored
  date is compared with today's local date and the count resets when the day changed.
  There are no timers. Force-stopping and relaunching the app keeps the count.
- The feed **loads and renders no more posts than the quota allows**: a feed page is
  truncated at the post beyond the quota and no pagination happens beyond it, so pull
  to refresh and auto refresh cannot bypass the quota (the persisted ids are the
  gate; auto refresh is skipped entirely). Posts that were already loaded today
  still render.
- When the quota was already used when a feed loads, the end card shows **alone**.
- When the user truly reaches the end — when the last post the quota allows, the
  quota-th loaded post, has been viewed with at least half of it on the screen — an
  **end card shows as the last list item, right below that post**: on the home feed an
  animated checkmark with an animated "You've reached the end", on search the text
  only. It never shows earlier: not when the count hits the quota, not on bind,
  prefetch or pagination, not at the top of the feed, and never in place of a post.
- The animation runs **once per day, only when the card first appears on the screen**;
  the day flag is set at that moment, and later appearances of the same day are
  static. There are no suggested communities.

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
  account ID) and are stored **encrypted with AES-GCM and a key of the Android
  Keystore** (the key is generated inside the keystore, with a fresh random IV per
  write that is kept with the ciphertext; no StrongBox and no user authentication
  are requested). If the device keystore is unavailable, the keys still save, with
  the app-private storage in plain form, and the settings say so. Storing never
  depends on the network or on a passing test, and on failure the typed value is
  never lost. The only validation is the trimmed value being non-empty with no
  inner whitespace: prefixes, lengths and characters of valid keys are never
  checked, so new style keys such as Gemini `AQ.` keys and Cloudflare `cfut_`/`cfat_`
  tokens are accepted as well as legacy ones. The keys are never logged and never
  baked into the APK or the .mpp file, and the settings show them masked. The
  settings screen discloses that the text and media of posts and comments are sent
  to Google and Cloudflare, and has a **Test keys** button that runs one tiny real
  model call per provider, off the main thread, and shows each result with its
  HTTP status and the error reason, such as `ACCESS_TOKEN_TYPE_UNSUPPORTED`, or the
  network error such as no network. A failing test never prevents saving a key.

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

- Compatibility is declared for Reddit 2026.37.0 only. The `getOver18` hook, the
  feed element fingerprints and the layout pass hooks of the feed list state were
  verified against exactly this build. The placement offset and size fields of the
  feed list item class (`p` and `q` in 2026.37.0) are matched by name, validated
  against the class, and would fail loudly on another version.
- Loading and page admission are capped at the modern feed element processor (the
  same hook point as the keyword/flair filters, placed after them in the hook chain);
  the counting itself happens in the layout pass of the feed list state. Old-style
  `Listing` feeds, which carry no feed type, are not capped or counted; subreddit
  and profile feeds are exempt anyway.
- The end card is a real view in the view tree of the feed's Compose host, positioned
  right below the last allowed post as the last list item. The extension is View-
  based Java and cannot inject Compose feed cards at the model layer, so the card
  places itself with the framework layout logic of its own LinearLayout, from inside
  the class, and the feed's Compose host is found as the largest on-screen
  ComposeView of the activity. The card is clipped to that host, never covering a
  post, and it only exists in the view tree while it shows. The card's position is
  exact while the last allowed post is visible; when the user scrolls further away
  from it, the last computed position holds, because the end of the feed bounds the
  scroll there anyway.
- Visibility counting covers the Compose list feeds (home family and search). The
  staggered grid feed of the opt-in tablet grid layout is not counted by visibility:
  its pages are still capped by the data layer, but its end card only shows the next
  time a list feed session runs.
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
- The pure rules (page admission, visibility, the show and hide rule of the end card
  and its animation rule) are in `DailyQuotaRules` and unit tested on the JVM; the
  secure store logic is in `KeyVault` and unit tested on the JVM.

## Repository layout

Only hand-written sources are committed. Generated files (`patches-list.json`,
`patches-bundle.json`, `CHANGELOG.md`) are never hand-edited; the build regenerates
them. No API keys or Reddit binaries are committed.

```
patches/src/main/kotlin/app/morphe/patches/reddit/misc/quota/           # quota patch
patches/src/main/kotlin/app/morphe/patches/reddit/misc/contentfilter/   # filter patch
extensions/reddit/src/main/java/app/morphe/extension/reddit/patches/DailyQuotaPatch.java
extensions/reddit/src/main/java/app/morphe/extension/reddit/patches/DailyQuotaRules.java
extensions/reddit/src/main/java/app/morphe/extension/reddit/patches/PornTriggerFilterPatch.java
extensions/reddit/src/main/java/app/morphe/extension/reddit/patches/contentfilter/
   (SecureKeyStore.java, KeyVault.java, PornFilterProviders.java, …)
extensions/reddit/src/main/java/app/morphe/extension/reddit/settings/   # settings additions
extensions/reddit/src/test/java/                                        # unit tests of the pure logic
extensions/reddit/stub/                                                # compile stubs
patches/src/main/resources/addresources/values/reddit/strings.xml      # strings
dist/                                                                  # built .mpp
```

## License

GPL-3.0 with the additional Section 7 requirements in `NOTICE`, inherited from
MorpheApp/morphe-patches.
