# Hentaigasm seek / buffering investigation

Date: 2026-11-22

## Summary

Playback starts, but seeking and resuming often stall on a loading spinner, and
episodes buffer extremely slowly. The cause is provider-side: the CDN is
throttled to roughly the video's own bitrate, and the site serves large
progressive MP4 files whose `moov` index sits at the end of the file
(non-faststart), so every start/seek needs an extra tail request before the
read-ahead can begin. The extension only extracts the URL and cannot remux or
speed up the CDN. Note that the tail index is *not* what makes the player
download the whole file; see "Root cause".

Affected extension: `src/en/hentaigasm` (v1).

## Symptoms

- Episode takes a long time to start, or the buffer spinner persists.
- Seeking / dragging the seek bar shows a spinner and playback never resumes.
- Resuming a partially watched episode shows the same spinner.
- The same file plays and seeks normally in desktop `ffmpeg`/`mpv`.

## What the extension returns

The post page defines the player inline:

```js
jwplayer("player_01").setup({
file: "https://hgasm2.com/Harem Shima E Youkoso 2 Subbed.mp4",
preload: "none",
...
});
```

and a download button to the same file on another host:

```html
<a href="https://hgasm3.com/Harem Shima E Youkoso 2 Subbed.mp4" download>DOWNLOAD</a>
```

`videoListParse` (`Hentaigasm.kt:258-330`) extracts the player URL with
`FILE_REGEX` (line 269, regex at line 396:
`file\s*:\s*["']([^"']+)["']`) and the download URL with
`a[download][href], a[href$=.mp4], source[src$=.mp4], video[src$=.mp4]`
(line 272), normalizes the spaces in the path with `Uri.encode(..., "/")`
(lines 340-346), de-duplicates, and returns them as two `Video` entries
(`Hentaigasm`, `Hentaigasm (Download)`, lines 286-292). The `(Download)`
label is a heuristic on `url.contains("hgasm3")`, not on the "download"
attribute. Both hosts serve identical bytes: same `Content-Length` and
identical MD5 for sampled head and tail ranges (checked 2026-11-22). There is
no HLS or muxed alternative on the page (four posts sampled; only `hgasm1.com`
preview images besides the two MP4 URLs).

## Evidence

### The MP4 is not web-optimized (moov at the end)

Box order of the first bytes (verified on two episodes):

```text
0            ftyp      32 bytes
32           free      8 bytes
40           mdat      156,538,948 bytes   <-- video data
156,538,988  moov      549,493 bytes       <-- index at the END
```

The `moov` box is the last ~549 KB of a 157,088,481-byte file
(157 MB). Sample tables, duration and seek points live there.

A second episode (`Hitori Tsuma 1 Subbed`) shows the same layout:
`ftyp`, `free`, `mdat` (235 MB) first; `moov` last.

Re-checked live on 2026-11-22 (`Aki-Sora ... 1 Subbed`): the same layout,
with `ftyp` 32 B, `free` 8 B, `mdat` 249,384,550 B, `moov` 849,481 B,
total 250,234,071 B.

### Range requests work

The CDN answers byte ranges correctly, so this is not a missing-Range issue:

```text
$ curl -I ...
HTTP/1.1 200 OK
Content-Type: video/mp4
Content-Length: 157088481
Accept-Ranges: bytes

$ curl -r 1000000-1000100 ...
206, 101 bytes
```

### The CDN is throttled

Sustained throughput measured while downloading ranges:

| Host | Speed |
| --- | --- |
| `hgasm2.com` | ~210-270 KB/s |
| `hgasm3.com` | ~140 KB/s |
| Cloudflare control download | ~11 MB/s |

157 MB at ~210 KB/s is roughly 10-13 minutes. The video's average bitrate is
about 157 MB / 946 s ≈ 166 KB/s, so the stream can barely stay ahead of
playback, and any seek needs a burst the CDN cannot deliver.

### Desktop ffmpeg/mpv recovers the index

`ffmpeg`/`mpv` seek to the end to read `moov` and then jump to the target
offset, so they work:

```text
$ ffprobe ... -> duration=946.205000  size=157088481   (fast)
$ ffmpeg -ss 600 -i <url> -frames:v 1 -f null -          (6 s)
$ mpv --no-config --vo=null --ao=null --start=600 --length=8 <url>
  (+) Video --vid=1 (h264 1280x720)
  (+) Audio --aid=1 (aac 2ch 44100Hz)
```

## Root cause

1. Per-connection throttle (primary). Re-measured 2026-11-26: one range
   connection gets ~305 KB/s on `hgasm2.com`; three concurrent connections get
   ~305 KB/s each (~880 KB/s aggregate), and a fourth gets HTTP 429. The
   sampled episode (`Aki-Sora ...`, 250,234,071 B, 1463.5 s) averages ~171 KB/s
   (1.37 Mbit/s), so **one** connection barely stays ahead of playback while
   three leave real headroom. Each start, resume and seek needs a fresh
   request at a new offset plus read-ahead; a single-connection player cannot
   deliver that burst. That is the spinner.
2. Non-faststart MP4 (secondary, not fatal here). The `moov` index is after
   `mdat`, so a player needs the tail before it can know duration and seek
   points. This does **not** mean downloading the whole file when the
   DataSource can seek:
   - ExoPlayer's `Mp4Extractor` sniffs only the first 4 KiB (`Sniffer`,
     `SEARCH_LENGTH = 4 * 1024`), then on the `mdat` header issues
     `RESULT_SEEK` past it (`RELOAD_MINIMUM_SEEK_DISTANCE = 256 KiB`; same
     logic in ExoPlayer 2.18.1 and media3 1.4.1), reads the trailing `moov`,
     then seeks back to the first sample.
   - mpv/ffmpeg (Aniyomi 0.18+ mpvKt and Animiru are both mpv-based, not
     ExoPlayer-based) does the same via its stream layer, which is why
     desktop mpv works.
   On the sampled file the tail read is ~0.85 MB, i.e. a few seconds at the
   measured rates, not a 157-250 MB download. A full sequential read only
   happens when the server/DataSource cannot seek (Range unsupported) or the
   client's player cannot use ranges; this host returns 206 to range
   requests, so that is not the case.

Current clients therefore do not fail because of `moov` placement alone. They
stall when the post-seek read-ahead cannot be refilled quickly on one
connection: `hgasm3.com` is below the video bitrate, and `hgasm2.com` only
barely exceeds it, leaving no headroom for a seek burst. A player that uses
three connections (or a local proxy that does) is not starved.

## Why the extension cannot fix it

- The extension API (`Video`) exposes the URL, a quality label, headers and
  optional subtitle/audio tracks; seeking and buffering are done by the
  player. There is no faststart/player hint, no HLS flag, and no local proxy
  in the extensions-lib version used here (`F078000101`).
- The page offers only the same progressive MP4 on two hosts; there is no HLS
  or faststart variant to prefer, and the two hosts serve identical bytes.
  `hgasm3.com` measured slower than `hgasm2.com`, so preferring the download
  host would make buffering worse.
- Headers do not change the rate: browser, Aniyomi and empty User-Agent
  tests all measured ~225-252 KB/s; `Referer` is already sent.
- Remuxing to `-movflags +faststart` requires the bytes, which the extension
  cannot download and re-serve.

## Workarounds

- Use an Aniyomi build with the parallel stream cache (see below); the internal
  player then uses three connections and a disk cache.
- Download the episode fully in Aniyomi, then play the local file; local MP4
  seeking works.
- Use an external player that handles non-faststart MP4 well (e.g. VLC or MX
  Player).
- Play from the start and avoid seeking on slow connections.

## App-side mitigation (Aniyomi fork, 2026-11-26)

The extension still only supplies the URL. The app can work around the
per-connection throttle from the player side.

Implemented in `G:\Users\fiq\projects\aniyomi-kotlin`:

- A loopback HTTP cache proxy (`app/src/main/java/eu/kanade/tachiyomi/data/stream`)
  that mpv plays through. It fetches 512 KiB chunks with **three parallel range
  requests**, prioritises the range mpv is currently reading, and keeps a
  1 GiB LRU disk cache. This turns ~305 KB/s into ~880 KB/s aggregate.
- Seeking is prioritised: after a seek the requested chunk jumps the prefetch
  queue. Ranges already in the cache are served from disk with no network
  request.
- Seek-bar drags preview locally and issue **one** mpv seek on release. The old
  code issued a seek per drag tick, restarting the HTTP stream dozens of times.
- mpv read-ahead was raised to a 128 MiB demuxer cache, `cache-secs=600`,
  `cache-pause-wait=1`, and a 1 MiB stream buffer.
- Setting: **Player → Advanced → Parallel stream cache** (default on). If the
  host does not support byte ranges, or the URL is HLS/DASH, it falls back to
  the direct URL.
- Live smoke test against the 157 MB sample: probe ~0.9-1.3 s, tail range
  (900 KB) served in ~2.4 s, start range already cached; no 429 while using
  three connections.

Expected: start/resume succeeds in a few seconds, a seek within the cached
region is local, and the whole episode is cached in ~3 minutes while watching.
The hard limit is the host: if it lowers the 3-connection cap or per-connection
rate, no app-side change can exceed it.

## Suggested provider fix

Re-encode/remux uploaded files with the index first:

```bash
ffmpeg -i input.mp4 -c copy -movflags +faststart output.mp4
```

and raise the CDN throughput to comfortably exceed the video bitrate.

## Reproduction commands

```bash
# Inspect box order (first 200 KB)
curl -s -r 0-200000 "https://hgasm2.com/<file>.mp4" -o head.mp4
python -c "import struct;d=open('head.mp4','rb').read();i=0
while i+8<=len(d):
    s=struct.unpack('>I',d[i:i+4])[0];print(i,s,d[i+4:i+8]);i+=s if s>=8 else 1"

# Confirm range support
curl -s -o /dev/null -w '%{http_code}\n' -r 1000000-1000100 "https://hgasm2.com/<file>.mp4"

# Confirm throttling
curl -s -o /dev/null -m 60 -w 'speed=%{speed_download}\n' -r 0-30000000 "https://hgasm2.com/<file>.mp4"

# Desktop seek check
mpv --no-config --vo=null --ao=null --start=600 --length=8 "https://hgasm2.com/<file>.mp4"
```

## Verification pass (Agent 1, 2026-11-22)

Checked against the code in `src/en/hentaigasm/src/eu/kanade/tachiyomi/animeextension/en/hentaigasm/Hentaigasm.kt`
and live HTTP requests.

Confirmed:

- Extension is class `Hentaigasm`, `extVersionCode = 1` (v1). `videoListParse`
  extracts the JW Player `file:` URL and the `a[download]` URL, percent-encodes
  the path spaces, de-duplicates, and returns two `Video` entries.
- Live post HTML matches the doc's snippet (`jwplayer("player_01")...`,
  `preload: "none"`), with `hgasm2.com` for playback and `hgasm3.com` for the
  download button. Four posts sampled: same template, no `.m3u8`, `<video>`,
  `<source>` or iframe alternatives.
- Box order `ftyp`(32) / `free`(8) / `mdat` / `moov`(last) on a live episode,
  and `moov` is the final box. Range requests return 206 with 101 bytes for a
  101-byte range.
- Both hosts report the same `Content-Length` (250,234,071 B) and identical
  MD5 for sampled head (64 KiB) and tail (`moov`) ranges.
- Throughput: `hgasm2.com` ~230 KB/s, `hgasm3.com` ~139 KB/s. Episode average
  bitrate ~171 KB/s. This is consistent with the doc's numbers.
- Desktop recovery: `ffprobe` read duration/size in ~4.3 s;
  `ffmpeg -ss 600 -i <url> -frames:v 1 -f null -` completed in ~6.3 s.

Corrected:

- The doc attributed the non-faststart failure to "ExoPlayer-based clients such
  as Animiru". Animiru (and Aniyomi 0.18+, which replaced its player with
  mpvKt) is mpv-based. ExoPlayer's `Mp4Extractor` also handles a trailing
  `moov`: it seeks over `mdat` (>= 256 KiB) and reads the tail index, then
  seeks back. So no current client must download the whole file just because
  `moov` is last; the full-read case applies only to non-seekable sources. The
  root-cause section was rewritten accordingly.
- Minor: the `Hentaigasm (Download)` label is chosen by `url.contains("hgasm3")`,
  not by the download attribute; a different mirror host would be labelled
  `Hentaigasm 2`.

Not re-measured: the Cloudflare control-download figure and the older
episodes' exact byte counts. Live CDN rates vary with time/location.

