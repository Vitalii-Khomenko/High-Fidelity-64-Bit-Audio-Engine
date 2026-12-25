#pragma once

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <map>
#include <memory>
#include <mutex>
#include <sys/stat.h>
#include <thread>
#include <unistd.h>

namespace audio_engine {
namespace decoders {

/**
 * A file that is still being downloaded. The app reports progress; readers
 * wait for bytes that are not there yet.
 *
 * DLNA tracks grow from the start (`available`). Podcast episodes are sparse:
 * the downloader fetches where the reader waits (`wanted`, an HTTP range), so
 * a seek or a resume in the middle does not need everything before it.
 */
struct StreamState {
    enum Status : int { Downloading = 0, Complete = 1, Failed = 2 };
    std::atomic<uint64_t> available{0};   // [0, available) is there
    std::atomic<uint64_t> total{0};       // final size (Content-Length)
    std::atomic<int> status{Downloading};
    std::atomic<int> stallSeconds{20};    // a reader gives up after this long without new data
    std::atomic<int64_t> wanted{-1};      // first missing byte a reader is waiting for, -1 when none waits

    /** Marks [from, to) as downloaded. */
    void addRange(uint64_t from, uint64_t to) {
        if (to <= from) return;
        std::lock_guard<std::mutex> lock(m_mutex);
        auto it = m_ranges.upper_bound(from);
        if (it != m_ranges.begin() && std::prev(it)->second >= from) {
            --it;
            from = it->first;
        }
        while (it != m_ranges.end() && it->first <= to) {
            to = std::max(to, it->second);
            it = m_ranges.erase(it);
        }
        m_ranges[from] = to;
    }

    /** End of the downloaded bytes that start at `at` (`at` itself when that byte is missing). */
    uint64_t contiguousEnd(uint64_t at) const {
        uint64_t end = std::max(at, available.load(std::memory_order_acquire));
        std::lock_guard<std::mutex> lock(m_mutex);
        auto it = m_ranges.upper_bound(end);
        if (it != m_ranges.begin()) end = std::max(end, std::prev(it)->second);
        return end;
    }

private:
    mutable std::mutex m_mutex;
    std::map<uint64_t, uint64_t> m_ranges;   // disjoint, merged: start -> end
};

/**
 * Seekable byte source over a private dup() of a file descriptor.
 *
 * It keeps its own cursor and reads with pread(), so decoders never disturb
 * (or get disturbed by) other users of the same open file description.
 *
 * Attached to a StreamState, the size is the final size and a read past the
 * downloaded part waits for it. The wait ends early when the download fails,
 * stalls for StreamState::stallSeconds, or the abort flag (set by the player while it
 * stops its decode thread) is raised; a read cut short that way is recorded
 * so the player can re-sync the decoder with a seek.
 */
class FileSource {
public:
    FileSource() = default;
    ~FileSource() { close(); }
    FileSource(const FileSource&) = delete;
    FileSource& operator=(const FileSource&) = delete;

    /** Before open(): read through a download in progress. */
    void attachStream(std::shared_ptr<StreamState> stream) { m_stream = std::move(stream); }
    void setAbortFlag(const std::atomic<bool>* flag) { m_abort = flag; }
    /** True once after a read was cut short by the abort flag. */
    bool consumeInterrupted() { return m_interrupted.exchange(false); }

    bool open(int fd) {
        close();
        if (fd < 0) return false;
        m_fd = ::dup(fd);
        if (m_fd < 0) return false;
        struct stat st {};
        m_size = (::fstat(m_fd, &st) == 0 && st.st_size > 0) ? static_cast<uint64_t>(st.st_size) : 0;
        if (m_stream && m_stream->total.load() > 0) m_size = m_stream->total.load();
        m_offset = 0;
        return true;
    }

    void close() {
        if (m_fd >= 0) ::close(m_fd);
        m_fd = -1;
        m_offset = 0;
        m_size = 0;
    }

    bool isOpen() const { return m_fd >= 0; }
    /** Parts of the file may still be missing: opening must not read all of it. */
    bool isPartial() const { return m_stream && m_stream->status.load() != StreamState::Complete; }
    uint64_t size() const { return m_size; }
    uint64_t tell() const { return m_offset; }

    size_t read(void* dst, size_t bytes) {
        const size_t n = readAt(m_offset, dst, bytes);
        m_offset += n;
        return n;
    }

    /** Reads at `offset` without touching the cursor (the media extractor reads from its own threads). */
    size_t readAt(uint64_t offset, void* dst, size_t bytes) {
        if (m_stream) {
            if (!waitFor(offset, offset + bytes)) {
                // Only what is there (a failed or stalled download ends the stream here).
                bytes = static_cast<size_t>(std::min<uint64_t>(bytes, m_stream->contiguousEnd(offset) - offset));
            }
        }
        auto* out = static_cast<uint8_t*>(dst);
        size_t total = 0;
        while (total < bytes) {
            const ssize_t n = ::pread(m_fd, out + total, bytes - total, static_cast<off_t>(offset + total));
            if (n <= 0) break;
            total += static_cast<size_t>(n);
        }
        return total;
    }

    /** origin: 0 = set, 1 = current, 2 = end (dr_libs ordering). */
    bool seek(int64_t offset, int origin) {
        int64_t base = 0;
        if (origin == 1) base = static_cast<int64_t>(m_offset);
        else if (origin == 2) base = static_cast<int64_t>(m_size);
        const int64_t target = base + offset;
        if (target < 0) return false;
        // Nothing lies past the end of a file of known size. Refusing it also
        // stops dr_wav from skipping a corrupt 2^64-byte chunk in 2 GiB steps
        // (billions of calls: a hang when such a file is opened).
        if (m_size > 0 && static_cast<uint64_t>(target) > m_size) return false;
        m_offset = static_cast<uint64_t>(target);
        return true;
    }

    // dr_libs compatible callbacks (pUserData is the FileSource).
    static size_t onRead(void* user, void* dst, size_t bytes) {
        return static_cast<FileSource*>(user)->read(dst, bytes);
    }
    static int onSeekImpl(void* user, int offset, int origin) {
        return static_cast<FileSource*>(user)->seek(offset, origin) ? 1 : 0;
    }
    static int onTellImpl(void* user, int64_t* cursor) {
        *cursor = static_cast<int64_t>(static_cast<FileSource*>(user)->tell());
        return 1;
    }

private:
    /** Waits until [from, end) is downloaded. False when it never will be (or not now). */
    bool waitFor(uint64_t from, uint64_t end) {
        end = std::min(end, m_size);
        if (from >= end) return true;
        uint64_t last = 0;
        auto progressAt = std::chrono::steady_clock::now();
        bool result = false;
        for (;;) {
            // Status before the data: "complete" is reported after the last bytes.
            const int status = m_stream->status.load(std::memory_order_acquire);
            const uint64_t have = m_stream->contiguousEnd(from);
            if (have >= end || status == StreamState::Complete) { result = true; break; }
            if (status == StreamState::Failed) break;
            if (m_abort && m_abort->load(std::memory_order_acquire)) {
                m_interrupted.store(true);
                break;
            }
            m_stream->wanted.store(static_cast<int64_t>(have), std::memory_order_release);
            const auto now = std::chrono::steady_clock::now();
            if (have != last) {
                last = have;
                progressAt = now;
            } else if (now - progressAt > std::chrono::seconds(m_stream->stallSeconds.load())) {
                break;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
        }
        m_stream->wanted.store(-1, std::memory_order_release);
        return result;
    }

    int m_fd = -1;
    uint64_t m_offset = 0;
    uint64_t m_size = 0;
    std::shared_ptr<StreamState> m_stream;
    const std::atomic<bool>* m_abort = nullptr;
    std::atomic<bool> m_interrupted{false};
};

} // namespace decoders
} // namespace audio_engine
