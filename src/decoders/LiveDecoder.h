#pragma once

#include <algorithm>
#include <memory>
#include <vector>

#include "IAudioDecoder.h"
#include "LiveSource.h"
#include "MediaPcm.h"
#include "Mp3Decoder.h"
#if HIFI_MEDIACODEC
#include "MediaCodecDecoder.h"
#endif

namespace audio_engine {
namespace decoders {

/**
 * Common part of the live decoders: a window of compressed bytes that is
 * refilled from the LiveBuffer, and one decoded frame handed out in pieces.
 * No length, no seeking.
 */
class LiveDecoder : public IAudioDecoder {
public:
    explicit LiveDecoder(std::shared_ptr<LiveBuffer> buffer) : m_buffer(std::move(buffer)) {}

    /** Decodes the first block; false when the stream is not what this decoder reads. */
    virtual bool openLive() = 0;

    bool openFd(int) override { return false; }

    size_t readFrames(core::AudioBuffer& buffer, size_t framesToRead) override {
        if (m_channels == 0 || buffer.getNumChannels() < m_channels) return 0;
        framesToRead = std::min(framesToRead, buffer.getNumFrames());
        size_t done = 0;
        while (done < framesToRead) {
            if (m_pcmPos >= m_pcmFrames) {
                // What is decoded goes out before waiting for the network again.
                if (done > 0 && m_buffer->isFilling()) break;
                m_pcmPos = m_pcmFrames = 0;
                if (!decodeBlock()) break;
            }
            const size_t n = std::min(framesToRead - done, m_pcmFrames - m_pcmPos);
            for (size_t ch = 0; ch < m_channels; ++ch) {
                double* dst = buffer.getWritePointer(ch) + done;
                const double* src = m_pcm.data() + m_pcmPos * m_channels + ch;
                for (size_t i = 0; i < n; ++i) dst[i] = src[i * m_channels];
            }
            m_pcmPos += n;
            m_position += n;
            done += n;
        }
        return done;
    }

    bool seekToFrame(uint64_t) override { return false; }
    uint32_t getSampleRate() const override { return m_rate; }
    size_t getNumChannels() const override { return m_channels; }
    uint32_t getBitsPerSample() const override { return 0; }
    uint64_t getTotalFrames() const override { return 0; }
    uint64_t getCurrentFrame() const override { return m_position; }
    void setLiveAbortFlag(const std::atomic<bool>* flag) override { m_abort = flag; }

protected:
    /** Fills m_pcm / m_pcmFrames with the next block. False = end, abort, or the format changed. */
    virtual bool decodeBlock() = 0;

    /** Waits until at least `bytes` are in the window; false when the stream ends first. */
    bool need(size_t bytes) {
        while (m_window.size() - m_windowPos < bytes) {
            if (m_windowPos > 0) {
                m_window.erase(m_window.begin(), m_window.begin() + static_cast<std::ptrdiff_t>(m_windowPos));
                m_windowPos = 0;
            }
            const size_t old = m_window.size();
            m_window.resize(old + std::max<size_t>(bytes - old, 4096));
            const size_t n = m_buffer->read(m_window.data() + old, m_window.size() - old, m_abort);
            m_window.resize(old + n);
            if (n == 0) return false;
        }
        return true;
    }
    const uint8_t* window() const { return m_window.data() + m_windowPos; }
    size_t windowBytes() const { return m_window.size() - m_windowPos; }
    void consume(size_t bytes) { m_windowPos += std::min(bytes, windowBytes()); }

    uint32_t m_rate = 0;
    size_t m_channels = 0;
    std::vector<double> m_pcm;    // interleaved
    size_t m_pcmFrames = 0;

private:
    std::shared_ptr<LiveBuffer> m_buffer;
    const std::atomic<bool>* m_abort = nullptr;
    std::vector<uint8_t> m_window;
    size_t m_windowPos = 0;
    size_t m_pcmPos = 0;
    uint64_t m_position = 0;
};

/** MP3 radio: dr_mp3's frame decoder directly, which re-syncs after a reconnect. */
class LiveMp3Decoder : public LiveDecoder {
public:
    // The frame search looks at a frame and the header after it. Two of the
    // largest frames always hold that; more are wanted for the first sync.
    static constexpr size_t kFrameWindow = 4096;
    static constexpr size_t kSyncWindow = 16384;
    static constexpr size_t kMaxGarbage = 1u << 18;   // not MP3 after 256 KiB without a frame

    explicit LiveMp3Decoder(std::shared_ptr<LiveBuffer> buffer) : LiveDecoder(std::move(buffer)) {
        drmp3dec_init(&m_decoder);
    }

    bool openLive() override { return decodeBlock(); }
    Codec getCodec() const override { return Codec::Mp3; }

protected:
    bool decodeBlock() override {
        size_t skipped = 0;
        while (skipped < kMaxGarbage) {
            // At the end of the stream the last frames are decoded from what is left.
            if (!need(m_synced ? kFrameWindow : kSyncWindow) && windowBytes() < DRMP3_HDR_SIZE) return false;
            drmp3dec_frame_info info{};
            const int samples = drmp3dec_decode_frame(&m_decoder, window(), static_cast<int>(windowBytes()), m_samples, &info);
            if (info.frame_bytes <= 0) return false;
            consume(static_cast<size_t>(info.frame_bytes));
            if (samples <= 0) {   // skipped bytes, or a frame whose bit reservoir was lost
                skipped += static_cast<size_t>(info.frame_bytes);
                m_synced = false;
                continue;
            }
            if (info.channels <= 0 || info.sample_rate <= 0) return false;
            const auto channels = static_cast<size_t>(info.channels);
            if (m_channels == 0) {
                m_channels = channels;
                m_rate = static_cast<uint32_t>(info.sample_rate);
            } else if (m_rate != static_cast<uint32_t>(info.sample_rate)) {
                return false;   // the app opens the stream again
            }
            m_synced = true;
            m_pcmFrames = static_cast<size_t>(samples);
            m_pcm.resize(m_pcmFrames * m_channels);
            // Joint-stereo stations drop to mono frames (and back) between programmes.
            for (size_t i = 0; i < m_pcmFrames; ++i) {
                const double left = m_samples[i * channels];
                const double right = m_samples[i * channels + channels - 1];
                if (m_channels == 1) {
                    m_pcm[i] = channels == 1 ? left : 0.5 * (left + right);
                } else {
                    m_pcm[i * 2] = left;
                    m_pcm[i * 2 + 1] = right;
                }
            }
            return true;
        }
        return false;
    }

private:
    drmp3dec m_decoder;
    drmp3d_sample_t m_samples[DRMP3_MAX_SAMPLES_PER_FRAME] = {};
    bool m_synced = false;
};

#if HIFI_MEDIACODEC
/** AAC / HE-AAC radio (ADTS frames) through the phone's decoder. */
class LiveAacDecoder : public LiveDecoder {
public:
    static constexpr size_t kSyncWindow = 16384;
    static constexpr size_t kMaxGarbage = 1u << 18;

    explicit LiveAacDecoder(std::shared_ptr<LiveBuffer> buffer) : LiveDecoder(std::move(buffer)) {}
    ~LiveAacDecoder() override {
        if (m_codec) {
            if (m_started) AMediaCodec_stop(m_codec);
            AMediaCodec_delete(m_codec);
        }
    }

    bool openLive() override {
        if (!sync()) return false;
        AMediaFormat* format = AMediaFormat_new();
        AMediaFormat_setString(format, "mime", "audio/mp4a-latm");
        AMediaFormat_setInt32(format, "sample-rate", static_cast<int32_t>(m_header.sampleRate));
        AMediaFormat_setInt32(format, "channel-count", static_cast<int32_t>(m_header.channels));
        AMediaFormat_setInt32(format, "pcm-encoding", mediapcm::kFloat);
        AMediaFormat_setBuffer(format, "csd-0", m_header.audioSpecificConfig, sizeof(m_header.audioSpecificConfig));
        m_codec = AMediaCodec_createDecoderByType("audio/mp4a-latm");
        m_started = m_codec && AMediaCodec_configure(m_codec, format, nullptr, nullptr, 0) == AMEDIA_OK &&
                    AMediaCodec_start(m_codec) == AMEDIA_OK;
        AMediaFormat_delete(format);
        m_outRate = m_header.sampleRate;
        m_outChannels = m_header.channels;
        return m_started && decodeBlock();
    }

    Codec getCodec() const override { return Codec::Aac; }

protected:
    bool decodeBlock() override {
        for (int idle = 0; idle < MediaCodecDecoder::kMaxIdleSteps;) {
            bool progress = false;
            if (m_input < 0) m_input = AMediaCodec_dequeueInputBuffer(m_codec, 0);
            if (m_input >= 0) {
                // Interrupted while waiting for the network: the input buffer stays ours.
                if (!queueFrame(static_cast<size_t>(m_input))) return false;
                m_input = -1;
                progress = true;
            }
            AMediaCodecBufferInfo info{};
            const ssize_t out = AMediaCodec_dequeueOutputBuffer(m_codec, &info, progress ? 0 : MediaCodecDecoder::kStepTimeoutUs);
            if (out >= 0) {
                size_t size = 0;
                uint8_t* buf = AMediaCodec_getOutputBuffer(m_codec, static_cast<size_t>(out), &size);
                bool ok = true;
                if (buf && info.size > 0 && static_cast<size_t>(info.offset) + static_cast<size_t>(info.size) <= size) {
                    ok = convert(buf + info.offset, static_cast<size_t>(info.size));
                }
                AMediaCodec_releaseOutputBuffer(m_codec, static_cast<size_t>(out), false);
                if (!ok) return false;
                if (m_pcmFrames > 0) return true;
                progress = true;
            } else if (out == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                readOutputFormat();
                progress = true;
            }
            idle = progress ? 0 : idle + 1;
        }
        return false;
    }

private:
    /** Skips to a run of frames. */
    bool sync() {
        for (size_t skipped = 0; skipped < kMaxGarbage;) {
            const bool more = need(kSyncWindow);
            const size_t at = findAdts(window(), windowBytes(), 2, m_header);
            if (at < windowBytes()) {
                consume(at);
                return true;
            }
            if (!more) return false;
            // Keep the tail: a run may begin in it.
            const size_t drop = kSyncWindow / 2;
            consume(drop);
            skipped += drop;
        }
        return false;
    }

    bool queueFrame(size_t index) {
        AdtsHeader h;
        for (;;) {
            if (!need(AdtsHeader::kMinBytes)) return false;
            if (h.parse(window(), windowBytes()) && h.matches(m_header)) {
                // Only a frame that is followed by the next header is whole: a
                // reconnect glues the start of one frame to the middle of another.
                AdtsHeader next;
                if (!need(h.frameBytes + AdtsHeader::kMinBytes)) return false;
                if (next.parse(window() + h.frameBytes, windowBytes() - h.frameBytes) && next.matches(m_header)) break;
            }
            // Out of step (a reconnect in the middle of a frame): find the next run.
            const AdtsHeader before = m_header;
            if (!sync()) return false;
            if (!m_header.matches(before)) return false;   // another format: the app opens the stream again
        }
        size_t capacity = 0;
        uint8_t* buf = AMediaCodec_getInputBuffer(m_codec, index, &capacity);
        const size_t payload = h.frameBytes - h.headerBytes;
        const bool fits = buf && payload <= capacity;
        if (fits) std::memcpy(buf, window() + h.headerBytes, payload);
        consume(h.frameBytes);
        const uint64_t timeUs = m_frames * 1024u * 1000000u / m_header.sampleRate;
        ++m_frames;
        return AMediaCodec_queueInputBuffer(m_codec, index, 0, fits ? payload : 0, timeUs, 0) == AMEDIA_OK;
    }

    void readOutputFormat() {
        AMediaFormat* format = AMediaCodec_getOutputFormat(m_codec);
        if (!format) return;
        int32_t value = 0;
        if (AMediaFormat_getInt32(format, "sample-rate", &value) && value > 0) m_outRate = static_cast<uint32_t>(value);
        if (AMediaFormat_getInt32(format, "channel-count", &value) && value > 0) m_outChannels = static_cast<size_t>(value);
        m_encoding = AMediaFormat_getInt32(format, "pcm-encoding", &value) ? value : mediapcm::k16;
        AMediaFormat_delete(format);
    }

    bool convert(const uint8_t* data, size_t bytes) {
        if (m_channels == 0) {
            // The decoder knows better than the header: HE-AAC doubles the rate,
            // parametric stereo makes stereo of mono.
            if (m_outChannels == 0 || m_outChannels > 8) return false;
            m_channels = m_outChannels;
            m_rate = m_outRate;
        } else if (m_channels != m_outChannels || m_rate != m_outRate) {
            return false;
        }
        const size_t frames = bytes / (mediapcm::bytesPerSample(m_encoding) * m_channels);
        m_pcm.resize(frames * m_channels);
        mediapcm::toDouble(m_encoding, data, frames * m_channels, m_pcm.data());
        m_pcmFrames = frames;
        return true;
    }

    AMediaCodec* m_codec = nullptr;
    bool m_started = false;
    ssize_t m_input = -1;       // input buffer taken from the codec, not queued yet
    AdtsHeader m_header;
    uint64_t m_frames = 0;
    uint32_t m_outRate = 0;
    size_t m_outChannels = 0;
    int32_t m_encoding = mediapcm::k16;
};
#endif

/**
 * Opens a live stream whose buffer has filled once. What it carries is read
 * from the bytes: servers do not always label AAC and MP3 correctly.
 */
inline std::unique_ptr<LiveDecoder> openLiveDecoder(std::shared_ptr<LiveBuffer> buffer) {
    if (!buffer) return nullptr;
    std::vector<uint8_t> head(16384);
    head.resize(buffer->peek(head.data(), head.size()));
    AdtsHeader header;
    const bool aac = findAdts(head.data(), head.size(), 3, header) < head.size();
    std::unique_ptr<LiveDecoder> decoder;
#if HIFI_MEDIACODEC
    if (aac) decoder = std::make_unique<LiveAacDecoder>(buffer);
#endif
    if (!aac) decoder = std::make_unique<LiveMp3Decoder>(buffer);
    return decoder && decoder->openLive() ? std::move(decoder) : nullptr;
}

} // namespace decoders
} // namespace audio_engine
