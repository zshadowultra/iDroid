// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of IOSurface (kernel/iosurface.cpp): iosurface::layout's row/plane derivation
// (upstream #894, incl. the GPU host's linear alignment); and a surface made, looked up,
// locked and released, and the part of the surface RAM a surface keeps while the GPU's
// host still uses it, which the next surface gets back once the host has let go (fork #578).
//   scripts/test-host.sh
#include <fcntl.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <string>
#include <vector>
#include <mutex>
#include <string>

#include "../../kernel/gpu.h"
#include "../../kernel/iosurface.h"
#include "../../kernel/ipc.h"
#include "../../kernel/log.h"
#include "../../kernel/path.h"
#include "../../kernel/shm.h"
#include "../../kernel/vm.h"

namespace idroid {
char g_exe_path[1024] = "/host/iosurfacetest";
uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
}
void vlogf(const char* fmt, va_list ap) { vfprintf(stderr, fmt, ap); }
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
  abort();
}
}  // namespace idroid

using namespace idroid;

namespace {
int g_ram_fd = -1;
uint64_t g_ram_size = 0x10000;  // two surfaces of this test
bool g_gone = false;           // whether the GPU's host has let go of the surface
char g_shm_dir[512] = "/tmp";
int g_failures = 0;
}  // namespace

// The rest of ikernel that kernel/iosurface.cpp borrows from, as the test needs it: a
// surface RAM file, a shm dir, an arena of the process's own, and a guest address space.
namespace idroid::gpu {
// The GPU host's alignment of linear images' rows, as the device info gives it (64: none).
uint32_t g_rows = 64;
uint32_t surface_row_alignment() { return g_rows; }
bool surface_ram(int* fd, uint64_t* size) {
  if (g_ram_fd < 0) return false;
  *fd = g_ram_fd;
  *size = g_ram_size;
  return true;
}
void surface_lock(uint32_t, bool) {}
bool surface_gone(uint32_t) { return g_gone; }
}  // namespace idroid::gpu

namespace idroid::ipc {
uint32_t g_next_port = 0x800;
mig::Kobj kobject_of(uint32_t, uint64_t* data) {
  if (data) *data = 0;
  return mig::Kobj::kNone;
}
uint32_t kobject_port(mig::Kobj, uint64_t) { return g_next_port; }
}  // namespace idroid::ipc

namespace idroid::path {
const char* shm_dir() { return g_shm_dir; }
}  // namespace idroid::path

namespace idroid::shm {
void* alloc(size_t n) { return calloc(1, n); }
void free(void* p) { ::free(p); }
void Lock::lock() {
  while (s_.exchange(1, std::memory_order_acquire)) {}
}
void Lock::unlock() { s_.store(0, std::memory_order_release); }
}  // namespace idroid::shm

namespace idroid::vm {
uint64_t allocate(uint64_t len, uint64_t, uint64_t) {
  void* p = mmap(nullptr, len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
  return p == MAP_FAILED ? 0 : reinterpret_cast<uint64_t>(p);
}
void release(uint64_t addr, uint64_t len) { munmap(reinterpret_cast<void*>(addr), len); }
}  // namespace idroid::vm

namespace {

struct Made {
  uint32_t id;
  uint64_t state;  // this process's mapping of the surface's state page
};

uint32_t u32(const std::vector<uint8_t>& v, size_t off) {
  uint32_t x;
  memcpy(&x, v.data() + off, 4);
  return x;
}
uint64_t u64(const std::vector<uint8_t>& v, size_t off) {
  uint64_t x;
  memcpy(&x, v.data() + off, 8);
  return x;
}

Made make(uint64_t width, uint64_t height) {
  iosurface::Props p{};
  p.width = width;
  p.height = height;
  std::vector<uint64_t> out;
  std::vector<uint8_t> data;
  if (iosurface::method(0, {0}, "", &p, out, data) != 0 || data.size() < 0x20) return {0, 0};
  return {u32(data, 0x18), u64(data, 0x08)};
}

// The framework's end of a client: trap 5 until it has no reference left.
void release(uint32_t id) {
  uint64_t args[3] = {id, 0, 0};
  while (iosurface::trap(5, args) == 0) {}
}

#define CHECK(cond)                                       \
  do {                                                    \
    if (!(cond)) {                                        \
      ++g_failures;                                       \
      printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
    }                                                     \
  } while (0)

void check(bool ok, const char* what) {
  if (!ok) {
    ++g_failures;
    printf("FAIL %s\n", what);
  } else {
    printf("ok %s\n", what);
  }
}

}  // namespace

int main(int argc, char** argv) {
  (void)argc;

  // 514x514 RGBA with 32-byte aligned stride (2080) and tight last-row alloc_size (513*2080 + 514*4).
  {
    iosurface::Props p{};
    p.width = 514;
    p.height = 514;
    p.pixel_format = 0x52474241;  // 'RGBA'
    p.bytes_per_row = 2080;
    p.alloc_size = 0x105028;
    check(iosurface::layout(p), "514x514 RGBA tight last row accepted");
    check(p.bytes_per_element == 4 && p.bytes_per_row == 2080, "514x514 RGBA keeps bpe/bpr");
    check(p.alloc_size == vm::round_up(0x105028), "514x514 RGBA page-rounded alloc_size");
  }
  {
    iosurface::Props p{};
    p.width = 514;
    p.height = 514;
    p.pixel_format = 0x52474241;
    p.bytes_per_row = 2080;
    p.alloc_size = 0x105027;  // 1 byte short of last row
    check(!iosurface::layout(p), "514x514 RGBA 1 byte short refused");
  }

  // 360x1 A008 with omitted stride (derived 384) and exact single-row alloc_size 0x168 (360).
  {
    iosurface::Props p{};
    p.width = 360;
    p.height = 1;
    p.pixel_format = 0x41303038;  // 'A008'
    p.alloc_size = 0x168;
    check(iosurface::layout(p), "360x1 A008 tight single row accepted");
    check(p.bytes_per_element == 1 && p.bytes_per_row == 384, "360x1 A008 derives bpe=1 bpr=384");
    check(p.alloc_size == vm::kPage, "360x1 A008 rounds alloc_size to page");
  }
  {
    iosurface::Props p{};
    p.width = 360;
    p.height = 1;
    p.pixel_format = 0x41303038;
    p.alloc_size = 0x167;  // 1 byte short
    check(!iosurface::layout(p), "360x1 A008 1 byte short refused");
  }

  // Explicit stride narrower than a row's elements must be refused.
  {
    iosurface::Props p{};
    p.width = 514;
    p.height = 514;
    p.pixel_format = 0x52474241;
    p.bytes_per_row = 2052;  // < 514 * 4 = 2056
    p.alloc_size = 0x200000;
    check(!iosurface::layout(p), "stride narrower than row_bytes refused");
  }

  // Omitted alloc_size still derives full rows * stride (including tiled elements).
  {
    iosurface::Props p{};
    p.width = 35;
    p.height = 33;
    p.plane_count = 1;
    p.planes[0] = {35, 33, 0, 0, 0, 2048, 16, 16};
    check(iosurface::layout(p), "tiled plane derives full extent");
    check(p.planes[0].bytes_per_row == 3 * 2048 && p.planes[0].size == 3 * 3 * 2048,
          "tiled plane stride and size");
    check(p.alloc_size == vm::round_up(3 * 3 * 2048), "tiled plane alloc_size");
  }

  // Multi-plane surface with tight last-row plane sizes keeps explicit offsets.
  {
    iosurface::Props p{};
    p.width = 100;
    p.height = 2;
    p.plane_count = 2;
    p.planes[0] = {100, 2, 0, 128, 128 + 100, 1, 1, 1};
    p.planes[1] = {50, 1, 256, 128, 100, 2, 1, 1};
    p.alloc_size = 256 + 100;
    check(iosurface::layout(p), "multi-plane tight last rows accepted");
    check(p.alloc_size == vm::kPage, "multi-plane alloc_size rounded to page");
  }

  // Raw 1D alloc_size-only surface (0x0 dimensions).
  {
    iosurface::Props p{};
    p.alloc_size = 4096;
    check(iosurface::layout(p), "0x0 alloc_size-only surface accepted");
    check(p.alloc_size == vm::kPage, "0x0 alloc_size rounded to page");
  }

  // Overflow in row_bytes or rows * stride must be refused.
  {
    iosurface::Props p{};
    p.width = std::numeric_limits<uint64_t>::max();
    p.height = 2;
    p.bytes_per_element = 4;
    check(!iosurface::layout(p), "overflowing width * bpe refused");
  }
  {
    iosurface::Props p{};
    p.width = 16;
    p.height = std::numeric_limits<uint64_t>::max();
    p.bytes_per_element = 4;
    p.bytes_per_row = 64;
    check(!iosurface::layout(p), "overflowing rows * stride refused");
  }

  // A tight size whose last row ends on a page boundary is backed to the end of that row's
  // padding: the GPU's copy of the surface moves whole rows at their stride.
  {
    iosurface::Props p{};
    p.width = 128;
    p.height = 43;
    p.pixel_format = 0x42475241;  // 'BGRA'
    p.bytes_per_row = 768;
    p.alloc_size = 32768;  // 42 * 768 + 128 * 4: two pages exactly
    check(iosurface::layout(p), "128x43 BGRA tight to a page boundary accepted");
    check(p.alloc_size >= 43 * 768 && p.alloc_size == vm::round_up(43 * 768),
          "128x43 BGRA backed to full rows");
  }
  {
    iosurface::Props p{};
    p.plane_count = 1;
    p.planes[0] = {128, 43, 0, 768, 32768, 4, 1, 1};
    p.alloc_size = 32768;
    check(iosurface::layout(p) && p.alloc_size == vm::round_up(43 * 768),
          "tight plane to a page boundary backed to full rows");
  }

  // A format whose element size is a guess keeps the creator's stride, held to full rows.
  {
    iosurface::Props p{};
    p.width = 640;
    p.height = 2;
    p.pixel_format = 0x00000018;  // 24-bit RGB: 3 bytes an element, not the guessed 4
    p.bytes_per_row = 1920;
    p.alloc_size = 3840;
    check(iosurface::layout(p) && p.bytes_per_row == 1920, "640x2 24RGB keeps its 1920-byte stride");
  }
  {
    iosurface::Props p{};
    p.width = 640;
    p.height = 2;
    p.pixel_format = 0x00000018;
    p.bytes_per_row = 1920;
    p.alloc_size = 3839;
    check(!iosurface::layout(p), "640x2 24RGB short of full rows refused");
  }
  // A GPU host whose linear images take rows of 256 bytes in place (Turnip, RADV): the rows and
  // plane offsets IOSurface works out are multiples of 256, as the bundle's placeInPlace needs.
  gpu::g_rows = 256;
  {
    iosurface::Props p{};
    p.width = 1179;  // a phone's full width: 4716 bytes of BGRA a row
    p.height = 10;
    p.pixel_format = 0x42475241;  // 'BGRA'
    check(iosurface::layout(p), "1179x10 BGRA at 256");
    check(p.bytes_per_row == 4864 && p.alloc_size == vm::round_up(4864 * 10),
          "1179x10 BGRA rows aligned to 256");
  }
  {
    iosurface::Props p{};
    p.width = 100;
    p.height = 3;
    p.pixel_format = 0x34323076;  // '420v'
    check(iosurface::layout(p), "100x3 420v at 256");
    check(p.planes[0].bytes_per_row == 256 && p.planes[1].bytes_per_row == 256 &&
              p.planes[1].offset == 768,
          "420v rows and second plane's offset aligned to 256");
  }
  {
    // A creator's own stride is kept, aligned or not.
    iosurface::Props p{};
    p.width = 514;
    p.height = 514;
    p.pixel_format = 0x52474241;
    p.bytes_per_row = 2080;
    p.alloc_size = 0x105028;
    check(iosurface::layout(p) && p.bytes_per_row == 2080, "explicit stride kept at 256");
  }
  {
    // A single row sized to its elements still fits a wider derived stride.
    iosurface::Props p{};
    p.width = 360;
    p.height = 1;
    p.pixel_format = 0x41303038;  // 'A008'
    p.alloc_size = 0x168;
    check(iosurface::layout(p) && p.bytes_per_row == 512, "360x1 A008 derives bpr=512 at 256");
  }
  // A layout that fits at 64 bytes but not at the host's wider rows keeps its 64-byte layout
  // (the surface is then a copy for the GPU), never refused and never overlapping.
  {
    // A first plane with its stride left out before a second plane at an offset the creator gave:
    // 256-byte rows would run the first plane's second row into the second plane.
    iosurface::Props p{};
    p.plane_count = 2;
    p.planes[0] = {128, 2, 0, 0, 0, 1, 1, 1};
    p.planes[1] = {64, 1, 256, 0, 0, 1, 1, 1};
    check(iosurface::layout(p), "explicit second plane offset at 256");
    check(p.planes[0].bytes_per_row == 128 && p.planes[0].size == 256 && p.planes[1].offset == 256,
          "first plane keeps 64-byte rows before an explicit offset");
  }
  {
    // Two rows sized to the last row's elements at 64-byte rows: 128 + 100.
    iosurface::Props p{};
    p.width = 100;
    p.height = 2;
    p.pixel_format = 0x41303038;  // 'A008'
    p.alloc_size = 228;
    check(iosurface::layout(p) && p.bytes_per_row == 128, "100x2 A008 of 228 bytes keeps 64-byte rows");
  }
  {
    // A whole surface's size the creator gave for two planes at 64-byte rows.
    iosurface::Props p{};
    p.plane_count = 2;
    p.planes[0] = {100, 2, 0, 0, 0, 1, 1, 1};
    p.planes[1] = {50, 1, 0, 0, 0, 2, 1, 1};
    p.alloc_size = 384;  // 2 * 128, then 128
    check(iosurface::layout(p) && p.planes[0].bytes_per_row == 128 && p.planes[1].offset == 256,
          "two planes in 384 bytes keep 64-byte rows");
  }
  {
    // A single row sized to its elements fits 256-byte rows: no fallback needed.
    iosurface::Props p{};
    p.width = 128;
    p.height = 1;
    p.pixel_format = 0x41303038;
    p.alloc_size = 128;
    check(iosurface::layout(p) && p.bytes_per_row == 256, "128x1 A008 of 128 bytes at 256");
  }
  gpu::g_rows = 64;

  // Padded HEVC planes (PR #860): a plane's pixels start at its base, not its offset.
  {
    iosurface::Props p{};
    p.plane_count = 2;
    p.alloc_size = 0x107f00;
    p.planes[0] = {852, 480, 0x14200, 1152, 0xaf880, 1, 1, 1};
    p.planes[0].base = 0x200;
    p.planes[0].has_base = true;
    p.planes[1] = {426, 240, 0xb9a00, 1152, 0x57c80, 2, 1, 1};
    p.planes[1].base = 0xafc00;
    p.planes[1].has_base = true;
    check(iosurface::layout(p) && p.planes[1].offset == 0xb9a00, "padded HEVC planes fit at base");
    p.planes[1].size = 1152 * 240;
    check(!iosurface::layout(p), "visible rows must fit after the prefix");
    p.planes[1].base = p.planes[1].offset + 1;
    check(!iosurface::layout(p), "pixel offset before base");
  }
  // Lossless-compression formats arrive from the guest with 16x16 compressed-tile plane
  // geometry and a compressed size estimate; they are served as their linear equivalents
  // with linear strides/element sizes (#949, #1045).
  {
    iosurface::Props p{};
    p.width = 1088;
    p.height = 1984;
    p.pixel_format = 0x26424741;  // '&BGA'
    p.plane_count = 1;
    p.planes[0] = {1088, 1984, 0, 0, 0x85cf40, 1024, 16, 16};
    p.alloc_size = 0x85cf40;
    check(iosurface::layout(p) && p.pixel_format == 0x42475241 && p.plane_count == 0 &&
              p.bytes_per_element == 4 && p.element_width == 1 && p.element_height == 1 &&
              p.bytes_per_row == 1088 * 4,
          "&BGA strips 16x16 tile geometry and serves linear BGRA");
  }
  {
    iosurface::Props p{};
    p.width = 576;
    p.height = 2048;
    p.pixel_format = 0x26526841;  // '&RhA'
    p.plane_count = 1;
    p.planes[0] = {576, 2048, 0, 0, 0x910040, 2048, 16, 16};
    p.alloc_size = 0x910040;
    check(iosurface::layout(p) && p.pixel_format == 0x52476841 && p.plane_count == 0 &&
              p.bytes_per_element == 8 && p.element_width == 1 && p.element_height == 1 &&
              p.bytes_per_row == 576 * 8,
          "&RhA strips 16x16 tile geometry and serves linear RGhA");
  }
  {
    iosurface::Props p{};
    p.width = 1536;
    p.height = 1536;
    p.pixel_format = 0x26773372;  // '&w3r'
    p.plane_count = 1;
    p.planes[0] = {1536, 1536, 0, 98304, 9584640, 1024, 16, 16};
    p.alloc_size = 9584640;
    check(iosurface::layout(p) && p.pixel_format == 0x77333072 && p.plane_count == 0 &&
              p.bytes_per_element == 4 && p.element_width == 1 && p.element_height == 1 &&
              p.bytes_per_row == 1536 * 4,
          "&w3r strips 16x16 tile geometry (98304 -> 6144 bpr) and serves linear w30r");
  }
  {
    // The reported #1045 request (1488x2266, alloc estimate 0xd25d28): linear stride
    // pads 5952 -> 6144 at 256-byte host alignment.
    iosurface::Props p{};
    p.width = 1488;
    p.height = 2266;
    p.pixel_format = 0x26773372;  // '&w3r'
    p.plane_count = 1;
    p.planes[0] = {1488, 2266, 0, 95232, 0xd25d28, 1024, 16, 16};
    p.alloc_size = 0xd25d28;
    check(iosurface::layout(p) && p.pixel_format == 0x77333072 && p.bytes_per_row == 5952 &&
              p.alloc_size == vm::round_up(5952ull * 2266),
          "&w3r 1488x2266 derives 5952 bpr at 64-byte alignment");
    gpu::g_rows = 256;
    iosurface::Props q{};
    q.width = 1488;
    q.height = 2266;
    q.pixel_format = 0x26773372;  // '&w3r'
    q.plane_count = 1;
    q.planes[0] = {1488, 2266, 0, 95232, 0xd25d28, 1024, 16, 16};
    q.alloc_size = 0xd25d28;
    check(iosurface::layout(q) && q.pixel_format == 0x77333072 && q.bytes_per_row == 6144 &&
              q.alloc_size == vm::round_up(6144ull * 2266),
          "&w3r 1488x2266 derives 6144 bpr at 256-byte alignment");
    gpu::g_rows = 64;
  }
  {
    // '&b38' as WebKit's GPU process asks for it on device: two planes in
    // compressed 16x16 tiles (1024/256 bytes per element), the whole alloc the
    // compressed estimate.
    iosurface::Props p{};
    p.width = 1170;
    p.height = 2097;
    p.pixel_format = 0x26623338;  // '&b38'
    p.plane_count = 2;
    p.planes[0] = {1170, 2097, 0, 0, 10264576, 1024, 16, 16};
    p.planes[1] = {1170, 2097, 10264576, 0, 2762752, 256, 16, 16};
    p.alloc_size = 0xc6e608;
    check(iosurface::layout(p) && p.pixel_format == 0x62336138 && p.plane_count == 2 &&
              p.planes[0].bytes_per_element == 4 && p.planes[1].bytes_per_element == 1 &&
              p.planes[0].element_width == 1 && p.planes[1].element_width == 1 &&
              p.planes[0].bytes_per_row == 4736 && p.planes[1].bytes_per_row == 1216 &&
              p.alloc_size == vm::round_up(4736ull * 2097 + 1216ull * 2097),
          "&b38 strips 16x16 tile geometry and serves linear two-plane b3a8");
  }
  {
    // '&20h' as PhotosPosterProvider asks for it (#2131): one plane in 16x16
    // compressed tiles of 1024 bytes (4 a pixel), the whole alloc the compressed
    // estimate. Its linear equivalent is 2C0h, two 16-bit half components.
    iosurface::Props p{};
    p.width = 1024;
    p.height = 1536;
    p.pixel_format = 0x26323068;  // '&20h'
    p.plane_count = 1;
    p.planes[0] = {1024, 1536, 0, 0, 0x610900, 1024, 16, 16};
    p.alloc_size = 0x610900;
    check(iosurface::layout(p) && p.pixel_format == 0x32433068 && p.plane_count == 0 &&
              p.bytes_per_element == 4 && p.element_width == 1 && p.element_height == 1 &&
              p.bytes_per_row == 1024 * 4,
          "&20h strips 16x16 tile geometry and serves linear 2C0h");
  }
  {
    // Unmapped '&8v0' with an alloc too small for generic layout: method() must answer
    // Unsupported (the retry-as-linear signal), not BadArgument from layout.
    iosurface::Props p{};
    p.width = 1170;
    p.height = 2097;
    p.pixel_format = 0x26387630;  // '&8v0'
    p.plane_count = 2;
    p.planes[0] = {1170, 2097, 0, 0, 0, 1024, 16, 16};
    p.planes[1] = {585, 1049, 0, 0, 0, 512, 16, 16};
    p.alloc_size = 1;
    std::vector<uint64_t> out;
    std::vector<uint8_t> struct_out;
    check(iosurface::method(0, {}, "", &p, out, struct_out) == static_cast<int32_t>(0xe00002c7),
          "unmapped &8v0 answers Unsupported before layout");
  }

  // Extended-border 4K 10-bit 'x420' surface (VideoToolbox HEVC Main 10 pattern):
  // IOSurfacePlaneBase is the backing start (including top/left extended pixels) while
  // IOSurfacePlaneOffset points to visible pixel (0, 0) and IOSurfacePlaneSize covers the
  // full extended plane starting at base.
  {
    iosurface::Props p{};
    p.width = 3840;
    p.height = 2160;
    p.pixel_format = 0x78343230;  // 'x420'
    p.bytes_per_row = 12612;
    p.bytes_per_element = 1;
    p.alloc_size = 0x19fae00;
    p.plane_count = 2;
    p.planes[0] = {3840, 2160, 0x7c280, 7936, 0x1151000, 2, 1, 1};
    p.planes[0].base = 0x200;
    p.planes[0].has_base = true;
    p.planes[1] = {1920, 1080, 0x118f280, 7936, 0x8a8800, 4, 1, 1};
    p.planes[1].base = 0x1151200;
    p.planes[1].has_base = true;
    gpu::g_rows = 256;
    check(iosurface::layout(p), "4K x420 with extended borders and IOSurfacePlaneBase accepted");
    check(p.planes[0].base == 0x200 && p.planes[0].offset == 0x7c280 &&
              p.planes[1].base == 0x1151200 && p.planes[1].offset == 0x118f280,
          "4K x420 keeps plane bases and visible offsets");
    gpu::g_rows = 64;
  }
  {
    // Plane base after plane offset must be refused.
    iosurface::Props p{};
    p.plane_count = 1;
    p.planes[0] = {64, 64, 0x100, 128, 0x4000, 2, 1, 1};
    p.planes[0].base = 0x200;
    p.planes[0].has_base = true;
    p.alloc_size = 0x8000;
    check(!iosurface::layout(p), "plane base > plane offset refused");
  }
  {
    // Plane size too small for (offset - base) + visible rows must be refused.
    iosurface::Props p{};
    p.plane_count = 1;
    p.planes[0] = {64, 4, 0x200, 128, 0x100 + 3 * 128 + 127, 2, 1, 1};
    p.planes[0].base = 0x100;
    p.planes[0].has_base = true;
    p.alloc_size = 0x4000;
    check(!iosurface::layout(p), "plane size short of lead + visible rows refused");
  }
  {
    // Plane base == 0 with non-zero offset (border starting at byte 0).
    iosurface::Props p{};
    p.plane_count = 1;
    p.planes[0] = {64, 4, 0x100, 128, 0x100 + 4 * 128, 2, 1, 1};
    p.planes[0].base = 0;
    p.planes[0].has_base = true;
    p.alloc_size = 0x100 + 4 * 128;
    check(iosurface::layout(p), "plane base=0 with non-zero offset accepted");
  }
  {
    // Single-plane surface with extended pixels (non-zero IOSurfaceOffset).
    iosurface::Props p{};
    p.width = 640;
    p.height = 360;
    p.pixel_format = 0x42475241;  // 'BGRA'
    p.bytes_per_row = 3072;
    p.bytes_per_element = 4;
    p.offset = 0x30100;
    p.alloc_size = 0x16e040;
    check(iosurface::layout(p) && p.offset == 0x30100, "single-plane BGRA with IOSurfaceOffset accepted");
  }
  {
    // Single-plane surface with IOSurfaceOffset exceeding alloc_size must be refused.
    iosurface::Props p{};
    p.width = 640;
    p.height = 360;
    p.pixel_format = 0x42475241;
    p.bytes_per_row = 3072;
    p.bytes_per_element = 4;
    p.offset = 0x30100;
    p.alloc_size = 0x30100 + 359 * 3072 + 640 * 4 - 1;
    check(!iosurface::layout(p), "single-plane BGRA short of offset + visible rows refused");
  }
  {
    // Second plane with explicit IOSurfacePlaneBase == 0 aliasing plane 0 must be refused
    // under both default (64B) and wider host (256B) alignment.
    for (uint64_t align : {64ull, 256ull}) {
      iosurface::Props p{};
      p.plane_count = 2;
      p.planes[0] = {16, 4, 0, 64, 256, 1, 1, 1};
      p.planes[0].base = 0;
      p.planes[0].has_base = true;
      p.planes[1] = {16, 4, 0, 64, 256, 1, 1, 1};
      p.planes[1].base = 0;
      p.planes[1].has_base = true;
      p.alloc_size = 512;
      gpu::g_rows = align;
      check(!iosurface::layout(p), "explicit zero base on second plane aliasing plane 0 refused");
    }
    gpu::g_rows = 64;
  }
  {
    // Planar surfaces ignore top-level IOSurfaceOffset so reply() never publishes an
    // unchecked out-of-bounds offset.
    iosurface::Props p{};
    p.width = 64;
    p.height = 64;
    p.pixel_format = 0x78343230;  // 'x420'
    p.offset = 0xdead0000;
    p.plane_count = 2;
    p.planes[0] = {64, 64, 0, 128, 64 * 128, 2, 1, 1};
    p.planes[0].base = 0;
    p.planes[0].has_base = false;
    p.planes[1] = {32, 32, 64 * 128, 128, 32 * 128, 4, 1, 1};
    p.planes[1].base = 0;
    p.planes[1].has_base = false;
    check(iosurface::layout(p) && p.offset == 0,
          "planar surface clears unchecked top-level IOSurfaceOffset");
  }

  {
    // A '420v' video surface as videocodecd asks for one (#717): plane 0's declared size
    // is its allocation rounded up, while plane 1 starts at the visible end of the luma rows.
    iosurface::Props p{};
    p.width = 2688;
    p.height = 1242;
    p.pixel_format = 0x34323076;  // '420v'
    p.plane_count = 2;
    p.planes[0] = {2688, 1242, 0, 2688, 0x330000, 1, 1, 1};
    p.planes[1] = {1344, 621, 0x32f100, 2688, 0, 2, 1, 1};
    p.alloc_size = 0x5dd970;
    check(iosurface::layout(p), "420v plane 1 at plane 0's visible end accepted");
    check(p.planes[0].bytes_per_row == 2688 && p.planes[1].offset == 0x32f100,
          "420v keeps 64-byte rows and the second plane's offset");
    // Bulk attachments: only the fields of the mask change, and together they are all there is.
    uint8_t at[iosurface::kBulkAttachments], from[sizeof at];
    auto differ = [&](uint64_t have, uint64_t changed) {
      memset(at, 0xaa, sizeof at);
      memset(from, 0x55, sizeof from);
      iosurface::set_bulk_attachments(at, from, have, changed);
      std::string which;
      for (size_t i = 0; i < sizeof at; ++i)
        if (at[i] == 0x55) which += std::to_string(i) + " ";
      return which;
    };
    check(differ(sizeof at, 0x4000) == "100 ", "0x4000 sets the byte that says how alpha is meant, alone");
    check(differ(sizeof at, 0x2) == "32 33 34 35 36 37 38 39 40 41 42 43 44 45 46 47 ", "0x2 sets 16 bytes at 32");
    check(differ(sizeof at, 0).empty(), "no field changed: none is set");
    check(differ(100, 0x4000).empty(), "a field past what the caller has is left");
    check(differ(sizeof at, ~0ull << 22).empty(), "bits that stand for no field set none");
    differ(sizeof at, 0x3fffff);
    int left = 0;
    for (uint8_t b : at) left += b != 0x55;
    check(left == 1 && at[103] == 0xaa, "all of them: every byte but the padding at 103");
  }

  {
    // The same on a surface: a client sets some (method 27), takes one away (trap 9) and sets
    // another, which does not bring the first one back.
    const char* base = getenv("TMPDIR");
    if (!base) base = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
    snprintf(g_shm_dir, sizeof g_shm_dir, "%s/iosurfacetest.%d", base, getpid());
    iosurface::init();
    iosurface::Props p{};
    p.width = p.height = 16;
    p.pixel_format = 0x42475241;  // 'BGRA'
    std::vector<uint64_t> out;
    std::vector<uint8_t> made, none;
    check(iosurface::method(0, {}, "", &p, out, made) == 0 && made.size() >= 0x1c, "a surface to set attachments of");
    uint64_t state = 0;
    uint32_t id = 0;
    if (made.size() >= 0x1c) {
      memcpy(&state, made.data() + 0x08, 8);
      memcpy(&id, made.data() + 0x18, 4);
    }
    auto set = [&](uint8_t value, uint64_t changed) {
      std::string arg(0xa0, '\0');
      const uint64_t have = iosurface::kBulkAttachments;
      memset(arg.data(), value, have);
      memcpy(arg.data() + 0x88, &have, 8);
      memcpy(arg.data() + 0x90, &changed, 8);
      memcpy(arg.data() + 0x98, &id, 4);
      return iosurface::method(27, {}, arg, nullptr, out, none);
    };
    auto take = [&](uint32_t of, uint64_t which) {
      const uint64_t a[6] = {of, which};
      return static_cast<uint32_t>(iosurface::trap(9, a));
    };
    if (state) {
      const auto* at = reinterpret_cast<const uint8_t*>(state + 0x34);  // where clients read them
      check(set(1, 0x4000 | 0x8) == 0 && at[100] == 1 && at[56] == 1, "attachments set on a surface are in its state page");
      check(take(id, 0x4000) == 0 && at[100] == 0 && at[56] == 1, "one taken away is zero again, the other stays");
      check(set(2, 0x10) == 0 && at[57] == 2 && at[100] == 0, "another one set later does not bring it back");
      check(take(id, 0x3fffff) == 0 && at[56] == 0 && at[57] == 0, "all of them taken away");
      check(take(id + 1, 0x4000) != 0, "there is none to take from a surface that does not exist");

      // Key-value attachments (selectors 9, 10, 11) coexist with bulk attachments (method 27 / trap 9)
      // and clean up ios-<id>-kv when the surface's last reference is dropped.
      auto push_u32 = [](std::string& s, uint32_t w) {
        s.append(reinterpret_cast<const char*>(&w), 4);
      };
      auto push_str_tok = [&](std::string& s, uint32_t type, bool end, const char* text) {
        size_t n = strlen(text) + 1;
        push_u32(s, (end ? 0x80000000u : 0u) | (type << 24) | static_cast<uint32_t>(n));
        s.append(text, n);
        while (s.size() & 3u) s.push_back('\0');
      };
      auto kv_hdr = [&](uint32_t surf_id) {
        std::string s(12, '\0');
        memcpy(s.data(), &surf_id, 4);
        return s;
      };
      auto kv_get = [&](uint32_t surf_id, const char* key, std::vector<uint8_t>& reply) {
        std::string arg = kv_hdr(surf_id);
        arg.append(key, strlen(key) + 1);
        reply.clear();
        return iosurface::method(10, {}, arg, nullptr, out, reply);
      };
      auto kv_remove = [&](uint32_t surf_id, const char* key, std::vector<uint8_t>& reply) {
        std::string arg = kv_hdr(surf_id);
        arg.append(key, strlen(key) + 1);
        reply.clear();
        return iosurface::method(11, {}, arg, nullptr, out, reply);
      };
      auto st_word = [&](uint64_t off) {
        uint32_t w = 0;
        memcpy(&w, reinterpret_cast<const uint8_t*>(state + off), 4);
        return w;
      };

      // Single-key set_value ([value, key]) and bulk attachment coexist cleanly.
      check(set(3, 0x4000) == 0 && at[100] == 3, "bulk attachment still active before KV writes");
      std::string set1 = kv_hdr(id);
      push_u32(set1, 0x000000d3u);
      push_u32(set1, 0x80000000u | (2u << 24) | 2u);
      push_str_tok(set1, 9, false, "Val1");
      push_str_tok(set1, 8, true, "Key1");
      std::vector<uint8_t> reply;
      check(iosurface::method(9, {}, set1, nullptr, out, reply) == 0 && reply.size() == 4,
            "selector 9 sets single KV attachment");
      uint32_t seed1 = 0;
      if (reply.size() == 4) memcpy(&seed1, reply.data(), 4);
      check(seed1 != 0 && st_word(0x20) == seed1 && st_word(0x28) > 0 && at[100] == 3,
            "KV set updates kStAttachSeed/kStAttachSize without disturbing kStBulk");
      check(kv_get(id, "Key1", reply) == 0 && reply.size() > 16, "selector 10 retrieves stored key");
      uint32_t got_seed = 0, got_magic = 0;
      if (reply.size() >= 16) {
        memcpy(&got_seed, reply.data(), 4);
        memcpy(&got_magic, reply.data() + 12, 4);
      }
      check(got_seed == seed1 && got_magic == 0x000000d3u &&
                std::string(reinterpret_cast<const char*>(reply.data() + 12), reply.size() - 12).find("Val1") !=
                    std::string::npos,
            "selector 10 reply carries matching seed and OSSerializeBinary value");
      check(kv_get(id, "Missing", reply) == 0 && reply.empty(), "selector 10 returns empty for missing key");

      // Dict set_value with shared kOSSerializeObject (type 12) reference survives removing first key.
      std::string set_dict = kv_hdr(id);
      push_u32(set_dict, 0x000000d3u);
      push_u32(set_dict, 0x80000000u | (1u << 24) | 2u);  // objs[0]: dict
      push_str_tok(set_dict, 8, false, "SharedA");         // objs[1]
      push_str_tok(set_dict, 9, false, "SharedVal");       // objs[2]
      push_str_tok(set_dict, 8, false, "SharedB");         // objs[3]
      push_u32(set_dict, 0x80000000u | (12u << 24) | 2u);  // ref -> objs[2]
      reply.clear();
      check(iosurface::method(9, {}, set_dict, nullptr, out, reply) == 0 && reply.size() == 4,
            "selector 9 accepts dict with kOSSerializeObject ref");
      check(kv_remove(id, "SharedA", reply) == 0 && reply.size() == 4, "selector 11 removes SharedA");
      check(kv_get(id, "SharedA", reply) == 0 && reply.empty(), "removed SharedA is absent");
      check(kv_get(id, "SharedB", reply) == 0 && reply.size() > 16 &&
                std::string(reinterpret_cast<const char*>(reply.data() + 12), reply.size() - 12).find("SharedVal") !=
                    std::string::npos,
            "SharedB stays intact after removing SharedA");
      check(kv_get(id, "", reply) == 0 && reply.size() > 20, "selector 10 empty key returns all attachments dict");
      check(kv_remove(id, "", reply) == 0 && st_word(0x28) == 0, "selector 11 empty key clears all and zeros size");
      // Leave one key present before trap(5) so rmdir(g_shm_dir) verifies drop_global unlinks ios-<id>-kv.
      check(iosurface::method(9, {}, set1, nullptr, out, reply) == 0 && at[100] == 3,
            "KV re-set before release leaves bulk attachment intact");
      check(take(id, 0x4000) == 0 && at[100] == 0 && st_word(0x28) > 0,
            "trap 9 clears bulk attachment without clearing KV store");

      const uint64_t a[6] = {id};
      iosurface::trap(5, a);  // its last reference, and its files (ios-<id> and ios-<id>-kv)
    }

    // method(35) failing to allocate a port must not leak a global surface reference.
    {
      iosurface::Props p{};
      p.width = p.height = 16;
      p.pixel_format = 0x42475241;
      std::vector<uint64_t> out(1, 0);
      std::vector<uint8_t> made, looked;
      check(iosurface::method(0, {}, "", &p, out, made) == 0 && made.size() >= 0x1c,
            "create surface for port-failure check");
      if (made.size() >= 0x1c) {
        uint32_t pid = 0;
        memcpy(&pid, made.data() + 0x18, 4);
        ipc::g_next_port = 0;
        check(iosurface::method(35, {pid}, "", nullptr, out, looked) == static_cast<int32_t>(0xe00002bd),
              "method 35 returns kIOReturnNoMemory when kobject_port fails");
        const uint64_t rel[6] = {pid};
        check(iosurface::trap(5, rel) == 0, "trap 5 releases sole remaining reference");
        check(iosurface::method(4, {pid}, "", nullptr, out, looked) == static_cast<int32_t>(0xe00002f0),
              "surface is gone after failed port creation and single trap 5");
      }
    }

    // Concurrent trap 5 on the last local reference must drop the global ref at most once.
    {
      bool conc_ok = true;
      for (int round = 0; round < 200 && conc_ok; ++round) {
        iosurface::Props p{};
        p.width = p.height = 16;
        p.pixel_format = 0x42475241;
        std::vector<uint64_t> out(1, 0);
        std::vector<uint8_t> made, looked;
        if (iosurface::method(0, {}, "", &p, out, made) != 0 || made.size() < 0x1c) {
          conc_ok = false;
          break;
        }
        uint32_t cid = 0;
        memcpy(&cid, made.data() + 0x18, 4);
        ipc::g_next_port = 7;
        if (iosurface::method(35, {cid}, "", nullptr, out, looked) != 0 || out[0] != 7) {
          conc_ok = false;
          break;
        }
        ipc::g_next_port = 0;

        pthread_barrier_t bar;
        pthread_barrier_init(&bar, nullptr, 2);
        struct Arg {
          pthread_barrier_t* bar;
          uint32_t id;
          uint64_t rc;
        } a0{&bar, cid, 0}, a1{&bar, cid, 0};
        auto fn = +[](void* vp) -> void* {
          auto* a = static_cast<Arg*>(vp);
          const uint64_t tp[6] = {a->id};
          pthread_barrier_wait(a->bar);
          a->rc = iosurface::trap(5, tp);
          return nullptr;
        };
        pthread_t t0, t1;
        pthread_create(&t0, nullptr, fn, &a0);
        pthread_create(&t1, nullptr, fn, &a1);
        pthread_join(t0, nullptr);
        pthread_join(t1, nullptr);
        pthread_barrier_destroy(&bar);

        constexpr uint64_t kNotFound = 0xe00002f0u;
        const bool one_ok = (a0.rc == 0 && a1.rc == kNotFound) || (a1.rc == 0 && a0.rc == kNotFound);
        if (!one_ok || iosurface::method(4, {cid}, "", nullptr, out, looked) != 0) conc_ok = false;
        const uint64_t rel[6] = {cid};
        if (iosurface::trap(5, rel) != 0) conc_ok = false;
        iosurface::port_gone(cid);
        if (iosurface::method(4, {cid}, "", nullptr, out, looked) != static_cast<int32_t>(0xe00002f0))
          conc_ok = false;
      }
      check(conc_ok, "concurrent trap 5 never double-drops global surface reference");
    }

    // Concurrent trap 1 use-count decrements must saturate at zero without underflow.
    {
      iosurface::Props p{};
      p.width = p.height = 16;
      p.pixel_format = 0x42475241;
      std::vector<uint64_t> out;
      std::vector<uint8_t> made;
      check(iosurface::method(0, {}, "", &p, out, made) == 0 && made.size() >= 0x1c,
            "create surface for trap 1 underflow check");
      if (made.size() >= 0x1c) {
        uint64_t st = 0;
        uint32_t uid = 0;
        memcpy(&st, made.data() + 0x08, 8);
        memcpy(&uid, made.data() + 0x18, 4);
        if (st) {
          auto* use_count = reinterpret_cast<std::atomic<uint64_t>*>(st + 0x18);
          const uint64_t tp[6] = {uid};
          check(iosurface::trap(1, tp) == 0 && use_count->load() == 0,
                "trap 1 at zero use count remains zero");
          bool u_ok = true;
          for (int round = 0; round < 500 && u_ok; ++round) {
            if (iosurface::trap(0, tp) != 0 || use_count->load() != 1) {
              u_ok = false;
              break;
            }
            pthread_barrier_t bar;
            pthread_barrier_init(&bar, nullptr, 2);
            struct Arg {
              pthread_barrier_t* bar;
              uint32_t id;
            } a0{&bar, uid}, a1{&bar, uid};
            auto fn = +[](void* vp) -> void* {
              auto* a = static_cast<Arg*>(vp);
              const uint64_t p0[6] = {a->id};
              pthread_barrier_wait(a->bar);
              iosurface::trap(1, p0);
              return nullptr;
            };
            pthread_t t0, t1;
            pthread_create(&t0, nullptr, fn, &a0);
            pthread_create(&t1, nullptr, fn, &a1);
            pthread_join(t0, nullptr);
            pthread_join(t1, nullptr);
            pthread_barrier_destroy(&bar);
            if (use_count->load() != 0) u_ok = false;
          }
          check(u_ok, "concurrent trap 1 decrements saturate at zero without underflow");
          iosurface::trap(5, tp);
        }
      }
    }
    check(rmdir(g_shm_dir) == 0, "surface release cleans up ios-<id> and ios-<id>-kv");
  }

  if (g_failures) {
    fprintf(stderr, "iosurfacetest: %d failed\n", g_failures);
    return 1;
  }
  // The shared memory files go beside the binary: writable wherever it runs.
  if (argv[0]) {
    snprintf(g_shm_dir, sizeof g_shm_dir, "%s", argv[0]);
    char* slash = strrchr(g_shm_dir, '/');
    if (slash) slash[1] = 0;
    else snprintf(g_shm_dir, sizeof g_shm_dir, ".");
  }
  strncat(g_shm_dir, "/iosurf-shm", sizeof g_shm_dir - strlen(g_shm_dir) - 1);
  mkdir(g_shm_dir, 0777);
  char ram[600];
  snprintf(ram, sizeof ram, "%s/ram", g_shm_dir);
  g_ram_fd = open(ram, O_RDWR | O_CREAT | O_TRUNC, 0600);
  if (g_ram_fd < 0 || ftruncate(g_ram_fd, static_cast<off_t>(g_ram_size)) != 0) {
    puts("no surface RAM file");
    return 1;
  }
  iosurface::init();

  // A surface: made, its seed changed by a write unlock and not by a read one.
  Made a = make(64, 64);
  CHECK(a.id != 0);
  uint32_t seed = 0;
  uint64_t lock_w[3] = {a.id, 0, reinterpret_cast<uint64_t>(&seed)};
  uint64_t lock_r[3] = {a.id, 1, reinterpret_cast<uint64_t>(&seed)};
  CHECK(iosurface::trap(2, lock_w) == 0);
  CHECK(seed == 1);
  CHECK(iosurface::trap(3, lock_w) == 0);
  CHECK(seed == 2);
  CHECK(iosurface::trap(2, lock_r) == 0);
  CHECK(seed == 2);
  CHECK(iosurface::trap(3, lock_r) == 0);
  CHECK(seed == 2);

  // Looked up by id: the same surface.
  {
    std::vector<uint64_t> out;
    std::vector<uint8_t> data;
    CHECK(iosurface::method(4, {a.id}, "", nullptr, out, data) == 0);
    CHECK(!data.empty() && u32(data, 0x18) == a.id);
  }

  // Its part of the surface RAM: the first, its pixels after its state page.
  uint64_t at = 0, length = 0;
  CHECK(iosurface::pages_for_gpu(a.id, a.state + vm::kPage, vm::kPage, &at, &length));
  CHECK(at == vm::kPage && length == vm::kPage);

  // Released while the GPU's host still uses it: the part is not given to the next surface.
  release(a.id);
  Made b = make(64, 64);
  CHECK(b.id != 0);
  CHECK(iosurface::pages_for_gpu(b.id, b.state + vm::kPage, vm::kPage, &at, &length));
  CHECK(at == 3 * vm::kPage);

  // The host lets go: with no room left, the next surface gets the part back, zeroed.
  g_gone = true;
  Made c = make(64, 64);
  CHECK(c.id != 0);
  CHECK(iosurface::pages_for_gpu(c.id, c.state + vm::kPage, vm::kPage, &at, &length));
  CHECK(at == vm::kPage);
  uint64_t registry = 0;
  CHECK(pread(g_ram_fd, &registry, sizeof registry, 0) == static_cast<ssize_t>(sizeof registry));
  CHECK(registry == 0x100001000ull + c.id);

  release(b.id);
  release(c.id);
  close(g_ram_fd);
  unlink(ram);
  rmdir(g_shm_dir);
  puts(g_failures ? "FAILED" : "done");
  return g_failures != 0;
}
