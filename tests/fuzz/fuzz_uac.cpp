// libFuzzer target: USB Audio Class descriptors as a DAC reports them.
#include <cstdint>

#include "usb/UacDescriptors.h"

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size) {
    (void)audio_engine::usb::parseUac(data, size);
    return 0;
}
