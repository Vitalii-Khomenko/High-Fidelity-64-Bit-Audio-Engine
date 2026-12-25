// libFuzzer target: everything that reads an audio file the user (or a DLNA
// server) hands over. Sniffing, every decoder through openDecoder(), CUE
// ranges, reading, seeking (middle, last frame, past the end, back to 0),
// tags with pictures, ReplayGain and the duration probe.
#include <sys/mman.h>
#include <unistd.h>

#include <cstdint>

#include "decoders/DecoderFactory.h"
#include "decoders/DurationProbe.h"
#include "decoders/LiveDecoder.h"
#include "decoders/RangeDecoder.h"
#include "decoders/ReplayGainScanner.h"
#include "tags/TagReader.h"

namespace dec = audio_engine::decoders;

namespace {

void exercise(dec::IAudioDecoder* d) {
    if (d && d->getNumChannels() > 0 && d->getNumChannels() <= 8 && d->getSampleRate() > 0) {
        audio_engine::core::AudioBuffer buf(d->getNumChannels(), 4096, d->getSampleRate());
        for (int i = 0; i < 64 && d->readFrames(buf, 4096) > 0; ++i) {}
        const uint64_t total = d->getTotalFrames();
        for (uint64_t target : {total ? total / 2 : 1000, total ? total - 1 : 0, total + 100000, uint64_t{0}}) {
            d->seekToFrame(target);
            d->readFrames(buf, 4096);
        }
    }
}

} // namespace

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size) {
    const int fd = memfd_create("fuzz", MFD_CLOEXEC);
    if (fd < 0) return 0;
    if (size && write(fd, data, size) != static_cast<ssize_t>(size)) {
        close(fd);
        return 0;
    }
    (void)audio_engine::tags::readTags(fd, true);
    (void)dec::readReplayGain(fd);
    (void)dec::DurationProbe(fd).durationMs();
    // Odd sizes start a CUE range 10 ms in; sizes with bit 1 end it at 50 ms.
    const int64_t startUs = (size & 1) ? 10000 : 0;
    const int64_t endUs = (size & 2) ? 50000 : 0;
    auto d = dec::RangeDecoder::wrap(dec::openDecoder(fd, nullptr), startUs, endUs);
    exercise(d.get());
    // The same bytes as a podcast episode that is still being downloaded
    // (estimated length, seeks by byte) and as a radio stream.
    if (size > 0) {
        auto state = std::make_shared<dec::StreamState>();
        state->total.store(size);
        state->addRange(0, size);
        exercise(dec::openDecoder(fd, state).get());
        auto live = std::make_shared<dec::LiveBuffer>(1);
        live->push(data, size, 0);
        live->finish(false);
        exercise(dec::openLiveDecoder(live).get());
    }
    close(fd);
    return 0;
}
