<img src="docs/icon.png" alt="BBSTerm icon" width="96" align="right">

# BBSTerm

An open-source BBS terminal for Android, built for the way BBSes actually
look: CP437 ANSI on an 80-column screen, shown on a phone in portrait with the
keyboard up.

> **Status:** step 1 of 3 plus downloads (telnet, ANSI/CP437 screen, 40/80-column view,
> key bar, phone book, background connection, Zmodem/Ymodem/Xmodem downloads and uploads).  "BBSTerm" is a working name.

---

## The problem

BBSes draw for an 80x25 PC screen.  A phone in portrait is roughly 40 columns
of readable text, and the on-screen keyboard takes half the height.  Most
Android terminals either shrink 80 columns until it is unreadable, or reflow
the text and break the ANSI art and full-screen menus.

## Design

### 1. The BBS screen and the phone's view are separate

* The app keeps a **virtual screen** the size the BBS expects (80x25 by default;
  80x50, 40x25, 40x50, 80x24, 132x37 or any custom size per board).  Every ANSI sequence draws into
  it with absolute positioning, exactly as on a PC.  The BBS is told this size
  (telnet NAWS) and it never changes because of zooming or the keyboard.
* The phone shows a **viewport** onto that screen:
  * **Columns across:** 40 (big, readable) up to the full 80, chosen in
    Settings, by **pinch-to-zoom**, by **double-tap**, or with the **40/80
    key** on the key bar.
  * **Follow cursor:** the viewport pans sideways (in quarter-screen steps so
    text doesn't jitter) and up/down to keep the cursor in view.
  * **Manual pan:** drag the screen; this turns Follow off until you tap
    **Follow** again.

### 2. The keyboard decides how many rows show

The terminal fills whatever is left above the keyboard.  The layout uses
Android's `WindowInsets` (`safeDrawing`, which includes the IME), so when the
keyboard opens, closes, floats, or changes height the number of visible rows
changes with it.  In the 40-column view a typical phone shows about 25 rows
above the keyboard; with a 50-row screen, or a smaller keyboard, the viewport
follows the cursor vertically too.

### 3. Pixel-exact CP437 rendering

* Glyphs come from real PC ROM fonts (IBM VGA 8x16, IBM EGA 8x8 for 50-row
  screens), drawn as bitmaps, not from an Android font, so box drawing,
  shading blocks and ANSI art line up exactly.
* The screen is drawn into an off-screen bitmap (one pixel per font pixel,
  only changed rows are redrawn) and scaled to the viewport, sharp by default
  or smoothed if preferred.
* 16-colour VGA palette, bold-as-bright, blink, **iCE colours** (blink as
  bright background, switchable by the BBS with `ESC[?33h`).  256-colour and
  24-bit colour codes are folded onto the 16 colours.
* UTF-8 boards are supported: text is mapped onto the matching CP437 glyphs.

### 4. Emulation

ANSI-BBS as SyncTERM / ANSI.SYS do it: cursor movement and positioning,
erase line/screen (with the current background colour), insert/delete
characters and lines, scroll regions, save/restore cursor, autowrap with the
"last column" rule (so 80-character lines and the bottom-right cell behave),
cursor show/hide, and the cursor-position report BBSes use to detect ANSI and
screen size.

### 5. Connections

* **Telnet** with BINARY, SUPPRESS-GO-AHEAD, ECHO, TERMINAL-TYPE (sends "ANSI"
  by default, configurable) and NAWS window size; IAC escaping and CR/NUL
  handling.  **Raw TCP** for boards that don't speak telnet.
* Planned: SSH, RLogin, and websocket (for boards that only offer a web terminal).

### 6. Keyboard and key bar

* Keyboard input uses a "no suggestions" input type so predictive keyboards
  don't hold letters back or autocorrect.  Hardware/Bluetooth keyboards work
  too (arrows, F-keys, Home/End, PgUp/PgDn, Ctrl and Alt).
* A **key bar** above the keyboard: show/hide keyboard, 40/80, Follow, Esc,
  Tab, Ctrl (applies to the next key), arrows, Backspace, Home, End, PgUp,
  PgDn, Ins, Del, User / Pass (types the saved login), Hang up, and an
  optional F1–F12 row.
* Keys send the ANSI-BBS codes SyncTERM uses (e.g. Home `ESC[H`, End `ESC[K`,
  PgUp `ESC[V`, PgDn `ESC[U`).  Backspace sends ^H or DEL, per board.
* Long-press the screen to copy its text.

### 7. Staying connected in the background

While connected, an ongoing notification ("Connected to …", with a **Hang up**
button; tap it to return to the terminal) runs as an Android foreground
service, so the connection stays open while you use other apps.  If the board
hangs up while you're away, a "Disconnected from …" notification says so.
On Android 13+ the app asks once for permission to show notifications; the
connection is kept either way.

### 8. Downloads

* **Zmodem** starts by itself when the BBS begins sending (can be turned off
  in Settings).  Batches, CRC-16 and CRC-32, 1k–8k+ blocks ("ZedZap"), and
  recovery from line errors are supported.  Remote commands are refused.
* **Ymodem** (batch), **Ymodem-G** and **Xmodem** (CRC, checksum and 1K) are
  started with the **Download** key after starting the download on the BBS.
  Xmodem asks for a file name, since the protocol doesn't send one.
* A bar above the key bar shows the file, progress, speed and errors, with
  **Cancel**; when finished it lists the saved files with **Open**.  The
  ongoing notification shows progress while you're in another app.
* Files go to **Download/BBSTerm** (Android 10+), or to a folder you choose
  in Settings.  Partial files are removed if a transfer fails; existing files
  are never overwritten (Android adds " (1)").
* While a transfer runs, typing is not sent to the BBS.

### 9. Uploads

* **Zmodem**: when the BBS is ready to receive, the Android file picker opens
  by itself; pick one or more files (or back out, which tells the BBS to
  stop waiting).  CRC-32, streaming with a 32 KB window, the receiver's
  buffer size, and resuming after line errors are supported.
* **Ymodem** (batch; Ymodem-G is used automatically when the BBS asks for it)
  and **Xmodem** (one file, CRC or checksum) are started with the **Upload**
  key after starting the upload on the BBS.  Xmodem pads the last block with
  ^Z, as the protocol requires.
* Progress shows in the same bar and in the notification.

### 10. Phone book

* Name, address, port, protocol, screen size, character set, backspace key,
  terminal type, user name, password, notes; last-called date and call count.
* Stored as JSON in the app's private storage.  **Passwords are encrypted**
  with an AES-256-GCM key held in the Android Keystore and are excluded from
  backups.
* **Import** SyncTERM's `syncterm.lst` and the Telnet BBS Guide list (same
  format); **export** as `syncterm.lst` (passwords are never exported).

### 11. Sound (0.5.0)

* **SyncTERM sound commands** (APC `SyncTERM:A;…`): Load, LoadBlob, Synth,
  Copy, Queue (fade in/out, crossfade, loop, per-sound volume), Flush,
  Volume (with ramps) and Update, on SyncTERM's 256 slots and 16 channels,
  mixed and played through the media volume.  WAV is decoded directly; Ogg
  Vorbis/Opus, MP3 and FLAC through Android's decoders.  Wait, QueueMIDI and
  QueueModule are not supported (the MIDI/module queries answer "no").
* **SyncTERM file cache** (`SyncTERM:C;S` store, `C;L` list with MD5 sums):
  one folder per BBS in the app's private storage, kept between calls so doors
  don't re-send sounds, trimmed oldest-first past 96 MB.
* **Queries** doors use to decide whether to send sound (`SyncTERM:Q;libsndfile`,
  `libsndfileFormat`, `midi`, `module`, `JXL`) are answered, and `ESC[c` is
  answered as CTerm 1.316, as SyncTERM does.
* **ANSI music**: `ESC[|` and `ESC[N` … `^N` (and `ESC[M` … `^N` when turned on
  in Settings, or by the BBS with `ESC[=2M`), BASIC PLAY syntax, played as a
  square wave on the music channel.
* Settings → Sound → "Play BBS sounds and music" turns it all off (the
  queries then say there's no sound).

### 12. Kitty pictures and TAP sound (0.6.0)

For doors written with [bbs-common](https://github.com/pridkett/bbs-common):

* **Kitty graphics** (APC `G…`): store (`a=t`), store and show (`a=T`), show
  (`a=p`, with source rectangles, cell offsets, `c`/`r` scaling and z order),
  delete (`a=d` by all / id / placement / cursor / cell / column / row / z;
  capitals also free the data), query (`a=q`), and in-place edits of a stored
  picture (`a=f` / `a=c` on frame 1).  PNG, RGB and RGBA, zlib, chunked
  uploads, quiet replies.  Animation is answered "not supported", so doors
  send whole pictures instead.  Pictures are drawn over the text in font
  pixels (8x16 per character, 8x8 on 50-row screens: the same as SyncTERM),
  move with the text when it scrolls and go away on clear screen; `ESC[14t`,
  `ESC[16t` and `ESC[18t` report the sizes.  Up to 64 MB of pictures are kept,
  least recently used first out.
* **TAP sound** (terminal audio protocol, APC `A a=…`, complete clips with the
  `rg-mix-1` extension): query, chunked upload of raw 16-bit PCM or Ogg Opus
  (Android 10 and later), play / pause / resume / stop with volume, loops and
  fades, delete.  Two buses, effects and music, one sound at a time on each,
  mixed with the SyncTERM sound.  The Sound setting turns it off too.

---

## Roadmap

| Step | What |
|---|---|
| **1 (this)** | Telnet/raw, ANSI/CP437 emulation, 40/80 viewport with keyboard-aware rows, key bar, phone book with import/export, settings, background connection |
| 2 | SSH and RLogin (file transfers are done); scrollback viewer; capture to file; save screen as .ANS/.PNG; customisable key bar per board |
| 3 | ~~ANSI music and SyncTERM sound~~ (done in 0.5.0); **sixel graphics** drawn as an image layer on the character grid; more fonts (Amiga Topaz, C64 PETSCII, 9-pixel VGA) |

The parser already collects DCS (sixel) data without printing it as garbage,
so sixel plugs into it.

---

## Building

* **Phone:** each push builds an APK on GitHub Actions; download it from the
  run's *Artifacts* on the Actions tab and install it (allow "install unknown
  apps" for your browser or file manager).
* **Android Studio:** open this folder; it will use its own JDK and SDK.
  Needs Android SDK platform 37 (Android 17).
* **Command line:** `./gradlew assembleDebug` (JDK 17 or newer), APK in
  `app/build/outputs/apk/debug/`.  `./gradlew testDebugUnitTest` runs the
  emulation, telnet and phone-book tests.  The transfer tests download real
  files sent by lrzsz's `lsz`/`sz` and upload to its `lrz`/`rz`; they are
  skipped when lrzsz isn't installed (`sudo apt install lrzsz`, or set
  `LSZ=` / `LRZ=` to the programs).

Debug builds are signed with `app/debug.keystore` (kept in the project on
purpose, password `android`), so any debug build installs over any other.
Sign releases with your own key.

Requirements: Android 8.0 (API 26) or newer; targets Android 17 (API 37).

### Project layout

```
app/src/main/java/net/shadowscope/bbsterm/
  terminal/  Screen (virtual screen), AnsiParser, Cp437, BitmapFont,
             KittyGraphics + KittyImages (Kitty pictures)
  net/       Telnet (protocol layer), Session (socket -> telnet -> parser / transfer)
  audio/     SyncTermApc (APC commands), Tap (TAP sound), TermCache, Mixer + SoundEngine (AudioTrack),
             AudioDecoder (WAV + MediaCodec), AnsiMusic, Pcm
  transfer/  Zmodem/Xmodem receivers and senders, ZmodemDetector, AndroidDownloads/Uploads
  data/      PhoneBook + Entry, SecretStore (Keystore), SynctermList, Settings
  ui/        TerminalView (rendering, viewport, gestures, keyboard),
             TerminalScreen (key bar), PhoneBookScreen, SettingsScreen
app/src/main/assets/fonts/   CP437 bitmap fonts
app/src/test/                unit tests + RenderAnsiTool (renders .ANS to PNG)
```

## Licence

GPL-3.0-or-later (see `LICENSE`).  The bundled fonts are CC BY-SA 4.0 by VileR
(see `NOTICE.md`).
