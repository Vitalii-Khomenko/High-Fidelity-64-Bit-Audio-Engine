// Internet radio (LiveBuffer, live MP3 / AAC decoders) and partly downloaded
// files (podcast episodes: sparse StreamState, MP3 length and seeks by byte).
// Run through tests/native/run.sh with the directory of the encoded fixtures.
#include <atomic>
#include <chrono>
#include <cstring>
#include <fcntl.h>
#include <random>
#include <thread>

#include "test_util.h"

#include "core/AudioPlayer.h"
#include "decoders/DecoderFactory.h"
#include "decoders/LiveDecoder.h"

using namespace audio_engine;
using namespace test;
using namespace std::chrono_literals;

template <typename Pred>
bool waitFor(Pred pred, std::chrono::milliseconds timeout = 4000ms) {
    const auto deadline = std::chrono::steady_clock::now() + timeout;
    while (!pred()) {
        if (std::chrono::steady_clock::now() > deadline) return false;
        std::this_thread::sleep_for(2ms);
    }
    return true;
}

/** Frequency of a sine from its rising zero crossings. */
double frequency(const std::vector<double>& x, double rate) {
    double first = -1, last = -1;
    int count = 0;
    bool armed = false;   // the encoder's ripple before the first sound does not count
    for (size_t i = 1; i < x.size(); ++i) {
        if (x[i] < -0.05) armed = true;
        if (armed && x[i - 1] < 0 && x[i] >= 0) {
            armed = false;
            const double at = static_cast<double>(i - 1) + x[i - 1] / (x[i - 1] - x[i]);
            if (first < 0) first = at; else ++count;
            last = at;
        }
    }
    return count > 0 ? count * rate / (last - first) : 0.0;
}

std::vector<double> take(decoders::IAudioDecoder& d, size_t frames) {
    std::vector<double> out;
    core::AudioBuffer buf(d.getNumChannels(), 1024, d.getSampleRate());
    while (out.size() < frames) {
        const size_t n = d.readFrames(buf, std::min<size_t>(1024, frames - out.size()));
        if (n == 0) break;
        out.insert(out.end(), buf.getReadPointer(0), buf.getReadPointer(0) + n);
    }
    return out;
}

// ── StreamState ─────────────────────────────────────────────────────────────

void testRanges() {
    decoders::StreamState s;
    CHECK(s.contiguousEnd(0) == 0 && s.contiguousEnd(77) == 77);
    s.addRange(100, 200);
    s.addRange(300, 400);
    CHECK(s.contiguousEnd(0) == 0 && s.contiguousEnd(100) == 200 && s.contiguousEnd(150) == 200);
    CHECK(s.contiguousEnd(200) == 200 && s.contiguousEnd(399) == 400);
    s.addRange(200, 300);   // closes the gap
    CHECK(s.contiguousEnd(120) == 400);
    s.addRange(50, 500);    // swallows it
    CHECK(s.contiguousEnd(50) == 500 && s.contiguousEnd(49) == 49);
    s.available.store(60);  // a prefix joins a range
    CHECK(s.contiguousEnd(0) == 500);
    s.addRange(10, 10);     // nothing
    CHECK(s.contiguousEnd(500) == 500);
    std::puts("  StreamState: ranges merge, gaps stay missing");
}

/** A server that sends only what the reader waits for (HTTP ranges). */
struct SparseDownload {
    Bytes bytes;
    std::string path;
    int fd = -1;
    std::shared_ptr<decoders::StreamState> state = std::make_shared<decoders::StreamState>();
    std::atomic<bool> stop{false};
    std::atomic<size_t> sent{0};
    std::thread worker;

    explicit SparseDownload(Bytes all) : bytes(std::move(all)) {
        char tmpl[] = "/tmp/hifi-sparse-XXXXXX";
        fd = mkstemp(tmpl);
        CHECK(fd >= 0 && ::ftruncate(fd, static_cast<off_t>(bytes.size())) == 0);
        path = tmpl;
        state->total.store(bytes.size());
        send(0, 64 * 1024);
        worker = std::thread([this] {
            while (!stop) {
                const int64_t at = state->wanted.load();
                if (at >= 0 && state->contiguousEnd(static_cast<uint64_t>(at)) == static_cast<uint64_t>(at)) {
                    send(static_cast<size_t>(at), 48 * 1024);
                } else std::this_thread::sleep_for(1ms);
            }
        });
    }
    ~SparseDownload() {
        stop = true;
        worker.join();
        ::close(fd);
        unlink(path.c_str());
    }
    void send(size_t at, size_t n) {
        if (at >= bytes.size()) return;
        n = std::min(n, bytes.size() - at);
        CHECK(::pwrite(fd, bytes.data() + at, n, static_cast<off_t>(at)) == static_cast<ssize_t>(n));
        state->addRange(at, at + n);
        sent += n;
    }
};

/** The fixture sweeps 200 -> 2200 Hz in 60 s, so the pitch tells the time. */
void checkPartialMp3(const std::string& path, double tolerance) {
    SparseDownload dl(readFile(path));
    auto d = decoders::openDecoder(dl.fd, dl.state);
    CHECK(d && d->getSampleRate() == 44100 && d->getNumChannels() == 2);
    CHECK_NEAR(d->getTotalFrames() / 44100.0, 60.0, 0.2);
    CHECK(dl.sent < 200 * 1024);   // opening read the beginning only
    const auto timeOf = [&] { return (frequency(take(*d, 11025), 44100) - 200.0) / 2000.0 * 60.0 - 0.125; };
    CHECK_NEAR(timeOf(), 0.0, 0.2);
    for (const double seconds : {45.0, 10.0, 30.5, 58.0}) {
        CHECK(d->seekToFrame(static_cast<uint64_t>(seconds * 44100)));
        CHECK(d->getCurrentFrame() == static_cast<uint64_t>(seconds * 44100));
        const auto pcm = take(*d, 11025);
        CHECK_NEAR((frequency(pcm, 44100) - 200.0) / 2000.0 * 60.0 - 0.125, seconds, tolerance);
        // At full level from the first samples: no click where the decoder was not primed.
        for (size_t at = 0; at < 2304; at += 576) {
            CHECK_NEAR(*std::max_element(pcm.begin() + at, pcm.begin() + at + 576), 0.3, 0.02);
        }
    }
    CHECK(d->seekToFrame(0));
    CHECK_NEAR(timeOf(), 0.0, 0.2);
    CHECK(dl.sent < dl.bytes.size() * 3 / 4);   // jumps did not fetch what lies between
    // To the end: it ends about where it should, and does not hang.
    CHECK(d->seekToFrame(59 * 44100));
    const size_t rest = take(*d, 10 * 44100).size();
    CHECK(rest > 44100 / 2 && rest < 2 * 44100);
}

void testPartialMp3(const std::string& root) {
    checkPartialMp3(root + "/sweep-cbr.mp3", 0.15);
    checkPartialMp3(root + "/sweep-vbr.mp3", 0.6);
    // A download that fails while a reader waits ends the file instead of hanging.
    const Bytes all = readFile(root + "/sweep-cbr.mp3");
    SparseDownload dl(all);
    auto d = decoders::openDecoder(dl.fd, dl.state);
    CHECK(d);
    dl.stop = true;
    std::this_thread::sleep_for(20ms);
    dl.state->status.store(decoders::StreamState::Failed);
    CHECK(take(*d, 60 * 44100).size() < 30 * 44100);
    std::puts("  partial MP3: length from Xing / bit rate, seeks fetch only their place (CBR and VBR), failure ends it");
}

void testPartialPlayback(const std::string& root) {
    SparseDownload dl(readFile(root + "/sweep-cbr.mp3"));
    core::AudioPlayer p;
    CHECK(p.load(decoders::openDecoder(dl.fd, dl.state), 1.0));
    p.seekToMs(40000.0);   // a resume in the middle, before play
    CHECK(p.play());
    CHECK(waitFor([&] { return p.positionMs() > 40200.0; }, 4000ms));
    p.seekToMs(5000.0);
    CHECK(waitFor([&] { return p.positionMs() > 5100.0 && p.positionMs() < 7000.0; }, 4000ms));
    p.pause();
    CHECK(p.play());
    CHECK(waitFor([&] { return p.positionMs() > 5400.0; }, 4000ms));
    std::puts("  partial MP3 in the player: resume in the middle, seek back, pause");
}

// ── Live streams ────────────────────────────────────────────────────────────

void testLiveBuffer() {
    decoders::LiveBuffer b(1000);
    std::atomic<bool> abort{false};
    Bytes data(600, 7), out(4096);
    CHECK(b.isFilling());
    CHECK(b.push(data.data(), data.size(), 0) == 600);
    CHECK(b.isFilling() && b.size() == 600);
    std::thread later([&] { std::this_thread::sleep_for(50ms); b.push(data.data(), data.size(), 0); });
    CHECK(b.read(out.data(), out.size(), &abort) == 1200);   // waited for the second push
    later.join();
    // Dry again: refills before it goes on, and the abort flag ends the wait.
    std::thread stopper([&] { std::this_thread::sleep_for(50ms); abort = true; });
    CHECK(b.read(out.data(), out.size(), &abort) == 0);
    stopper.join();
    CHECK(b.isFilling());
    // Full: takes what fits.
    Bytes big(decoders::LiveBuffer::kCapacity + 5000, 1);
    CHECK(b.push(big.data(), big.size(), 10) == decoders::LiveBuffer::kCapacity);
    CHECK(!b.isFilling());
    b.finish(false);
    CHECK(b.read(out.data(), 100, nullptr) == 100);
    CHECK(b.push(data.data(), 1, 0) == 0);
    b.finish(true);
    CHECK(b.read(out.data(), 100, nullptr) == 0);
    std::puts("  LiveBuffer: prebuffer, refill after running dry, abort, back-pressure, end");
}

std::shared_ptr<decoders::LiveBuffer> bufferOf(const Bytes& bytes) {
    auto b = std::make_shared<decoders::LiveBuffer>(1);
    CHECK(b->push(bytes.data(), bytes.size(), 0) == bytes.size());
    b->finish(false);
    return b;
}

void testLiveMp3(const std::string& root) {
    const Bytes tone = readFile(root + "/tone-cbr.mp3");
    // Joined in the middle of a frame, and after a reconnect in the middle of another.
    Bytes stream(tone.begin() + 7001, tone.begin() + 30011);
    stream.insert(stream.end(), tone.begin() + 9003, tone.end());
    auto d = decoders::openLiveDecoder(bufferOf(stream));
    CHECK(d && d->getCodec() == decoders::Codec::Mp3);
    CHECK(d->getSampleRate() == 44100 && d->getNumChannels() == 2 && d->getTotalFrames() == 0);
    CHECK(!d->seekToFrame(100));
    const auto pcm = take(*d, 10 * 44100);
    const double expected = static_cast<double>(stream.size()) * 8 / 320000 * 44100;
    CHECK(pcm.size() > expected * 0.8 && pcm.size() < expected * 1.05);
    CHECK_NEAR(frequency({pcm.begin() + 4000, pcm.begin() + 12000}, 44100), 440.0, 1.0);
    for (const double v : pcm) CHECK(std::fabs(v) < 0.5);   // no burst where it was spliced

    // Not MP3 at all: refused, not searched for ever.
    std::mt19937 rng(1);
    Bytes noise(200000);
    for (auto& v : noise) v = static_cast<uint8_t>(rng() & 0x7F);
    CHECK(decoders::openLiveDecoder(bufferOf(noise)) == nullptr);
    CHECK(decoders::openLiveDecoder(bufferOf({})) == nullptr);
    std::puts("  live MP3: joins and re-syncs mid-frame, refuses other data");
}

Bytes adtsFrame(const std::vector<float>& interleaved, uint32_t rateIndex, uint32_t channels) {
    const uint32_t size = 7 + static_cast<uint32_t>(interleaved.size() * 4);
    Bytes f = {0xFF, 0xF1, static_cast<uint8_t>((1u << 6) | (rateIndex << 2) | (channels >> 2)),
               static_cast<uint8_t>(((channels & 3) << 6) | (size >> 11)), static_cast<uint8_t>(size >> 3),
               static_cast<uint8_t>(((size & 7) << 5) | 0x1F), 0xFC};
    const auto* p = reinterpret_cast<const uint8_t*>(interleaved.data());
    f.insert(f.end(), p, p + interleaved.size() * 4);
    return f;
}

/** The fake codec "decodes" packets of floats. */
void testLiveAac() {
    Bytes stream;
    size_t n = 0;
    for (int i = 0; i < 60; ++i) {
        std::vector<float> pcm;
        for (int f = 0; f < 256; ++f, ++n) {
            pcm.push_back(static_cast<float>(0.5 * std::sin(2 * M_PI * 1000.0 * n / 48000)));
            pcm.push_back(0.25f);
        }
        const Bytes frame = adtsFrame(pcm, 3, 2);
        stream.insert(stream.end(), frame.begin(), frame.end());
    }
    decoders::AdtsHeader h;
    CHECK(h.parse(stream.data(), stream.size()) && h.sampleRate == 48000 && h.channels == 2);
    CHECK(h.frameBytes == 7 + 2048 && h.headerBytes == 7);
    CHECK(h.audioSpecificConfig[0] == 0x11 && h.audioSpecificConfig[1] == 0x90);   // AAC-LC, 48 kHz, stereo
    Bytes joined(stream.begin() + 1000, stream.begin() + 40000);          // mid-frame ...
    joined.insert(joined.end(), stream.begin() + 60500, stream.end());    // ... and a reconnect
    auto live = std::make_shared<decoders::LiveBuffer>(1);
    CHECK(live->push(joined.data(), joined.size(), 0) == joined.size());
    auto d = decoders::openLiveDecoder(live);
    CHECK(d && d->getCodec() == decoders::Codec::Aac && d->getSampleRate() == 48000 && d->getNumChannels() == 2);
    core::AudioBuffer buf(2, 1024, 48000);
    for (int i = 0; i < 6; ++i) {
        CHECK(d->readFrames(buf, 1024) == 1024);
        for (size_t f = 0; f < 1024; ++f) CHECK(std::fabs(buf.getReadPointer(1)[f] - 0.25) < 1e-3);
    }
    std::atomic<bool> abort{true};   // stopping never waits for the network
    d->setLiveAbortFlag(&abort);
    const auto start = std::chrono::steady_clock::now();
    while (d->readFrames(buf, 1024) > 0) {}
    CHECK(std::chrono::steady_clock::now() - start < 1s);
    // Impossible headers.
    CHECK(!h.parse(stream.data(), 6));
    Bytes bad = {0xFF, 0xF1, 0x7C, 0x80, 0x00, 0x1F, 0xFC};   // rate index 15
    CHECK(!h.parse(bad.data(), bad.size()));
    bad = {0xFF, 0xF1, 0x4C, 0x80, 0x00, 0x1F, 0xFC};         // frame shorter than its header
    CHECK(!h.parse(bad.data(), bad.size()));
    std::puts("  live AAC: ADTS headers, mid-frame join and re-sync, abort");
}

void testLivePlayback(const std::string& root) {
    const Bytes tone = readFile(root + "/sweep-cbr.mp3");   // 16000 bytes a second
    auto live = std::make_shared<decoders::LiveBuffer>(24000);
    live->push(tone.data(), 30000, 0);
    core::AudioPlayer p;
    CHECK(p.load(decoders::openLiveDecoder(live), 1.0));
    CHECK(p.play());
    CHECK(waitFor([&] { return p.positionMs() > 200.0; }));
    // The network stops: playback runs dry and waits without ending.
    CHECK(waitFor([&] { return live->isFilling(); }, 4000ms));
    std::this_thread::sleep_for(400ms);
    CHECK(p.state() == core::PlayerState::Playing);
    const double dry = p.positionMs();
    live->push(tone.data() + 30000, 60000, 0);   // and comes back
    CHECK(waitFor([&] { return p.positionMs() > dry + 200.0; }, 4000ms));
    // Stopping while it waits for data returns at once.
    CHECK(waitFor([&] { return live->isFilling(); }, 8000ms));
    const auto start = std::chrono::steady_clock::now();
    p.pause();
    CHECK(std::chrono::steady_clock::now() - start < 500ms);
    live->finish(true);
    // The end of the feed is the end of the track.
    auto second = std::make_shared<decoders::LiveBuffer>(1);
    second->push(tone.data(), 24000, 0);
    CHECK(p.load(decoders::openLiveDecoder(second), 1.0));
    CHECK(p.play());
    second->finish(false);
    CHECK(waitFor([&] { return p.state() == core::PlayerState::Ended; }, 5000ms));
    std::puts("  live stream in the player: runs dry and goes on, stops at once, ends with the feed");
}

int main(int argc, char** argv) {
    std::setvbuf(stdout, nullptr, _IONBF, 0);
    testRanges();
    testLiveBuffer();
    testLiveAac();
    if (argc > 1) {
        const std::string root = argv[1];
        testPartialMp3(root);
        testLiveMp3(root);
        testPartialPlayback(root);
        testLivePlayback(root);
    }
    std::puts("Stream tests passed.");
    return 0;
}
