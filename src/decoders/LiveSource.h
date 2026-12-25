#pragma once

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <vector>

namespace audio_engine {
namespace decoders {

/**
 * Bytes of a live stream (internet radio) between the network and the decoder.
 *
 * The app pushes what the server sends; the decoder reads it. Reading starts
 * once `prebuffer` bytes are there, and again after the stream ran dry: a
 * steady second of silence is better than a stutter on every packet. The
 * network side may reconnect and simply go on pushing; the decoder re-syncs.
 */
class LiveBuffer {
public:
    static constexpr size_t kCapacity = 1u << 20;   // ~a minute at 128 kbit/s

    explicit LiveBuffer(size_t prebuffer)
        : m_prebuffer(std::clamp<size_t>(prebuffer, 1, kCapacity / 2)), m_ring(kCapacity) {}

    /** Adds bytes, waiting up to `timeoutMs` for room. Returns how many were taken. */
    size_t push(const uint8_t* data, size_t bytes, int timeoutMs) {
        std::unique_lock<std::mutex> lock(m_mutex);
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
        size_t done = 0;
        while (done < bytes && !m_finished) {
            if (m_size == kCapacity) {
                if (m_changed.wait_until(lock, deadline) == std::cv_status::timeout && m_size == kCapacity) break;
                continue;
            }
            const size_t at = (m_read + m_size) % kCapacity;
            const size_t n = std::min({bytes - done, kCapacity - m_size, kCapacity - at});
            std::memcpy(m_ring.data() + at, data + done, n);
            m_size += n;
            done += n;
        }
        if (m_size >= m_prebuffer) m_filling = false;
        lock.unlock();
        m_changed.notify_all();
        return done;
    }

    /** No more bytes will come. With `discard`, what is buffered is dropped too (the user stopped). */
    void finish(bool discard) {
        {
            std::lock_guard<std::mutex> lock(m_mutex);
            m_finished = true;
            if (discard) m_size = 0;
        }
        m_changed.notify_all();
    }

    /**
     * Reads 1..`bytes` bytes, waiting while the stream is (re)filling.
     * 0 = the stream is over, or `abort` was raised.
     */
    size_t read(uint8_t* dst, size_t bytes, const std::atomic<bool>* abort) {
        std::unique_lock<std::mutex> lock(m_mutex);
        while (!m_finished && (m_filling || m_size == 0)) {
            if (m_size == 0) m_filling = true;
            if (abort && abort->load(std::memory_order_acquire)) return 0;
            // The abort flag has no notification of its own: look again shortly.
            m_changed.wait_for(lock, std::chrono::milliseconds(20));
        }
        const size_t n = copyLocked(dst, bytes);
        m_read = (m_read + n) % kCapacity;
        m_size -= n;
        lock.unlock();
        m_changed.notify_all();
        return n;
    }

    /** Copies up to `bytes` from the front without taking them. */
    size_t peek(uint8_t* dst, size_t bytes) const {
        std::lock_guard<std::mutex> lock(m_mutex);
        return copyLocked(dst, bytes);
    }

    /** The stream is waiting for data (at the start, or after it ran dry). */
    bool isFilling() const {
        std::lock_guard<std::mutex> lock(m_mutex);
        return m_filling && !m_finished;
    }

    size_t size() const {
        std::lock_guard<std::mutex> lock(m_mutex);
        return m_size;
    }

private:
    size_t copyLocked(uint8_t* dst, size_t bytes) const {
        bytes = std::min(bytes, m_size);
        const size_t first = std::min(bytes, kCapacity - m_read);
        std::memcpy(dst, m_ring.data() + m_read, first);
        std::memcpy(dst + first, m_ring.data(), bytes - first);
        return bytes;
    }

    const size_t m_prebuffer;
    mutable std::mutex m_mutex;
    std::condition_variable m_changed;
    std::vector<uint8_t> m_ring;
    size_t m_read = 0;
    size_t m_size = 0;
    bool m_filling = true;
    bool m_finished = false;
};

/** One ADTS (AAC) frame header. */
struct AdtsHeader {
    static constexpr size_t kMinBytes = 7;

    uint32_t frameBytes = 0;    // header included
    uint32_t headerBytes = 0;
    uint32_t sampleRate = 0;
    uint32_t channels = 0;
    uint8_t audioSpecificConfig[2] = {};   // csd-0 for the decoder

    /** Parses the header at p; false when there is none (or an impossible one). */
    bool parse(const uint8_t* p, size_t bytes) {
        static constexpr uint32_t kRates[] = {96000, 88200, 64000, 48000, 44100, 32000, 24000,
                                              22050, 16000, 12000, 11025, 8000,  7350};
        // 12 sync bits, then the two layer bits, which are always 0.
        if (bytes < kMinBytes || p[0] != 0xFF || (p[1] & 0xF6) != 0xF0) return false;
        const uint32_t profile = p[2] >> 6;   // audio object type - 1
        const uint32_t rateIndex = (p[2] >> 2) & 0x0F;
        const uint32_t channelConfig = ((p[2] & 1u) << 2) | (p[3] >> 6);
        if (rateIndex >= sizeof(kRates) / sizeof(kRates[0]) || channelConfig == 0) return false;
        headerBytes = (p[1] & 1) ? 7 : 9;     // without / with CRC
        frameBytes = ((p[3] & 3u) << 11) | (uint32_t(p[4]) << 3) | (p[5] >> 5);
        if (frameBytes <= headerBytes) return false;
        sampleRate = kRates[rateIndex];
        channels = channelConfig == 7 ? 8 : channelConfig;
        audioSpecificConfig[0] = static_cast<uint8_t>(((profile + 1) << 3) | (rateIndex >> 1));
        audioSpecificConfig[1] = static_cast<uint8_t>((rateIndex << 7) | (channelConfig << 3));
        return true;
    }

    /** Same stream: rate, channels and profile never change between frames. */
    bool matches(const AdtsHeader& o) const {
        return audioSpecificConfig[0] == o.audioSpecificConfig[0] && audioSpecificConfig[1] == o.audioSpecificConfig[1];
    }
};

/**
 * Offset of the first ADTS frame that is followed by `follow` more matching
 * ones, or `bytes` when there is none. A listener joins a live stream in the
 * middle of a frame, and a lone sync pattern also occurs inside audio data.
 */
inline size_t findAdts(const uint8_t* p, size_t bytes, int follow, AdtsHeader& header) {
    for (size_t at = 0; at + AdtsHeader::kMinBytes <= bytes; ++at) {
        AdtsHeader first;
        if (!first.parse(p + at, bytes - at)) continue;
        size_t next = at + first.frameBytes;
        int matched = 0;
        while (matched < follow) {
            AdtsHeader h;
            if (next >= bytes || !h.parse(p + next, bytes - next) || !h.matches(first)) break;
            next += h.frameBytes;
            ++matched;
        }
        if (matched == follow) {
            header = first;
            return at;
        }
    }
    return bytes;
}

} // namespace decoders
} // namespace audio_engine
