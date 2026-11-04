#pragma once
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <vector>

// Single producer / single consumer. The audio callback never allocates or waits.
class PcmRing {
    std::vector<int16_t> data;
    size_t mask;
    std::atomic<size_t> written{0}, consumed{0};
public:
    explicit PcmRing(size_t capacity) {
        size_t power = 1;
        while (power < capacity) power <<= 1;
        data.resize(power); mask = power - 1;
    }
    size_t available() const { return written.load(std::memory_order_acquire) - consumed.load(std::memory_order_acquire); }
    size_t push(const int16_t *source, size_t count) {
        auto w = written.load(std::memory_order_relaxed);
        auto r = consumed.load(std::memory_order_acquire);
        size_t n = std::min(count, data.size() - (w-r));
        for (size_t i=0; i<n; ++i) data[(w+i)&mask] = source[i];
        written.store(w+n, std::memory_order_release);
        return n;
    }
    template<class T> void read(T *target, size_t count, float scale) {
        auto r = consumed.load(std::memory_order_relaxed);
        auto w = written.load(std::memory_order_acquire);
        size_t n = std::min(count, w-r);
        for (size_t i=0; i<n; ++i) target[i] = static_cast<T>(data[(r+i)&mask] * scale);
        for (size_t i=n; i<count; ++i) target[i] = 0;
        consumed.store(r+n, std::memory_order_release);
    }
};
