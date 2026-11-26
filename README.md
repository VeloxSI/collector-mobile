# CSI Collector Android app

Android 8.0+ app for the SPI-wired CSI collector and its receivers. The app
records timestamped video, controls CSI capture sessions, and manages files on
the collector's SD card. The collector hosts **CSI-Collector** Wi-Fi on channel
1 and accepts one phone at a time. The transmitter and receivers keep their
existing protocol-v3 firmware and wiring.

## Build from source

Install JDK 25 and Android SDK Platform 36 with Build-Tools 36.0.0. Set `JAVA_HOME`
and `ANDROID_HOME`, or open `android/` in Android Studio and configure the JDK
and SDK there. Don't commit machine-specific SDK paths or signing keys.

From the repository root:

```sh
cd android
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
```

On Windows, use `gradlew.bat` instead. The debug APK is written to
`android/app/build/outputs/apk/debug/app-debug.apk` (relative to the repository
root). It is debug-signed and intended for testing, not for Google Play.

## Install and use

1. In a separate checkout of compatible `rx_tx_collector` firmware, build and
   flash the collector: `pio run -e collector_3rx_sd -t upload`. Use
   `collector_3rx_mock` only for testing without a card; mock mode discards
   every CSI record. The firmware is not included in this repository.
2. Install the debug APK from the build step above. Update both app and collector;
   the app shows stats from older firmware but disables session controls.
3. Join **CSI-Collector** in Android Wi-Fi settings using the passphrase set on
   your collector. Choose to stay connected if Android says this network has no
   internet. Configure a unique passphrase before regular use.
4. Grant camera permission and, on Android 8–9, storage permission. Wait for the
   preview, collector clock, and SD-ready status.
5. Optionally enter a session label, then tap **Start session**.
   Video starts first; the collector then opens a new file for each configured
   receiver and begins saving CSI. No CSI files are opened at power-up.
6. Tap **Stop session**. The collector stops accepting new records,
   drains its queue, syncs and closes the CSV files, and acknowledges Stop. The
   app then saves the video. Wait for completion before removing power/card.

Keep the app in the foreground. Leaving it requests a collector Stop and saves
video; the app retries Stop while its process is alive. Killing the process
cannot deliver an offline Stop. Reopen and reconnect to see any still-active
collector session and tap **Stop collection**. A recovered collector
session cannot recreate video that was lost when the app process ended.

## Session names and files

The app uses the phone's local date/time, including milliseconds. For example,
with label `walk`, a session may be named `walk_20261005_143000_123`:

| Location | File |
| --- | --- |
| Phone video gallery | `walk_20261005_143000_123.mp4` |
| Collector SD root | `walk_20261005_143000_123_rx1.csv` |
| Collector SD root | `walk_20261005_143000_123_rx2.csv` |
| Collector SD root | `walk_20261005_143000_123_rx3.csv` |

Only configured receivers get files. Empty labels use `CSI`; label spaces become
underscores. Labels accept up to 32 letters, numbers, spaces, underscores, or
hyphens. Existing CSV files are never overwritten or appended to, and duplicate
names are rejected. Previously saved `csi_rx*_v3.csv` files remain on the card.
The phone clock supplies the **name**; CSV and video synchronization still uses
collector uptime. Filename time precedes the first CSI row because video and
file setup take time. Records from a synchronized receiver backlog before the
session start are excluded; unsynchronized rows remain explicitly marked.

Videos have no audio. Android 10+ saves them to **Movies/CSI Collector**;
Android 8–9 uses the default video location. CSI files stay on the SD card until you download them from the **SD card** window.

## Connection loss and rotation

Temporary Wi-Fi loss, dropped UDP replies, or expired clock sync **does not stop
video or CSI collection**. The app reconnects automatically. Video keeps the
last clock mapping and displays `ESTIMATE - SYNC LOST` with a `~` timestamp until
fresh sync returns. Error grows with time during an outage; estimated frames do
not claim fresh synchronization. A missed stats reply no longer invalidates a
healthy clock estimate, and stats freshness is independent of clock freshness.

If Stop cannot reach the collector, it stays pending and video continues. Tap
**Save video now** to save video immediately while Stop keeps
retrying. In that case CSI can extend past the end of video until Stop reaches
the collector. The app prevents another session until that command resolves.

If the collector reboots, its CSI session ends and it boots back into monitor
mode. Video continues but displays **COLLECTOR RESTARTED**. It does not label the
new boot as the original session clock or automatically reopen the old CSVs.
Tap Stop to save video, then start a new session after reconnecting.

Landscape uses side-by-side camera/controls and scrollable receiver stats.
Orientation changes keep the existing camera/recording alive. Capture rotation
is selected before recording and held for that video; rotating the phone during
recording does not split the file. New recordings use the current orientation.
This follows [CameraX's target-rotation API](https://developer.android.com/reference/androidx/camera/video/VideoCapture).

## Receiver stats and timestamps

Monitoring runs continuously, even with collection stopped or while SD mounting
retries. The app shows storage mode, session state, actual queue capacity (96),
receiver link, CSI frames/s, polls/s, rows formatted and synced, write errors,
receiver drops, collector queue drops, and invalid SPI frames. Rates use a
five-second window. A valid SPI frame, including an empty frame, counts as a
link for three seconds. Row/sync/write-error counters describe the current or
last session; link, rate, and drop counters continue while idle. TX traffic is
inferred from CSI received by the receivers.

The badge is burned into each video frame as `D<days> HH:MM:SS.mmm`. Its clock
mapping comes from four UDP timestamps. Network delay is an uncertainty
indicator. When the camera reports elapsed-realtime timestamps, the badge uses
the frame capture time; otherwise the title has `~` and uses callback time,
which can lag the image by camera processing latency. Neither clock is changed.

CSV schema remains protocol v3: compare `collector_callback_us` with the video
uptime and check `collector_boot_id` and `clock_synced`. The original
`timestamp_us` remains the receiver Wi-Fi MAC timestamp. Software timestamps
and compilation do not prove sub-millisecond alignment; use a shared-event
hardware test to measure timing error on your phone and boards.

## Validation

Automated checks cover status/control layouts, malformed/truncated/late packets,
legacy firmware detection, stable retry IDs, date/time filenames, clock expiry,
holdover, and reboot labeling. The collector's host test covers Start/Stop,
retry/reordered commands, wrong session generations, file error results, safe
names, and record boundaries. Both real-SD and mock firmware profiles compile.
Android build, protocol/path and native UI tests, and lint pass (lint reports non-fatal warnings,
including untranslated UI strings and existing dependency/API warnings).

Physical checks still required:

- Power up: live RX stats, no new CSV until Start.
- Start/Stop twice: distinct CSV sets, matching MP4 stems, headers once per file,
  stopped files flushed, and row counters reset at the next successful Start.
- Drop Wi-Fi during a session, then reconnect: one uninterrupted video with
  estimated frames during the outage and continuing CSI files.
- Tap Stop while offline: Stop retries; reconnect and confirm the collector is
  idle. Also exercise saving video while Stop is pending.
- Rotate in both directions before and during recording: readable controls and
  stats, one video file, and correctly oriented playback.
- Try a second phone: Wi-Fi association is refused until the first disconnects.
- Reboot collector, remove/reinsert SD, or fill the card: verify visible errors,
  preserved existing files, and no mistaken clock alignment across boots.

## SD card file manager

The top menu switches between **Collection** and **SD card**. SD card access is
available only with fresh collector status, mounted real SD storage, and a fully
stopped CSI session. It is disabled while starting, collecting, stopping, saving
video, or waiting for a session command. The collector enforces the same rule;
requesting files directly cannot bypass it.

- Browse folders and file lists. **Up** returns to the parent folder. Lists load
  40 entries at a time, with **Load more** for larger directories.
- **New folder** creates a folder in the current directory.
- Each row's actions menu offers **Rename**, **Download**, and **Delete**.
  Folder deletion also removes its contents and requires confirmation.
- File downloads use Android's system save dialog, letting you choose where to
  save them. Folder downloads become ZIP files containing their subfolders,
  files, and empty folders. The phone builds the ZIP incrementally; the ESP32
  streams one file at a time. **More > Download this folder** includes the
  current directory; at the root it creates `sd-card.zip`.
- Download progress and **Cancel download** are shown in the file manager.
  Failed/cancelled downloads remove the incomplete destination where Android
  permits deletion; otherwise the app tells you to delete it manually.
- **More > Clear SD card** requires typing `CLEAR SD CARD`. This permanently
  deletes the card's contents, retaining its mounted filesystem. It does not
  format the card or reset the SPI buses. Large cards/folders can take a while;
  confirmed deletion cannot be undone by disconnecting the phone.

Returning to **Collection** first releases SD access. CSI cannot start while a
file action or download is in progress. The SD reservation is renewed while the
window remains open; an abandoned reservation expires after 60 idle seconds.
A request already processing pins the reservation until it finishes. If a lease
reply/release is lost, the app reports the uncertainty and the collector remains
protected until it releases or expires. Picker cancellation leaves the SD window
open. Leaving the app closes idle access; an in-flight transfer or confirmed
file action completes on its independent worker while the process remains alive.

Use CSI-Collector Wi-Fi (`192.168.4.1`) for this window. Only that local address
is allowed to use plain HTTP; downloads are explicitly routed through the
collector's Wi-Fi network even when mobile data is enabled. No internet or cloud
service receives the CSI files. The phone's save destination can be a local or
cloud document provider of your choosing. Endpoint leases are bound to the
collector boot and token; restarting the collector invalidates them.

Paths are confined to `/sdcard`; root rename/delete, traversal, symlinks, existing
rename destinations, unsafe FAT names, and malformed UTF-8 are rejected. Managed
paths are limited to 512 UTF-8 bytes and name components to 255 UTF-8 bytes.
The build enables the FAT UTF-8 API and long filenames. Deep/oversized preexisting
paths produce an error rather than an unsafe operation or silent truncation.

The HTTP service runs below UDP clock and SPI reader/writer priorities. Collection
and file management exclude each other using the same session lock. Network and
file I/O never run on Android's main thread. Receiver stats redraw when a new
status sample arrives; the clock/overlay keep their existing update rates. The
previous correction initializing both SPI buses before polling is preserved.

## UI and file-management checks

The native interface uses official Android Material components, system light/dark
colors, labelled inputs, 48dp action targets, and compact landscape controls.
Camera and recording instances are retained across orientation changes. There
are no continuous decorative animations or added work in the CSI capture path.

Unit checks cover the wire flags, path/ZIP containment, legacy compatibility,
clock holdover, and native Material view creation, light/dark contrast, small
landscape layout, and SD navigation blocked during collection. Portable C checks
cover filesystem confinement/UTF-8/JSON, recursive deletion, and exclusive session
versus file admission. Collector SD, mock, and `esp32devc` profiles compile without
changing the partition table. Lint may retain non-fatal warnings for untranslated
strings and existing dependency/API recommendations.

On hardware, verify a new SD session, folder listing, rename/create/delete, file
and nested folder downloads (including empty folders), cancelled save picker,
cancelled transfer, and confirmed clear on disposable test files. Compare a
collection run before/after visiting SD card: receiver rates, drops, invalid
frames, clock replies and continuous video should retain their normal behavior.
Test rotation in both screens and reject file access while collection starts or
stops. Phone/ESP32 timing and real-card latency are not established by host tests.

## SD HTTP API

HTTP port 80, separate from UDP clock. All requests include `X-Collector-Boot`
(the current boot ID as 16 hex characters). `POST /api/sd/lease` obtains a token
and atomically reserves idle storage; it returns `{token,bootId,expiresIn:60}`.
Requests under that lease include `X-SD-Token`. `POST /api/sd/lease` renews it;
`DELETE /api/sd/lease` releases it. The file manager renews every 20 seconds.

| Method / endpoint | Request / result |
| --- | --- |
| GET `/api/sd/list?path=/&offset=0&limit=40` | `{path,entries:[{name,path,directory,size,modified}],nextOffset}`; timestamps Unix seconds |
| POST `/api/sd/mkdir` | `{path}` |
| POST `/api/sd/rename` | `{path,newPath}`; does not overwrite |
| POST `/api/sd/delete` | `{path}`; recursive for folders |
| POST `/api/sd/clear` | `{confirm:"CLEAR SD CARD"}` |
| GET `/api/sd/download?path=...` | Chunked binary file stream; listed file size supplies progress |

Errors return `{error,message}` and an appropriate HTTP status. Failed or
interrupted recursive operations may have already removed some entries; inspect
the card before retrying. Clear does not erase internal ESP32 flash or settings.

## UDP wire protocol

`ECLK` version 1, big-endian, port `47777`. Probe (`1`) and discovery (`2`) keep
the original 16-byte request and 36-byte reply. Status (`3`) uses a 16-byte
request and now returns 256 bytes with type `0x83`. The first 164 bytes preserve
the previous status layout. The app also accepts legacy 164-byte status replies.

Bytes 0–35: magic/version/type, sequence at 8 (u32), boot ID at 12 (u64), receive
time at 20 and send time at 28 (u64 microseconds). Bytes 36–43: receiver count,
flags (mock bit 0, storage-ready bit 1, files-reserved bit 2, file-service-supported bit 3), queue depth (u16), rate window ms (u32).
RX1/RX2/RX3 slots at 44/84/124 are each 40 bytes: ID, valid link, two reserved
bytes, then nine u32 values: data rate tenths/s, poll rate tenths/s, rows written,
rows synced, RX drops, collector drops, invalid frames, write errors, last valid
SPI-frame age ms.

| Offset | Session extension |
| --- | --- |
| 164 | State u8: idle 0, starting 1, active 2, stopping 3, error 4 |
| 165 | Result u8: OK 0, pending 1, busy 2, bad name 3, storage unavailable 4, name exists 5, I/O error 6, wrong session 7, wrong boot 8 |
| 166 | Writer queue capacity u16 |
| 168 | Session generation u32 |
| 172 | Command ID u32 |
| 176 | Collection start uptime u64 microseconds |
| 184 | Stop acceptance uptime u64 microseconds |
| 192 | Session name, 64 bytes ASCII including NUL |

Start (`4`) and Stop (`5`) requests are 96 bytes. Bytes 0–15 use the normal
request layout; offset 16 is expected boot ID u64, 24 command ID u32 (nonzero),
28 generation u32 (zero for Start, current generation for Stop), and 32 the
64-byte NUL-terminated session name. Replies are status-shaped with type `0x84`
or `0x85`; result and command ID refer to that request. `pending` means admitted,
not complete: poll status or repeat the **same command ID/payload** until final.
The collector caches the last eight admitted commands. Wrong boot or wrong
Stop generation/name cannot stop a newer session. Records are tagged with their
session generation so old queued data cannot spill into the next session.

## Download optimization (v1.3)

The collector now reads aligned 8 KiB blocks directly from the file descriptor,
replacing the 2 KiB stdio reads. It yields one scheduler tick after 50 ms of transfer
work instead of sleeping after every block. This removes the previous roughly
200 KB/s pacing ceiling while keeping periodic time for watchdog-monitored idle
tasks. Clock, SPI reader and writer priorities retain their existing higher
levels; receiver polling and clock synchronization remain active during SD use.

TCP_NODELAY is enabled only on the download connection and the socket's previous
setting is restored afterward. The transfer helper handles short/interrupted
reads, propagates read/send errors, and uses bounded memory. Session/file leases,
SD bus setup, radio settings, global TCP buffers and CSI capture logic are not
altered by this optimization. The shared firmware workspace grows by 6 KiB; the
collector build still fits the existing 1 MiB application partition.

The phone reuses its 32 KiB download buffer across folder entries and batches
writes to the selected save destination with a 64 KiB output buffer. ZIP downloads
retain streaming and no-compression behavior. Progress shows an average payload
rate in KB/s or MB/s; the final average includes the output's final flush/close.
Folder rates include directory requests and earlier files. These are measured
end-to-end rates, not the Wi-Fi link's advertised bitrate.

Install the new APK and flash the collector profile again. Explicit collector
profiles now select collector firmware even when the project entry point was
manually switched to the transmitter. The current default esp32dev profile still
selects the transmitter because CSI_FIRMWARE_RX=0. Set that flag to 1 when flashing
receiver firmware; do not copy board sources over src/main.c.

Compare the same large CSV before/after on the same phone/card and distance from
the collector. The app displays speed, and the collector logs bytes, elapsed time,
rate and success/failure after each download. Cancel a transfer and verify its
partial output is removed, download a folder ZIP and verify its contents, then
return to Collection and verify receiver rates, drops, invalid frames and clock
sync are normal. The exact speed improvement requires this hardware test.
