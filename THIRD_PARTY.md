# Third-party material

`core/src/cabac_tables.h` holds constant tables defined by ITU-T H.264. The values were taken from Cisco openh264 (`codec/common/src/common_tables.cpp`, v2.4.1):

```
Copyright (c) 2013, Cisco Systems
All rights reserved.

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice, this
  list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright notice, this
  list of conditions and the following disclaimer in the documentation and/or
  other materials provided with the distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

`core/src/vp9_tables.h` holds constant tables defined by the VP9 bitstream format, taken from libvpx v1.14.1, whose source also served as the reference for the format:

```
Copyright (c) 2010, The WebM Project authors. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

  * Redistributions of source code must retain the above copyright
    notice, this list of conditions and the following disclaimer.

  * Redistributions in binary form must reproduce the above copyright
    notice, this list of conditions and the following disclaimer in
    the documentation and/or other materials provided with the
    distribution.

  * Neither the name of Google, nor the WebM Project, nor the names
    of its contributors may be used to endorse or promote products
    derived from this software without specific prior written
    permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
HOLDER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

`core/src/av1_tables.h` holds constant tables defined by the AV1 bitstream specification, Copyright 2018, The Alliance for Open Media. Licensing information: <http://aomedia.org/license/>. The materials are provided "as is", without warranties of any kind.

**dav1d** 1.5.5 by VideoLAN and the dav1d authors decodes AV1. It is downloaded at build time from a fixed commit. BSD 2-clause licence: [licenses/dav1d-COPYING.txt](licenses/dav1d-COPYING.txt).

**FFmpeg** 7.1.3 provides the decoders for Dolby, DTS, MPEG and Apple Lossless sound (`libavcodec` and `libavutil`, nothing else). It is downloaded at build time from a fixed commit, unchanged, and built without its GPL parts; `core/ffmpeg.cmake` holds the exact configuration, so anyone can rebuild `libaidx_sound.so` with another version. GNU Lesser General Public License 2.1 or later: [licenses/FFmpeg-COPYING.LGPLv2.1.txt](licenses/FFmpeg-COPYING.LGPLv2.1.txt).

**GTCRN** by Rong Xiaobin finds voices in the sound. `engine/src/main/cpp/voice_model.h` holds its published weights, trained on the DNS3 data; the code that runs them is AIDX's own. MIT licence: [licenses/GTCRN.txt](licenses/GTCRN.txt).

Subtitle search uses the service of OpenSubtitles.com with the user's own key.

`core/src/mpeg4_tables.h` holds the coefficient codes defined by the MPEG-4 part 2 standard, with values as published in the Android Open Source Project's m4v_h263 decoder, Copyright 1998-2009 PacketVideo, Apache License 2.0. Notice and licence: [licenses/m4v_h263-NOTICE.txt](licenses/m4v_h263-NOTICE.txt).

The two small picture models were trained by the scripts in `training/`, whose README lists the free photos they used.

The app also uses AndroidX, Media3 and Kotlin libraries under the Apache License 2.0. Network folders use smbj (Apache 2.0) with Bouncy Castle (MIT-style), and casting uses Google's Cast SDK.

Automatic subtitles use whisper.cpp (MIT, ggml-org) and the Whisper models (MIT, OpenAI), which the app downloads from Hugging Face only when the user asks.

The memory-safe bitstream parser is built with Rust 1.101.0. It is dependency-free and uses only Rust core and compiler builtins; the Rust project licenses and copyright notices are included at [licenses/Rust-LICENSE-APACHE.txt](licenses/Rust-LICENSE-APACHE.txt), [licenses/Rust-LICENSE-MIT.txt](licenses/Rust-LICENSE-MIT.txt) and [licenses/Rust-COPYRIGHT.txt](licenses/Rust-COPYRIGHT.txt), from the pinned [Rust source release](https://github.com/rust-lang/rust/tree/1.101.0).
