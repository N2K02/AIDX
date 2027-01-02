// Independent legacy parser comparison across malformed/randomized inputs,
// both H.264/H.265 packet layouts, and an informational host throughput result.
#include "../src/bits.h"
#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <random>

using namespace aidx;

static void check(bool ok, const char* what) {
  if (!ok) { std::fprintf(stderr, "NAL framing: %s\n", what); std::abort(); }
}

struct Position {
  size_t offset, length;
  bool operator==(const Position& r) const { return offset == r.offset && length == r.length; }
};

static std::vector<Position> oldFraming(const std::vector<uint8_t>& bytes, unsigned width, bool trim) {
  const size_t n = bytes.size();
  std::vector<Position> units;
  if (width) {
    for (size_t p = 0; p + width <= n;) {
      size_t length = 0;
      for (unsigned j = 0; j < width; ++j) length = (length << 8) | bytes[p++];
      length = std::min(length, n - p);
      units.push_back({p, length});
      p += length;
    }
  } else {
    auto start = [&](size_t k) {
      while (k + 3 <= n && !(bytes[k] == 0 && bytes[k + 1] == 0 && bytes[k + 2] == 1)) ++k;
      return k + 3 <= n ? k : n;
    };
    for (size_t i = start(0); i < n;) {
      const size_t b = i + 3, e = start(b);
      size_t t = e;
      if (trim) while (t > b && !bytes[t - 1]) --t;
      units.push_back({b, t - b}); i = e;
    }
  }
  return units;
}

static std::vector<Position> rustFraming(const std::vector<uint8_t>& bytes, unsigned width, bool trim) {
  std::vector<Position> units;
  check(forEachNal(bytes.data(), bytes.size(), width, trim, [&](const uint8_t* p, size_t n) {
    units.push_back({size_t(p - bytes.data()), n}); return true;
  }), "foreign range must stay inside the packet");
  return units;
}

static std::vector<uint8_t> oldUnescape(const uint8_t* bytes, size_t n) {
  std::vector<uint8_t> out; out.reserve(n + 8);
  int zeros = 0;
  for (size_t i = 0; i < n; ++i) {
    if (zeros >= 2 && bytes[i] == 3) { zeros = 0; continue; }
    zeros = bytes[i] ? 0 : zeros + 1;
    out.push_back(bytes[i]);
  }
  return out;
}

static void equivalent(const std::vector<uint8_t>& bytes) {
  for (unsigned width = 0; width <= 4; ++width) {
    for (bool trim : {false, true})
      check(oldFraming(bytes, width, trim) == rustFraming(bytes, width, trim), "framing differs from original");
  }
  check(oldUnescape(bytes.data(), bytes.size()) == unescape(bytes.data(), bytes.size()), "RBSP differs from original");
}

int main() {
  equivalent({});
  equivalent({0,0,1,0,0,0,1,0,0,3,0,0,3,3,0,0,1,7,0,0,0});
  equivalent({0xff,0xff,0xff,0xff,0,0,3,0});
  equivalent(std::vector<uint8_t>(4096, 0));
  equivalent(std::vector<uint8_t>(4096, 3));
  std::mt19937 rng(20261231);
  for (int c = 0; c < 2500; ++c) {
    std::vector<uint8_t> bytes(rng() % 2048);
    for (auto& b : bytes) b = uint8_t(rng() % (c % 2 ? 5 : 256));
    for (size_t i = 0; i + 4 < bytes.size(); i += 17 + rng() % 61) {
      bytes[i] = bytes[i+1] = 0; bytes[i+2] = c % 2 ? 3 : 1;
    }
    equivalent(bytes);
  }
  const uint8_t sample[]{0,0,1,0x65,0,0,1,0x67};
  int visits = 0;
  check(!forEachNal(sample, sizeof sample, 0, true, [&](const uint8_t*, size_t) {
    ++visits; return false;
  }) && visits == 1, "decoder rejection must immediately stop packet walk");

  // Byte-heavy synthetic payload resembles ordinary escaped NALs without
  // fetching a clip or depending on the host clock's absolute speed.
  std::vector<uint8_t> large(2 * 1024 * 1024);
  for (auto& b : large) b = uint8_t(rng());
  for (size_t i = 0; i + 11 < large.size(); i += 4096) {
    large[i] = large[i+1] = 0; large[i+2] = 1;
    large[i+9] = large[i+10] = 0; large[i+11] = 3;
  }
  equivalent(large);
  volatile size_t result = 0;
  auto measure = [&](auto operation) {
    std::vector<double> times;
    for (int lap = 0; lap < 5; ++lap) {
      auto start = std::chrono::steady_clock::now();
      for (int i = 0; i < 8; ++i) result = result + operation();
      times.push_back(std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - start).count());
    }
    std::sort(times.begin(), times.end());
    return times[2];
  };
  const double oldFramingMs = measure([&] { return oldFraming(large, 0, true).size(); });
  const double rustFramingMs = measure([&] { return rustFraming(large, 0, true).size(); });
  const double oldUnescapeMs = measure([&] { return oldUnescape(large.data(), large.size()).size(); });
  const double rustUnescapeMs = measure([&] { return unescape(large.data(), large.size()).size(); });
  check(result > 0, "benchmark did not exercise result");
  std::printf("2506 compatibility cases + early-stop passed; median host 16 MiB/lap (ms): framing C++ %.2f Rust %.2f; RBSP C++ %.2f Rust %.2f\n",
                oldFramingMs, rustFramingMs, oldUnescapeMs, rustUnescapeMs);
}
