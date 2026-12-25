#pragma once

#include "FileSource.h"
#include "IAudioDecoder.h"

#include <algorithm>
#include <cstring>
#include <vector>

// Decode to float: the default rounds (and clips) every sample to 16 bits first.
#define DR_MP3_FLOAT_OUTPUT
#define DR_MP3_IMPLEMENTATION
#include "dr_mp3.h"

namespace audio_engine {
namespace decoders {

/**
 * Where a time lies in an MP3 of which only parts are there yet: the Xing
 * table of contents when the file has one (VBR), else proportional (CBR).
 */
struct Mp3ByteMap {
    uint64_t start = 0;       // first audio byte
    uint64_t bytes = 0;       // audio bytes from there
    bool hasToc = false;
    uint8_t toc[100] = {};

    uint64_t byteAt(double fraction) const {
        fraction = std::clamp(fraction, 0.0, 1.0);
        if (hasToc) {
            const double percent = std::min(fraction * 100.0, 99.999);
            const auto i = static_cast<size_t>(percent);
            const double from = toc[i];
            const double to = i + 1 < sizeof(toc) ? toc[i + 1] : 256.0;
            fraction = std::clamp((from + (to - from) * (percent - static_cast<double>(i))) / 256.0, 0.0, 1.0);
        }
        return start + static_cast<uint64_t>(fraction * static_cast<double>(bytes));
    }

    /** Reads the table of contents from the Xing / Info frame that ends at `start`. */
    void readToc(FileSource& source) {
        uint8_t head[3072];
        const uint64_t from = start > sizeof(head) ? start - sizeof(head) : 0;
        const size_t n = source.readAt(from, head, static_cast<size_t>(start - from));
        for (size_t i = n; i-- > 0;) {
            if (i + 8 > n || (std::memcmp(head + i, "Xing", 4) != 0 && std::memcmp(head + i, "Info", 4) != 0)) continue;
            const uint8_t flags = head[i + 7];
            const size_t at = i + 8 + ((flags & 1) ? 4 : 0) + ((flags & 2) ? 4 : 0);
            if (!(flags & 4) || at + sizeof(toc) > n) return;
            std::memcpy(toc, head + at, sizeof(toc));
            // Only a table that rises is usable.
            hasToc = std::is_sorted(toc, toc + sizeof(toc)) && toc[sizeof(toc) - 1] > 0;
            return;
        }
    }
};

/**
 * MP3 decoder (dr_mp3) with an exact frame count and a seek table.
 *
 * dr_mp3 seeks by decoding from the start of the file unless a seek table is
 * bound. For a long audiobook that turns every seek (and every resume from a
 * bookmark) into seconds of work, so open() walks the frame headers once,
 * counts the PCM frames and records a seek point roughly every second.
 *
 * A file that is still being downloaded (a podcast episode) cannot be walked.
 * Its length then comes from the Xing header or the bit rate, and a seek jumps
 * to the byte that belongs to the time (exact for CBR, close for VBR).
 */
class Mp3Decoder : public IAudioDecoder {
public:
    ~Mp3Decoder() override { closeDecoder(); }

    bool openFd(int fd) override {
        closeDecoder();
        if (!m_source.open(fd)) return false;
        m_partial = m_source.isPartial();
        // Without onTell dr_mp3 does not look for tags at the end of the file,
        // which would make a download jump there and back before the first sound.
        m_initialized = drmp3_init(&m_mp3, &FileSource::onRead, onSeek, m_partial ? nullptr : onTell, nullptr,
                                   &m_source, nullptr) == DRMP3_TRUE;
        if (!m_initialized || m_mp3.channels == 0 || m_mp3.sampleRate == 0) {
            closeDecoder();
            return false;
        }
        if (!(m_partial ? estimateLength() : buildSeekTable())) {
            closeDecoder();
            return false;
        }
        return true;
    }

    size_t readFrames(core::AudioBuffer& buffer, size_t framesToRead) override {
        if (!m_initialized) return 0;
        const size_t channels = m_mp3.channels;
        if (buffer.getNumChannels() < channels) return 0;
        framesToRead = std::min(framesToRead, buffer.getNumFrames());
        if (m_scratch.size() < framesToRead * channels) m_scratch.resize(framesToRead * channels);
        const size_t decoded = static_cast<size_t>(
            drmp3_read_pcm_frames_f32(&m_mp3, framesToRead, m_scratch.data()));
        for (size_t ch = 0; ch < channels; ++ch) {
            double* dst = buffer.getWritePointer(ch);
            for (size_t i = 0; i < decoded; ++i) dst[i] = m_scratch[i * channels + ch];
        }
        return decoded;
    }

    // dr_mp3 counts frames from the start of the stream including the encoder
    // delay it skips on playback; our frame numbers start after that delay.
    bool seekToFrame(uint64_t frame) override {
        if (!m_initialized) return false;
        const uint64_t raw = frame == 0 ? 0 : frame + m_mp3.delayInPCMFrames;
        if (m_partial && raw > 0) return seekPartial(raw);
        return drmp3_seek_to_pcm_frame(&m_mp3, raw) == DRMP3_TRUE;
    }

    uint32_t getSampleRate() const override { return m_initialized ? m_mp3.sampleRate : 0; }
    size_t getNumChannels() const override { return m_initialized ? m_mp3.channels : 0; }
    uint32_t getBitsPerSample() const override { return 0; }
    uint64_t getTotalFrames() const override { return m_initialized ? m_totalFrames : 0; }
    uint64_t getCurrentFrame() const override {
        if (!m_initialized) return 0;
        const uint64_t delay = m_mp3.delayInPCMFrames;
        return m_mp3.currentPCMFrame > delay ? m_mp3.currentPCMFrame - delay : 0;
    }
    Codec getCodec() const override { return Codec::Mp3; }
    FileSource* fileSource() override { return &m_source; }

    size_t getSeekPointCount() const { return m_seekPoints.size(); }

private:
    FileSource m_source;
    drmp3 m_mp3{};
    bool m_initialized = false;
    bool m_partial = false;       // opened while downloading: estimated length, seeks by byte
    Mp3ByteMap m_map;
    drmp3_seek_point m_jump{};
    uint64_t m_totalFrames = 0;
    std::vector<float> m_scratch;
    std::vector<drmp3_seek_point> m_seekPoints;

    void closeDecoder() {
        if (m_initialized) drmp3_uninit(&m_mp3);
        m_initialized = false;
        m_totalFrames = 0;
        m_seekPoints.clear();
        m_partial = false;
        m_map = Mp3ByteMap{};
        m_source.close();
    }

    /** Length and byte map of a partly downloaded file, from its first frames only. */
    bool estimateLength() {
        m_map.start = m_mp3.streamStartOffset;
        if (m_source.size() <= m_map.start) return false;
        m_map.bytes = m_source.size() - m_map.start;
        if (m_mp3.isVBR || m_mp3.isCBR) m_map.readToc(m_source);
        if (m_mp3.totalPCMFrameCount != DRMP3_UINT64_MAX) m_totalFrames = drmp3_get_pcm_frame_count(&m_mp3);
        if (m_totalFrames == 0) {
            drmp3dec_frame_info info{};
            if (!drmp3_seek_to_start_of_stream(&m_mp3) || drmp3_decode_next_frame_ex(&m_mp3, nullptr, &info, nullptr) == 0 ||
                info.bitrate_kbps <= 0) {
                return false;
            }
            const double seconds = static_cast<double>(m_map.bytes) * 8.0 / (info.bitrate_kbps * 1000.0);
            m_totalFrames = static_cast<uint64_t>(seconds * m_mp3.sampleRate);
        }
        return m_totalFrames > 0 && drmp3_seek_to_start_of_stream(&m_mp3);
    }

    /**
     * Jumps to the byte where `raw` should be. Two frames there refill the bit
     * reservoir and prime the filter bank; the second one's samples are
     * dropped too, or every seek would start with a click.
     */
    bool seekPartial(uint64_t raw) {
        const uint32_t frameSamples = m_mp3.sampleRate >= 32000 ? 1152 : 576;
        if (raw < 4 * frameSamples) {   // at the start: decode up to it
            drmp3_bind_seek_table(&m_mp3, 0, nullptr);
            return drmp3_seek_to_pcm_frame(&m_mp3, raw) == DRMP3_TRUE;
        }
        const double total = static_cast<double>(m_totalFrames + m_mp3.delayInPCMFrames);
        m_jump = drmp3_seek_point{};
        m_jump.seekPosInBytes = m_map.byteAt((static_cast<double>(raw) - 2.5 * frameSamples) / total);
        m_jump.pcmFrameIndex = raw;
        m_jump.mp3FramesToDiscard = DRMP3_SEEK_LEADING_MP3_FRAMES;
        m_jump.pcmFramesToDiscard = static_cast<drmp3_uint16>(frameSamples);
        drmp3_bind_seek_table(&m_mp3, 1, &m_jump);
        return drmp3_seek_to_pcm_frame(&m_mp3, raw) == DRMP3_TRUE;
    }

    // Mirrors drmp3_calculate_seek_points(), but in a single pass that also
    // yields the frame count. A seek point for target frame start S(i) starts
    // decoding DRMP3_SEEK_LEADING_MP3_FRAMES frames earlier to refill the bit
    // reservoir, then lets dr_mp3 discard samples up to the target.
    bool buildSeekTable() {
        constexpr int kLeading = DRMP3_SEEK_LEADING_MP3_FRAMES;
        static_assert(kLeading == 2, "seek point layout assumes two leading frames");
        if (!drmp3_seek_to_start_of_stream(&m_mp3)) return false;

        struct FrameInfo { uint64_t bytePos; uint64_t pcmStart; };
        FrameInfo recent[kLeading + 1] = {};
        uint64_t frameIndex = 0;
        uint64_t running = 0;
        uint64_t nextTarget = 0;
        const uint64_t stride = std::max<uint32_t>(1, m_mp3.sampleRate);  // ~1 s
        m_seekPoints.clear();

        for (;;) {
            const uint64_t bytePos = m_mp3.streamCursor - m_mp3.dataSize;
            const drmp3_uint32 frames = drmp3_decode_next_frame_ex(&m_mp3, nullptr, nullptr, nullptr);
            if (frames == 0) break;
            recent[0] = recent[1];
            recent[1] = recent[2];
            recent[2] = FrameInfo{bytePos, running};
            if (frameIndex >= static_cast<uint64_t>(kLeading) && running >= nextTarget) {
                drmp3_seek_point point{};
                point.seekPosInBytes = recent[0].bytePos;
                point.pcmFrameIndex = recent[2].pcmStart;
                point.mp3FramesToDiscard = kLeading;
                point.pcmFramesToDiscard = static_cast<drmp3_uint16>(recent[2].pcmStart - recent[1].pcmStart);
                m_seekPoints.push_back(point);
                nextTarget = running + stride;
            }
            running += frames;
            ++frameIndex;
        }
        if (running == 0) return false;

        // With a Xing/Info header dr_mp3 trims encoder delay and padding.
        m_totalFrames = m_mp3.totalPCMFrameCount != DRMP3_UINT64_MAX
            ? drmp3_get_pcm_frame_count(&m_mp3)
            : running;
        if (m_totalFrames == 0) m_totalFrames = running;

        if (!drmp3_seek_to_start_of_stream(&m_mp3)) return false;
        if (!m_seekPoints.empty()) {
            drmp3_bind_seek_table(&m_mp3, static_cast<drmp3_uint32>(m_seekPoints.size()), m_seekPoints.data());
        }
        return true;
    }

    static drmp3_bool32 onSeek(void* user, int offset, drmp3_seek_origin origin) {
        return FileSource::onSeekImpl(user, offset, static_cast<int>(origin)) ? DRMP3_TRUE : DRMP3_FALSE;
    }
    static drmp3_bool32 onTell(void* user, drmp3_int64* cursor) {
        int64_t value = 0;
        FileSource::onTellImpl(user, &value);
        *cursor = value;
        return DRMP3_TRUE;
    }
};

} // namespace decoders
} // namespace audio_engine
