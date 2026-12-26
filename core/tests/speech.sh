#!/usr/bin/env bash
# Builds the speech bridge for this computer, runs it on a public recording and checks the words.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd); t=$(mktemp -d); trap 'rm -rf "$t"' EXIT
tag=$(grep -oE 'GIT_TAG v[0-9.]+' "$root/engine/src/main/cpp/CMakeLists.txt" | cut -d' ' -f2)
git clone -q --depth 1 -b "$tag" https://github.com/ggml-org/whisper.cpp "$t/w" 2>/dev/null
cmake -S "$t/w" -B "$t/b" -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DGGML_OPENMP=OFF -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_EXAMPLES=OFF -DWHISPER_BUILD_SERVER=OFF >/dev/null
cmake --build "$t/b" -j"$(nproc)" >/dev/null
# The same download rule as the app: the host's checksum must match.
url=https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin
sum=$(curl -sSI "$url" | tr -d '\r"' | awk 'tolower($1)=="x-linked-etag:"{print $2}')
curl -sSL -o "$t/model.bin" "$url"
echo "$sum  $t/model.bin" | sha256sum -c -
mkdir -p "$t/java/com/aidx/engine"
cat > "$t/java/com/aidx/engine/SpeechNative.java" <<'J'
package com.aidx.engine;
import java.nio.*; import java.nio.file.*;
public class SpeechNative {
  native long open(String p); native void close(long h); native void cancel(long h);
  native byte[] transcribe(long h, float[] pcm, int n, int threads, String lang, boolean translate);
  public static void main(String[] a) throws Exception {
    System.load(a[0]);
    SpeechNative s = new SpeechNative();
    if (s.open("/does/not/exist") != 0) throw new Error("opened a missing model");
    long h = s.open(a[1]);
    ShortBuffer b = ByteBuffer.wrap(Files.readAllBytes(Path.of(a[2]))).order(ByteOrder.LITTLE_ENDIAN).position(44).slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
    float[] x = new float[b.remaining()];
    for (int i = 0; i < x.length; i++) x[i] = b.get(i) / 32768f;
    String t = new String(s.transcribe(h, x, x.length, 2, "auto", false), "UTF-8");
    System.out.println(t);
    if (!t.startsWith("en\n") || !t.toLowerCase().contains("your country")) throw new Error("wrong words");
    s.cancel(h);
    if (s.transcribe(h, x, x.length, 2, "en", false) != null) throw new Error("cancel was ignored");
    s.close(h);
  }
}
J
javac -d "$t/java" "$t/java/com/aidx/engine/SpeechNative.java"
home=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
g++ -std=c++17 -O2 -shared -fPIC -I"$t/w/include" -I"$t/w/ggml/include" -I"$home/include" -I"$home/include/linux" "$root/engine/src/main/cpp/speech.cpp" -o "$t/libaidx_speech.so" \
  $(find "$t/b" -name 'libwhisper.a') -Wl,--start-group $(find "$t/b" -name 'libggml*.a') -Wl,--end-group -lpthread -ldl
java -cp "$t/java" com.aidx.engine.SpeechNative "$t/libaidx_speech.so" "$t/model.bin" "$t/w/samples/jfk.wav"
echo "speech passed"
