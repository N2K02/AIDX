# AIDX

An Android video player with its **own video decoders**, written from scratch in C++, and a pipeline that spreads the work over the phone's processors.

| Processor | Work |
| --- | --- |
| CPU | Reads up to four pictures of compressed data at the same time and rebuilds finished ones, with their rows spread over several cores |
| GPU | Colour conversion, high-quality scaling, sharpening, AI colour, deinterlacing (OpenGL ES 3) |
| NPU | Predicts the fine detail that enlarging a small video loses, or sharpens, through AIDX's own small NNAPI runtime on its own thread |

A scheduler decides again at every frame. The NPU hands over to the GPU when it falls behind, when the phone is hot or when pictures arrive late, and is tried again after a pause.

The decoder has its own controller. It measures the processor time each picture costs and gives the video that many threads. If pictures still run late it uses every allowed core, and only then saves work: first the smoothing of pictures nothing else refers to, then those pictures themselves. Full quality returns when there is time to spare. A small model learns, video by video, how much work a picture is from its compressed size. The next pictures are already in memory, so a heavy scene gets its cores before it arrives.

Above it sits the **brain**, which learns on the phone. It knows five plans: CPU with NPU detail, CPU with NPU sharpening, CPU with GPU sharpening, CPU alone, and the video chip. For each it keeps a small regression model (a weight vector and an uncertainty matrix) of battery current and late pictures against resolution, frame rate, heat and screen brightness. Every steady 20 seconds of playback off the charger corrects the model. The plan with the best mix of power, smoothness and picture wins, with a margin so near-equal plans do not flicker. With **Save power** selected it also picks the decoder before the first picture and may move it later without rebuilding the player, at most every five minutes, sooner when the phone is hot. The decoding step itself can only run on the CPU (AIDX) or the video chip; the GPU and NPU do the picture work around it. Nothing it learns leaves the phone.

## Autopilot

On by default. Once a second it looks at the video, the screen, the sound and the phone, decides, and then **checks whether the decision helped**. What did not help is taken back, and a kind of decision that keeps failing on this phone is not made again for ten videos.

- **Heat**: uses Android's own forecast to pause picture extras before the phone slows down
- **Late pictures**: pauses the extras; if as many pictures are late afterwards, they were not the cause and come back
- **Black bars** inside a video are cut off once they are steady and the picture really gets larger. Anything that appears in them, such as subtitles, brings the whole picture back
- **Sharpness** fits the enlargement on this screen and how strongly the file is compressed
- **Sound**: quiet speech up, sudden noise down, more at night or at low volume; it never clips
- **Subtitles** come on when a video speaks a language the phone is not set to
- **Frame rate**: measured from the time stamps, because WebM files often do not state it, and passed to the screen

What the user changes by hand stays that way for the rest of the video.

**Settings > Processors** lists what it has learned and the latest decisions with their reasons.

## What AIDX decodes itself

- **H.264**: Baseline (without FMO/ASO), Main, High, High 10, High 4:2:2 and High 4:4:4 up to 10 bits, lossless; progressive, interlaced (field pictures and mixed pairs) and black-and-white
- **H.265 / HEVC**: 4:2:0, 4:2:2 and 4:4:4 with 8 to 12 bits, tiles, including HDR10 and HLG, which are converted for an ordinary screen
- **VP9**: profiles 0 and 2
- **AV1**, on [dav1d](https://github.com/videolan/dav1d) by VideoLAN, whose hand-written ARM code needs about a third of the time of AIDX's own AV1 decoder: 4:2:0, 4:2:2 and 4:4:4 with 8, 10 and 12 bits, with film grain, scaled references and super-resolution
- **MPEG-4 part 2** (DivX, Xvid): Simple and Advanced Simple, with B pictures, quarter samples, global motion, interlacing, data partitioning and packed files
- **MPEG-2 and MPEG-1**: 4:2:0 and 4:2:2, field and frame pictures
- **Motion JPEG**: baseline, 4:2:0, 4:2:2 and 4:4:4

Interlaced video is repaired on the GPU, only where something moved between the two fields.

Protected video (DRM) and rare studio formats (H.265 range-extension and screen-content tools, VP9 with 4:2:2 or 4:4:4 colour, separate colour planes) play through Android's decoder. If AIDX meets a stream it cannot handle, playback moves to Android's decoder at the same position. 

### Loading from the network

Web files are loaded over up to four connections at once, because one connection to a far server is often slower than the line. If the connection is still slower than the video, AIDX waits once and long enough instead of stopping again and again. Servers that allow only one connection get one.

### Sharing with the video chip

**AIDX + video chip** is the default. AIDX decodes everything the processor can keep up with; the chip takes videos that are too heavy. The first answer is an estimate from format, size, speed and bit rate and from what such pictures cost before. If AIDX lags anyway, it notices within about three seconds and hands over inside the running player, and it remembers how that kind of video went. When the chip cannot decode a format, AIDX keeps it. Sharpening, colours and cutting off black bars only work while AIDX decodes.
 The live figures over the video always name the decoder and processors really in use.

AIDX's decoder runs on the CPU, so it uses more battery than the phone's video chip. **Settings > Decoder** offers AIDX + video chip (the default), AIDX only, Save power, and Video chip only.

## What makes it different

- **Learns the cores**: tries which processor cores finish pictures soonest, tells Android ahead of time how fast they must run, and remembers what each format costs on this phone
- **Speed test** (Settings > Decoder): decodes public clips in every format and shows pictures a second against what each needs
- **Finish on battery**: measures the real drain and, if the film would be cut short, pauses extras first and then, if it may be used, hands decoding to the video chip
- **Finish by a set time without rushing the dialogue**: only the stretches where nobody speaks are played faster
- **Automatic subtitles** made on the phone, with translation to English, word search and SRT export
- **AI colour**: a small model corrects black level, brightness and colour casts scene by scene, and learns from your own slider changes; **Compare** shows the original on the left half. Not used on HDR
- Colour presets and help for colour-weak eyes
- **What did they say?** goes back to the start of the last line and shows it

## Player

- Picture in picture, background sound with a media notification, screen lock, rotation
- Video library with folders, search, sorting and thumbnails; plays the list in order and resumes where you stopped
- Files, and HTTP, HLS, DASH and RTSP links
- Swipes for seek, brightness and volume; double-tap to skip; hold for 2x
- Speed 0.25x to 4x, audio and subtitle tracks, added subtitle files (SRT, VTT, ASS, TTML), subtitle size
- Shared folders (SMB 2 and 3) and casting to Chromecast devices, with Android 17's local network permission
- Audio and subtitle delay, jump to time, bookmarks, favourites
- Brightness, contrast, saturation and gamma on the GPU, for videos AIDX decodes
- Equalizer presets, volume boost, sleep timer, A-B repeat, crop and stretch, saved pictures

## Layout

- `core/`: the decoders, plain C++17, no dependencies
- `engine/`: Android library with the native bridge, GPU stage, NPU runtime and Media3 renderer
- `app/`: the player, using the shared N2K02 theme and updater

## Checks

```
cmake -S core -B build/core -G Ninja && cmake --build build/core
ctest --test-dir build/core                                  # NPU runtime, simulated device
python3 core/tests/conformance.py build/core/aidx_cli        # byte-for-byte against FFmpeg
python3 core/tests/fields.py build/core/aidx_cli             # H.264 field pictures
python3 core/tests/hevc.py build/core/aidx_cli               # the same for H.265
python3 core/tests/vp9.py build/core/aidx_cli                # and for VP9
python3 core/tests/av1.py build/core/aidx_cli                # and for AV1, against dav1d
python3 core/tests/mpeg2.py build/core/aidx_cli              # MPEG-1 and 2, almost exact: the transform is free to round
python3 core/tests/mpeg4.py build/core/aidx_cli              # MPEG-4 from FFmpeg and Xvid
python3 core/tests/links.py build/core/aidx_cli              # public clips: exact, and faster than they play
core/tests/fuzz.sh 60                                        # damaged files, memory and thread checkers
./gradlew :engine:testDebugUnitTest                          # no secrets needed
```

FFmpeg is used only by the tests, never by the app.

## Releases

Pull requests publish `AIDX <version>-experimental.<n>`; pushes to `main` publish the stable version, starting at 1.0. The repository needs two Actions secrets, `SIGNING_PASSPHRASE` and `N2K02_PACKAGES_TOKEN`.

## Limits

- The NPU path uses NNAPI, which Android has deprecated. When it is missing or refuses the filter, the GPU does the work.
- H.264 may be covered by patents in some countries; no patent review was done.

See [THIRD_PARTY.md](THIRD_PARTY.md) for the source of the CABAC constant tables.
