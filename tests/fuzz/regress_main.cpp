// Runs a fuzz target over saved inputs without libFuzzer (any compiler), so
// tests/native/run.sh replays every file that once crashed or hung.
#include <dirent.h>

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

extern "C" int LLVMFuzzerTestOneInput(const uint8_t* data, size_t size);

int main(int argc, char** argv) {
    int files = 0;
    for (int a = 1; a < argc; ++a) {
        DIR* dir = opendir(argv[a]);
        if (!dir) {
            std::fprintf(stderr, "cannot open %s\n", argv[a]);
            return 1;
        }
        while (dirent* e = readdir(dir)) {
            if (e->d_name[0] == '.') continue;
            const std::string path = std::string(argv[a]) + "/" + e->d_name;
            FILE* f = std::fopen(path.c_str(), "rb");
            if (!f) continue;
            std::vector<uint8_t> bytes;
            uint8_t buf[65536];
            size_t n;
            while ((n = std::fread(buf, 1, sizeof(buf), f)) > 0) bytes.insert(bytes.end(), buf, buf + n);
            std::fclose(f);
            const auto start = std::chrono::steady_clock::now();
            LLVMFuzzerTestOneInput(bytes.data(), bytes.size());
            const double s = std::chrono::duration<double>(std::chrono::steady_clock::now() - start).count();
            if (s > 5.0) {
                std::fprintf(stderr, "%s took %.1f s (a hang that came back?)\n", path.c_str(), s);
                return 1;
            }
            ++files;
        }
        closedir(dir);
    }
    std::printf("  fuzz regressions: %d inputs, no crash, no hang\n", files);
    return 0;
}
