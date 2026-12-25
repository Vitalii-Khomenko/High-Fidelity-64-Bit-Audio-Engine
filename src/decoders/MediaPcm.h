#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>

namespace audio_engine {
namespace decoders {

/** PCM as MediaCodec delivers it (android.media.AudioFormat encodings). */
namespace mediapcm {

constexpr int32_t k16 = 2;
constexpr int32_t kFloat = 4;
constexpr int32_t k24Packed = 21;
constexpr int32_t k32 = 22;

inline size_t bytesPerSample(int32_t encoding) {
    return encoding == kFloat || encoding == k32 ? 4 : encoding == k24Packed ? 3 : 2;
}

/** Converts `samples` samples exactly. */
inline void toDouble(int32_t encoding, const uint8_t* p, size_t samples, double* out) {
    const size_t step = bytesPerSample(encoding);
    for (size_t i = 0; i < samples; ++i, p += step) {
        switch (encoding) {
            case kFloat: {
                float f;
                std::memcpy(&f, p, sizeof(f));
                out[i] = f;
                break;
            }
            case k32: {
                int32_t v;
                std::memcpy(&v, p, sizeof(v));
                out[i] = v / 2147483648.0;
                break;
            }
            case k24Packed: {
                int32_t v = p[0] | (p[1] << 8) | (p[2] << 16);
                if (v & 0x800000) v -= 0x1000000;
                out[i] = v / 8388608.0;
                break;
            }
            default: {
                int16_t v;
                std::memcpy(&v, p, sizeof(v));
                out[i] = v / 32768.0;
                break;
            }
        }
    }
}

} // namespace mediapcm
} // namespace decoders
} // namespace audio_engine
