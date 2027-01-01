# AIDX

An Android video player with its **own video decoders**, written from scratch in C++ with bounded Rust bitstream handling, and a pipeline that spreads the work over the phone's processors.

| Processor | Work |
| --- | --- |
| CPU | Reads up to four pictures of compressed data at the same time and rebuilds finished ones, with their rows spread over several cores |
| Video chip | Decodes what is too heavy for the processor. AIDX still draws its pictures |
| GPU | Clean-up of compression damage, sharpening, high-quality scaling, deinterlacing (OpenGL ES 3), whoever decoded the picture |
| NPU | Judges about twice a second how damaged the video is, beside the playback, and upscales videos to twice their size, by predicting the fine detail that enlarging loses, when the screen is sharper than the video and it is fast enough. It is timed beside the playback before it is used; when it gets too slow it pauses and comes back once it is fast enough again. This works for pictures of the processor and of the video chip, up to 1920x1088. AIDX's own small NNAPI runtime |

A scheduler decides again at every frame. The NPU hands over to the GPU when it falls behind, when the phone is hot or when pictures arrive late, and is tried again after a pause.

The decoder has its own controller. It measures the processor time each picture costs and gives the video that many threads. If pictures still run late it uses every allowed core, and only then saves work: first the smoothing of pictures nothing else refers to, then those pictures themselves. Full quality returns when there is time to spare. A small model learns, video by video, how much work a picture is from its compressed size. The next pictures are already in memory, so a heavy scene gets its cores before it arrives.

## The brain

There is no decoder or processor to choose. One brain gives each part of the work to whatever does it best on this phone, learns from what really happened, and keeps everything it learns on the phone. **Settings > Brain** shows the parts, the lessons and the latest decisions. In the player it can be switched off, which shows the video as it is.

- **Who decodes**: AIDX where the processor keeps up with room to spare, the video chip for the rest; see below
- **Picture**: once a second it checks sharpness, black bars, heat and late pictures, and then **whether its decision helped**. What did not help is taken back, and a kind of decision that keeps failing on this phone is not made again for ten videos
- **Black bars** inside a video are cut off once they are steady and the picture really gets larger. Anything that appears in them, such as subtitles, brings the whole picture back
- **Heat and late pictures**: extras pause before the phone slows down and come back afterwards
- **Sound**: quiet speech up, sudden noise down, more at night or at low volume; it never clips
- **Subtitles** come on when a video speaks a language the phone is not set to. Automatic subtitles get more cores while the video chip decodes, and heavy videos leave the processor to them
- **Frame rate**: measured from the time stamps, because WebM files often do not state it, and passed to the screen

What the user changes by hand stays that way for the rest of the video.

## A better picture

- **Original colours**: every video plays in exactly the colours it was made with. Clean-up, sharpening and upscaling work on brightness detail only
- **Repair faded colours**: a switch for old, foggy or washed-out videos. It belongs to one video and is off by default. AIDX offers it once, with a button, when at least three scenes of a film look faded. Black and white are put back first, with soft ends, then dull colours gain life in the Oklab colour space. No colour changes its hue, strong colours and skin gain least, greys stay grey
- **Sharpening only for soft videos**: AIDX measures how steep the edges of a video are. A video that is sharp already is left alone; a soft one is sharpened as far as its edges allow, without bright lines beside them
- **Clean-up before sharpening**: a small network trained on pictures damaged by five real encoders says how strongly to clean, so sharpening brings out the picture and not the compression
- **Colour steps** in skies and shadows are smoothed and finely dithered, up to Full HD
- HDR and protected videos go from the chip straight to the screen, as Android shows them best

## What AIDX decodes itself

- **H.264**: Baseline (without FMO/ASO), Main, High, High 10, High 4:2:2 and High 4:4:4 up to 10 bits, lossless; progressive, interlaced (field pictures and mixed pairs) and black-and-white
- **H.265 / HEVC**: 4:2:0, 4:2:2 and 4:4:4 with 8 to 12 bits, tiles, including HDR10 and HLG, which are converted for an ordinary screen
- **VP9**: profiles 0 and 2
- **AV1**, on [dav1d](https://github.com/videolan/dav1d) by VideoLAN, whose hand-written ARM code needs about a third of the time of AIDX's own AV1 decoder: 4:2:0, 4:2:2 and 4:4:4 with 8, 10 and 12 bits, with film grain, scaled references and super-resolution
- **MPEG-4 part 2** (DivX, Xvid): Simple and Advanced Simple, with B pictures, quarter samples, global motion, interlacing, data partitioning and packed files
- **MPEG-2 and MPEG-1**: 4:2:0 and 4:2:2, field and frame pictures
- **Motion JPEG**: baseline, 4:2:0, 4:2:2 and 4:4:4

**Sound** that phones often lack is decoded by AIDX as well: Dolby Digital, Digital Plus and TrueHD, DTS (the core and lossless DTS-HD), MPEG layer 1 and 2, and Apple Lossless. It uses the decoders of [FFmpeg](https://ffmpeg.org) under the LGPL, in a library of its own. Surround sound is folded into two channels with the dialogue kept in front, or passed on whole to headphones with spatial sound. If a sound format is still unknown, AIDX says so instead of playing a silent film.

Interlaced video is repaired on the GPU, only where something moved between the two fields.

Protected video (DRM) and rare studio formats (H.265 range-extension and screen-content tools, VP9 with 4:2:2 or 4:4:4 colour, separate colour planes) play through Android's decoder. If AIDX meets a stream it cannot handle, playback moves to Android's decoder at the same position. 

### Loading from the network

Web files are loaded over up to four connections at once, because one connection to a far server is often slower than the line. If the connection is still slower than the video, AIDX waits once and long enough instead of stopping again and again. Servers that allow only one connection get one.

### One engine, two decoders

The processor, with AIDX's own code, and Android's video decoder are two parts of the same engine. The adaptive controller prioritizes CPU + GPU/NPU, then chip + full GPU, chip + light GPU and chip direct when battery is at least 30%. Format support, measured frame timing and thermal limits can override the preference. GPU processing can change without replacing the decoder; decoder changes preserve the playback position but may briefly interrupt the picture.

- The first answer is an estimate from format, size, speed and bit rate and from what such pictures cost before; then the brain remembers how each kind of video really went
- If the processor lags, the chip takes over within about three seconds. If the chip shows pictures late, or either of them fails, the other one continues at the same place. Performance-driven changes have recovery delays; a decoder failure remains a separate safety fallback for that video
- Sound works the same way: AIDX decodes Dolby, DTS and the other formats phones often lack, Android the common ones, and each stands in when the other fails
- If the chip's pictures reach the screen late, extras go first, and then the chip draws directly; that is remembered for this size and speed. The live figures over the video always name the parts really in use

## What makes it different

- **Learns the cores**: tries which processor cores finish pictures soonest, tells Android ahead of time how fast they must run, and remembers what each format costs on this phone
- **Speed test** (Settings > Brain): decodes public clips in every format and shows pictures a second against what each needs
- **Adaptive energy and picture quality:** at 30% battery or above, or while charging, quality takes priority. Below 30%, the engine gives energy efficiency priority and can pause extras if the estimated remaining charge may not finish the movie. See [adaptive engine policy](docs/adaptive-energy-engine.md).
- **Finish by a set time without rushing the dialogue**: only the stretches where nobody speaks are played faster
- **Automatic subtitles** made on the phone, with translation to English, word search and SRT export
- Colour presets and help for colour-weak eyes
- **Press and hold a video**: details of the file, share, open with another app, rename, favourite, watched, play from the beginning, move to the private folder, move to the bin
- **Skip intro**: compares the sound of an episode with its neighbours, finds the opening they share and offers to skip it. Nothing is uploaded and no list is needed
- **Scenes**: looks through a film once, finds where place and mood change, and shows a picture and the first words of each scene
- **Immersive sound**: on headphones the film is placed around you, surround channels beside and behind; on the phone's own speakers left and right move further apart. Voices keep their sound. How much room is added follows the recording. This is signal processing with fixed rules, not a neural network. Where Android places surround sound itself, it is left to Android
- **Clearer voices**: a small neural network (GTCRN, 23 000 numbers, about 1 to 2 % of one core) finds speech in stereo sound and lifts it out of music and noise. By itself it helps a little where talk is hard to hear; the switch does more, about 3 to 4 dB in tests. Music without talk stays as it is. Surround films have their voices in the centre channel, which is lifted instead
- **What did they say?** goes back to the start of the last line and shows it

## Player

- Picture in picture, background sound with a media notification, screen lock, rotation
- Series: episodes in order with watched marks, what to watch next, and the next episode offered during the credits
- Private folder behind the fingerprint, face or screen lock. The videos are in AIDX's own storage, not encrypted a second time, and are deleted when AIDX is uninstalled
- Share a link or a video with AIDX from any app
- A broken connection is tried again for about four minutes and continues at the same place
- Two fingers zoom up to six times; paused videos move picture by picture
- Subtitles from OpenSubtitles.com with your own free key
- Video library with folders, search, sorting and thumbnails; plays the list in order and resumes where you stopped
- Files, and HTTP, HLS, DASH and RTSP links
- Swipes for seek, brightness and volume; double-tap to skip; hold for 2x
- Speed 0.25x to 4x, audio and subtitle tracks, added subtitle files (SRT, VTT, ASS, TTML), subtitle size
- Shared folders (SMB 2 and 3), media servers (DLNA) and casting to Chromecast devices, with Android 17's local network permission
- Music on the phone with covers, untouched by the film sound helpers. It goes on behind the lists with a small bar, and in the car with Android Auto
- Playlists: make them, open and save M3U files, station lists from the web; several videos at once with "Select several"
- Channel lists (M3U) by link, file, Share or "Open with": thousands of channels grouped by country or subject, with search and Refresh; a channel that is off air says why, and web pages such as YouTube open in their own app
- Parental PIN for settings, links, network, the private folder and deleting
- History that can be cleared or switched off, incognito, hidden folders
- Subtitle files with the video's name open by themselves, beside videos on shares and in folders you choose; old files in Cyrillic, Greek, Chinese and other letters are read right; colour, background, edge and bold
- Preferred languages, own equalizer, shuffle and repeat, sound only, headphones back in, a question before mobile data is used, fixed picture shapes
- Swipes, taps, skip length, holding speed and the time until the buttons hide can be changed
- Widget and icon menu to continue watching; light or dark; backup without passwords
- Audio and subtitle delay, jump to time, bookmarks, favourites
- Brightness, contrast, saturation and gamma on the GPU
- Equalizer presets, volume boost, sleep timer, A-B repeat, crop and stretch, saved pictures

## Layout

- `core/`: the C++17 decoders; H.264 and H.265 use the allocation-free Rust NAL framing and RBSP parser in `core/rust/`. Rust is statically linked into the existing decoder library, not a separate Android service or shared library. Pixel reconstruction, the hardware fallback, and all other codecs are unchanged.
- `engine/`: Android library with the native bridge, GPU stage, NPU runtime and Media3 renderer
- `app/`: the player, using the shared N2K02 theme and updater

## Checks

Install [rustup](https://rustup.rs/) alongside the Android NDK and CMake. The repository pins Rust 1.101.0 and the ARM64/x86_64 Android targets in `rust-toolchain.toml`. Once that toolchain is installed, Cargo builds the dependency-free parser with the checked-in lockfile and no network access. The actual Gradle/CMake build links the native code for each existing ABI.

```
rustup show
cargo test --release --locked --offline --manifest-path core/rust/Cargo.toml

cmake -S core -B build/core -G Ninja && cmake --build build/core
ctest --test-dir build/core                                  # parser and NPU runtime on a simulated device
ctest --test-dir build/core -V -R nal_framing                # old-vs-Rust randomized byte equivalence/throughput
python3 core/tests/conformance.py build/core/aidx_cli        # byte-for-byte against FFmpeg
python3 core/tests/fields.py build/core/aidx_cli             # H.264 field pictures
python3 core/tests/hevc.py build/core/aidx_cli               # the same for H.265
python3 core/tests/vp9.py build/core/aidx_cli                # and for VP9
python3 core/tests/av1.py build/core/aidx_cli                # and for AV1, against dav1d
python3 core/tests/mpeg2.py build/core/aidx_cli              # MPEG-1 and 2, almost exact: the transform is free to round
python3 core/tests/mpeg4.py build/core/aidx_cli              # MPEG-4 from FFmpeg and Xvid
python3 core/tests/sound.py build/core/sound_cli             # every sound format against FFmpeg, and damaged packets
python3 core/tests/links.py build/core/aidx_cli              # public clips: exact, and faster than they play
core/tests/fuzz.sh 60                                        # damaged files, memory and thread checkers
./gradlew :engine:testDebugUnitTest                          # no secrets needed
```

The release emulator comparison records APK and per-ABI native sizes, 16 KiB ELF load alignment, three cold starts, PSS, CPU tick sampling and the app's reported dropped/stalled frames against the exact signed [AIDX 1.0 stable package](https://github.com/N2K02/AIDX/releases/tag/v1.0), pinned by SHA-256. These are CI emulator and synthetic workload measurements, not a real phone battery or Android Auto claim.

The app contains FFmpeg's sound decoders only; everything else of FFmpeg is used by the tests alone.

## Releases

Pull requests publish `AIDX <version>-experimental.<n>`; pushes to `main` publish the stable version, starting at 1.0. The repository needs two Actions secrets, `SIGNING_PASSPHRASE` and `N2K02_PACKAGES_TOKEN`.

When pictures of the video chip run late, AIDX takes its extras away step by step and gives them back after 10 calm seconds; a try that was too early doubles that wait, up to two minutes.

## Limits

- The NPU path uses NNAPI, which Android has deprecated. When it is missing or refuses the filter, the GPU does the work.
- H.264, H.265, Dolby and DTS formats may be covered by patents in some countries; no patent review was done.
- Openings are searched only in videos on the phone, and only while a video plays without trouble.

See [THIRD_PARTY.md](THIRD_PARTY.md) for the source of the CABAC constant tables.

The shared decoder library also validates already supplied subtitle UTF-8 bytes in bounded 32 KiB chunks, with at most three carried partial-codepoint bytes. ASCII input can be decoded by the exact Latin-1 fast path; other valid UTF-8 uses the platform decoder without retaining a separate strict-validation character buffer. Native-versus-managed allocation/timing is workload- and runtime-dependent. BOM and legacy charset decoding remain unchanged, and a missing JNI library uses the original strict Java decoder. The release About check uses generated text crossing a chunk boundary; the actual subtitle production decoder is checked for valid, invalid and truncated UTF-8. No subtitle sources or player controls are changed.

### Choosing media and settings

Rounded selectors show the current choice. Short lists open a Material dropdown; longer lists open a searchable vertical chooser. Folders, albums, playlist groups, languages, tracks and picture/audio presets no longer need horizontal swiping. Recent history and series expand vertically; bookmarks can be selected or removed in their chooser.
