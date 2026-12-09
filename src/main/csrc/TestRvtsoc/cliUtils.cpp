#include "cliUtils.h"
#include "test_rvtsoc_config.h"
#include "utils/sim_version.h"
#include <poll.h>
#include <iostream>

#include <ctype.h>
#include <fcntl.h>
#include <signal.h>
#include <spdlog/details/log_msg.h>
#include <spdlog/sinks/callback_sink.h>
#include <spdlog/spdlog.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <deque>
#include <filesystem>
#include <fstream>
#include <memory>
#include <mutex>
#include <queue>
#include <optional>
#include <sstream>
#include <string>
#include <thread>
#include <vector>

#include "ftxui/component/app.hpp"
#include "ftxui/component/component.hpp"
#include "ftxui/component/component_options.hpp"
#include "ftxui/component/event.hpp"
#include "ftxui/dom/elements.hpp"
#include "ftxui/screen/box.hpp"
#include "ftxui/screen/color.hpp"
#include "ftxui/screen/terminal.hpp"
#include "utils/bar.h"

// dram_freq 表示双倍数据速率（MT/s），dram_cycle 表示 CK 周期（ns）。
double dram_cycle = 2000.0 / 2400.0, dram_freq = 2400.0;
std::atomic<uint64_t> core_half_period_ps{500};

#define MAX_HISTORY_SIZE 100
#define MAX_LINE_LENGTH 256
#define PERF_CORE_COUNT SIM_CORE_COUNT
#define PERF_URAM_BANK_COUNT SIM_URAM_BANK_COUNT
// PMU reserves 32 bank slots regardless of the number physically instantiated.
#define PERF_URAM_EVENT_SLOTS 32
#define DEFAULT_PERF_REFRESH_CYCLES 1000
#define DEFAULT_PERF_REFRESH_MS 1000
#define PERF_EVENTS_PER_CORE 1024
#define PERF_EVENT_MATMUL_EXEC 0
#define PERF_EVENT_MEM_READ 1
#define PERF_EVENT_MEM_WRITE 2
#define PERF_VEC_GROUP_COUNT 2
#define PERF_VEC_GROUP_EVENT_COUNT 21
#define PERF_EVENT_VEC_GROUP_BASE 3
#define PERF_EVENT_URAM_BANK_RD_BASE \
  (PERF_EVENT_VEC_GROUP_BASE + \
   PERF_VEC_GROUP_COUNT * PERF_VEC_GROUP_EVENT_COUNT)
#define PERF_EVENT_URAM_BANK_WR_BASE \
  (PERF_EVENT_URAM_BANK_RD_BASE + PERF_URAM_EVENT_SLOTS)
#define PERF_EVENT_SCALAR_COMMIT \
  (PERF_EVENT_URAM_BANK_WR_BASE + PERF_URAM_EVENT_SLOTS)
#define PERF_EVENT_AXI_SLAVE_READ_BEAT (PERF_EVENT_SCALAR_COMMIT + 1)
#define PERF_EVENT_AXI_SLAVE_WRITE_BEAT (PERF_EVENT_AXI_SLAVE_READ_BEAT + 1)
#define PERF_AXI_MASTER_PORT_COUNT SIM_AXI_MASTER_PORT_COUNT
#define PERF_EVENT_AXI_MASTER_BASE (PERF_EVENT_AXI_SLAVE_WRITE_BEAT + 1)
#define PERF_EVENT_AXI_MASTER_STRIDE 2
#define PERF_AXI_SLAVE_BYTES_PER_BEAT 64
#define PERF_AXI_MASTER_BYTES_PER_BEAT 64

enum PerfVecGroupEvent {
  PERF_VEC_ISSUE = 0,
  PERF_VEC_IDLE,
  PERF_VEC_FETCH_WAIT,
  PERF_VEC_SOURCE_DEPENDENCY,
  PERF_VEC_DESTINATION_QUEUE,
  PERF_VEC_VARIABLE_ID,
  PERF_VEC_RF_WAIT,
  PERF_VEC_ALU_CONFLICT,
  PERF_VEC_LSU_CREDIT,
  PERF_VEC_LSU_DATA,
  PERF_VEC_SHUFFLE_DATA,
  PERF_VEC_SCALAR,
  PERF_VEC_WRITEBACK,
  PERF_VEC_OTHER,
  PERF_VEC_ALU_MUX_MIN_MAX,
  PERF_VEC_ALU_FP_ADD_SUB,
  PERF_VEC_ALU_MULTIPLY,
  PERF_VEC_ALU_INTEGER,
  PERF_VEC_ALU_SFU,
  PERF_VEC_ALU_CONVERT,
  PERF_VEC_ALU_ERU,
};

static_assert(PERF_VEC_ALU_ERU + 1 == PERF_VEC_GROUP_EVENT_COUNT);

typedef struct {
  char commands[MAX_HISTORY_SIZE][MAX_LINE_LENGTH];
  int count;
  int current;
} History;

static History history = {.count = 0, .current = 0};

int enable_waveform = 1; // disable it after reset

namespace {

using ftxui::Element;

constexpr char kHelpText[] =
    "可用命令：\n"
    "  n [周期数]              - 仿真指定的周期数\n"
    "  nd [周期数]             - 仿真指定的周期数并导出硬件波形\n"
    "  c                       - 持续仿真，直到收到终止标志\n"
    "  d                       - 导出当前硬件波形\n"
    "  t                       - 切换硬件波形记录开关（默认关闭）\n"
    "  fn [频率]               - 设置 core 频率（MHz），core 与 uncore 共用时钟\n"
    "  fd [数据速率]           - 设置 DRAM 数据速率（MT/s）\n"
    "  p [周期数] [毫秒数]     - 设置 Profile 刷新间隔\n"
    "  profile [周期数] [毫秒数] - 设置 Profile 刷新间隔\n"
    "  pcu [周期数|时间]       - 打印最近窗口；带参数则推进并收集新窗口\n"
    "                            例如 pcu 10k / pcu 10us，时间支持 ns/us/ms\n"
    "  h, help                 - 显示此帮助信息\n"
    "  v, version              - 显示模拟器和固件构建版本\n"
    "  q, quit, exit           - 退出 RVTNG CLI\n"
    "\n周期数支持 k/K 后缀（1k = 1,000，例如 1000k = 1M）。\n"
    "使用 ↑/↓ 键浏览命令历史；PageUp/PageDown、Home/End 或鼠标滚轮浏览日志";

constexpr size_t kMaxDebugLines = 400;
constexpr size_t kMouseScrollLines = 3;
constexpr char kDebugLogPath[] = "logs/TestRvtsoc.log";

std::mutex debug_mutex;
std::deque<std::string> debug_lines;
std::string uart_line;
size_t debug_scroll_from_bottom = 0;
std::ofstream debug_log_file;
bool plain_output = false;
int saved_stderr = -1;
std::thread stderr_reader;
bool output_started = false;
ftxui::Box debug_panel_box;
std::mutex command_mutex;
std::condition_variable command_cv;
std::queue<std::string> command_queue;
std::atomic<bool> command_worker_done{false};
std::atomic<bool> command_running{false};
std::mutex active_screen_mutex;
ftxui::App* active_screen = nullptr;
std::atomic<bool> redraw_pending{false};
std::shared_ptr<spdlog::sinks::callback_sink_mt> tui_log_sink;
struct LogSinkBackup {
  std::weak_ptr<spdlog::logger> logger;
  std::vector<spdlog::sink_ptr> sinks;
};
std::vector<LogSinkBackup> log_sink_backups;

struct PerfCoreCounters {
  uint64_t committed_instr = 0;
  uint64_t dma_read_complete = 0;
  uint64_t dma_write_complete = 0;
  std::array<uint64_t, PERF_URAM_BANK_COUNT> uram_bank_read = {};
  std::array<uint64_t, PERF_URAM_BANK_COUNT> uram_bank_write = {};
  std::array<std::array<uint64_t, PERF_VEC_GROUP_EVENT_COUNT>,
             PERF_VEC_GROUP_COUNT>
      vec_group = {};
  uint64_t matmul_exec = 0;
  uint64_t axi_slave_read_beats = 0;
  uint64_t axi_slave_write_beats = 0;
};

struct PerfClusterCounters {
  std::array<uint64_t, PERF_AXI_MASTER_PORT_COUNT> axi_master_read_beats = {};
  std::array<uint64_t, PERF_AXI_MASTER_PORT_COUNT> axi_master_write_beats = {};
};

struct PerfSnapshot {
  std::array<PerfCoreCounters, PERF_CORE_COUNT> cores = {};
  std::array<PerfCoreCounters, PERF_CORE_COUNT> delta = {};
  PerfClusterCounters cluster = {};
  PerfClusterCounters cluster_delta = {};
  uint64_t cycle = 0;
  uint64_t delta_cycles = 0;
  uint64_t uncore_cycles = 0;
  uint64_t delta_uncore_cycles = 0;
  uint64_t time_ps = 0;
  uint64_t delta_time_ps = 0;
  uint64_t refresh_cycles = DEFAULT_PERF_REFRESH_CYCLES;
  uint64_t refresh_ms = DEFAULT_PERF_REFRESH_MS;
  double elapsed_seconds = 0.0;
  bool valid = false;
};

std::mutex perf_mutex;
std::array<PerfCoreCounters, PERF_CORE_COUNT> perf_counters = {};
PerfClusterCounters perf_cluster_counters = {};
PerfSnapshot perf_visible_snapshot;
std::atomic<uint64_t> perf_cycle{0};
uint64_t perf_uncore_cycles = 0;
uint64_t perf_time_ps = 0;
uint64_t perf_last_publish_cycle = 0;
uint64_t perf_refresh_cycles = DEFAULT_PERF_REFRESH_CYCLES;
uint64_t perf_refresh_ms = DEFAULT_PERF_REFRESH_MS;
auto perf_last_publish_time = std::chrono::steady_clock::now();

void append_debug_line(const std::string& line);

uint64_t perf_uram_total(const PerfCoreCounters& counters) {
  uint64_t total = 0;
  for (size_t bank = 0; bank < PERF_URAM_BANK_COUNT; ++bank) {
    total += counters.uram_bank_read[bank];
    total += counters.uram_bank_write[bank];
  }
  return total;
}

uint64_t perf_dma_total(const PerfCoreCounters& counters) {
  return counters.dma_read_complete + counters.dma_write_complete;
}

uint64_t perf_uram_read_total(const PerfCoreCounters& counters) {
  uint64_t total = 0;
  for (uint64_t value : counters.uram_bank_read) {
    total += value;
  }
  return total;
}

uint64_t perf_uram_write_total(const PerfCoreCounters& counters) {
  uint64_t total = 0;
  for (uint64_t value : counters.uram_bank_write) {
    total += value;
  }
  return total;
}

void record_perf_increment(uint32_t core_id, uint32_t event_id,
                           uint8_t increment) {
  if (core_id >= PERF_CORE_COUNT || increment == 0) {
    return;
  }

  auto& counters = perf_counters[core_id];
  switch (event_id) {
    case PERF_EVENT_SCALAR_COMMIT:
      counters.committed_instr += increment;
      break;
    case PERF_EVENT_MATMUL_EXEC:
      counters.matmul_exec += increment;
      break;
    case PERF_EVENT_MEM_READ:
      counters.dma_read_complete += increment;
      break;
    case PERF_EVENT_MEM_WRITE:
      counters.dma_write_complete += increment;
      break;
    case PERF_EVENT_AXI_SLAVE_READ_BEAT:
      counters.axi_slave_read_beats += increment;
      break;
    case PERF_EVENT_AXI_SLAVE_WRITE_BEAT:
      counters.axi_slave_write_beats += increment;
      break;
    default:
      if (event_id >= PERF_EVENT_VEC_GROUP_BASE &&
          event_id < PERF_EVENT_URAM_BANK_RD_BASE) {
        const uint32_t vec_event = event_id - PERF_EVENT_VEC_GROUP_BASE;
        const uint32_t group = vec_event / PERF_VEC_GROUP_EVENT_COUNT;
        const uint32_t event = vec_event % PERF_VEC_GROUP_EVENT_COUNT;
        counters.vec_group[group][event] += increment;
      } else if (event_id >= PERF_EVENT_URAM_BANK_RD_BASE &&
          event_id < PERF_EVENT_URAM_BANK_RD_BASE + PERF_URAM_BANK_COUNT) {
        counters.uram_bank_read[event_id - PERF_EVENT_URAM_BANK_RD_BASE] +=
            increment;
      } else if (event_id >= PERF_EVENT_URAM_BANK_WR_BASE &&
                 event_id <
                     PERF_EVENT_URAM_BANK_WR_BASE + PERF_URAM_BANK_COUNT) {
        counters.uram_bank_write[event_id - PERF_EVENT_URAM_BANK_WR_BASE] +=
            increment;
      } else if (core_id == 0 && event_id >= PERF_EVENT_AXI_MASTER_BASE) {
        const uint32_t master_event = event_id - PERF_EVENT_AXI_MASTER_BASE;
        const uint32_t port = master_event / PERF_EVENT_AXI_MASTER_STRIDE;
        if (port < PERF_AXI_MASTER_PORT_COUNT) {
          if ((master_event % PERF_EVENT_AXI_MASTER_STRIDE) == 0) {
            perf_cluster_counters.axi_master_read_beats[port] += increment;
          } else {
            perf_cluster_counters.axi_master_write_beats[port] += increment;
          }
        }
      }
      break;
  }
}

double core_frequency_mhz() {
  return 500'000.0 / core_half_period_ps.load();
}

double hardware_seconds(uint64_t time_ps) {
  return static_cast<double>(time_ps) * 1.0e-12;
}

double requests_to_gb_per_second(uint64_t requests, uint64_t bytes_per_request,
                                 uint64_t time_ps) {
  const double seconds = hardware_seconds(time_ps);
  if (seconds <= 0.0) {
    return 0.0;
  }
  return static_cast<double>(requests) * bytes_per_request / seconds / 1.0e9;
}

constexpr uint64_t kFlopsPerMatmul =
    2ULL * SIM_MAT_M * SIM_MAT_N * SIM_MAT_K_BYTES;

double matmul_to_flops(uint64_t matmul_exec, uint64_t time_ps) {
  const double seconds = hardware_seconds(time_ps);
  if (seconds <= 0.0) {
    return 0.0;
  }
  return static_cast<double>(matmul_exec) * kFlopsPerMatmul / seconds;
}

std::string format_count(uint64_t value) {
  char buffer[32];
  if (value >= 1000000000ULL) {
    snprintf(buffer, sizeof(buffer), "%.2fG", value / 1000000000.0);
  } else if (value >= 1000000ULL) {
    snprintf(buffer, sizeof(buffer), "%.2fM", value / 1000000.0);
  } else if (value >= 1000ULL) {
    snprintf(buffer, sizeof(buffer), "%.2fk", value / 1000.0);
  } else {
    snprintf(buffer, sizeof(buffer), "%llu",
             static_cast<unsigned long long>(value));
  }
  return buffer;
}

std::string format_gb_per_second(double value) {
  char buffer[32];
  snprintf(buffer, sizeof(buffer), "%.2f GB/s", value);
  return buffer;
}

std::string format_percent(double value) {
  char buffer[32];
  snprintf(buffer, sizeof(buffer), "%.1f%%", value * 100.0);
  return buffer;
}

std::string format_flops(double flops) {
  char buffer[32];
  if (flops >= 1.0e12) {
    snprintf(buffer, sizeof(buffer), "%.3f TFLOPS", flops / 1.0e12);
  } else if (flops >= 1.0e9) {
    snprintf(buffer, sizeof(buffer), "%.3f GFLOPS", flops / 1.0e9);
  } else if (flops >= 1.0e6) {
    snprintf(buffer, sizeof(buffer), "%.3f MFLOPS", flops / 1.0e6);
  } else {
    snprintf(buffer, sizeof(buffer), "%.0f FLOPS", flops);
  }
  return buffer;
}

std::string format_hardware_time(uint64_t time_ps) {
  const double seconds = hardware_seconds(time_ps);
  char buffer[32];
  if (seconds >= 1.0e-3) {
    snprintf(buffer, sizeof(buffer), "%.3fms", seconds * 1.0e3);
  } else if (seconds >= 1.0e-6) {
    snprintf(buffer, sizeof(buffer), "%.3fus", seconds * 1.0e6);
  } else {
    snprintf(buffer, sizeof(buffer), "%.3fns", seconds * 1.0e9);
  }
  return buffer;
}

PerfSnapshot perf_interval(const PerfSnapshot& before, const PerfSnapshot& after) {
  PerfSnapshot result = after;
  result.delta_cycles = after.cycle - before.cycle;
  result.delta_uncore_cycles = after.uncore_cycles - before.uncore_cycles;
  result.delta_time_ps = after.time_ps - before.time_ps;
  for (size_t core = 0; core < PERF_CORE_COUNT; ++core) {
    const auto& a = after.cores[core];
    const auto& b = before.cores[core];
    auto& d = result.delta[core];
    d.committed_instr = a.committed_instr - b.committed_instr;
    d.dma_read_complete = a.dma_read_complete - b.dma_read_complete;
    d.dma_write_complete = a.dma_write_complete - b.dma_write_complete;
    d.matmul_exec = a.matmul_exec - b.matmul_exec;
    d.axi_slave_read_beats = a.axi_slave_read_beats - b.axi_slave_read_beats;
    d.axi_slave_write_beats = a.axi_slave_write_beats - b.axi_slave_write_beats;
    for (size_t bank = 0; bank < PERF_URAM_BANK_COUNT; ++bank) {
      d.uram_bank_read[bank] = a.uram_bank_read[bank] - b.uram_bank_read[bank];
      d.uram_bank_write[bank] = a.uram_bank_write[bank] - b.uram_bank_write[bank];
    }
    for (size_t group = 0; group < PERF_VEC_GROUP_COUNT; ++group)
      for (size_t event = 0; event < PERF_VEC_GROUP_EVENT_COUNT; ++event)
        d.vec_group[group][event] = a.vec_group[group][event] - b.vec_group[group][event];
  }
  for (size_t port = 0; port < PERF_AXI_MASTER_PORT_COUNT; ++port) {
    result.cluster_delta.axi_master_read_beats[port] = after.cluster.axi_master_read_beats[port] - before.cluster.axi_master_read_beats[port];
    result.cluster_delta.axi_master_write_beats[port] = after.cluster.axi_master_write_beats[port] - before.cluster.axi_master_write_beats[port];
  }
  return result;
}

PerfSnapshot get_perf_snapshot_for_render() {
  std::lock_guard<std::mutex> lock(perf_mutex);

  const auto now = std::chrono::steady_clock::now();
  const auto elapsed_ms =
      std::chrono::duration_cast<std::chrono::milliseconds>(
          now - perf_last_publish_time)
          .count();
  const uint64_t current_cycle = perf_cycle.load();
  const uint64_t elapsed_cycles = current_cycle - perf_last_publish_cycle;

  if (!perf_visible_snapshot.valid ||
      (elapsed_cycles >= perf_refresh_cycles &&
       static_cast<uint64_t>(elapsed_ms) >= perf_refresh_ms)) {
    PerfSnapshot next;
    next.cores = perf_counters;
    next.cluster = perf_cluster_counters;
    next.cycle = current_cycle;
    next.uncore_cycles = perf_uncore_cycles;
    next.time_ps = perf_time_ps;
    next.refresh_cycles = perf_refresh_cycles;
    next.refresh_ms = perf_refresh_ms;
    next.elapsed_seconds = elapsed_ms / 1000.0;
    next.valid = true;

    perf_visible_snapshot = perf_interval(perf_visible_snapshot, next);
    perf_last_publish_cycle = current_cycle;
    perf_last_publish_time = now;
  }

  return perf_visible_snapshot;
}

std::string trim_copy(const std::string& value) {
  const auto begin =
      std::find_if_not(value.begin(), value.end(), [](unsigned char ch) {
        return std::isspace(ch);
      });
  const auto end =
      std::find_if_not(value.rbegin(), value.rend(), [](unsigned char ch) {
        return std::isspace(ch);
      }).base();
  return begin < end ? std::string(begin, end) : std::string();
}

void set_active_screen(ftxui::App *screen) {
  std::lock_guard<std::mutex> lock(active_screen_mutex);
  active_screen = screen;
  redraw_pending = false;
}

bool has_active_screen() {
  std::lock_guard<std::mutex> lock(active_screen_mutex);
  return active_screen != nullptr;
}

void exit_active_screen() {
  std::lock_guard<std::mutex> lock(active_screen_mutex);
  if (active_screen) {
    active_screen->Exit();
  }
}

void request_redraw() {
  // FTXUI 7.0's App::PostEvent writes directly to an unsynchronized deque.
  // App::Post uses the thread-safe task queue, so route all cross-thread
  // refreshes through it and keep at most one outstanding refresh request.
  if (redraw_pending.exchange(true)) {
    return;
  }

  std::lock_guard<std::mutex> lock(active_screen_mutex);
  if (!active_screen) {
    redraw_pending = false;
    return;
  }
  active_screen->Post(ftxui::Task{ftxui::Event::Custom});
}

std::string add_cycle_prefix(const std::string& line) {
  char buffer[32];
  snprintf(buffer, sizeof(buffer), "[%8llu] ",
           static_cast<unsigned long long>(perf_cycle.load()));
  return std::string(buffer) + line;
}

void append_buffered_line_locked(std::string line) {
  if (debug_scroll_from_bottom != 0) {
    ++debug_scroll_from_bottom;
  }

  if (plain_output) {
    std::cout << line << '\n' << std::flush;
  }
  debug_lines.push_back(std::move(line));
  while (debug_lines.size() > kMaxDebugLines) {
    debug_lines.pop_front();
  }

  const size_t max_scroll = debug_lines.empty() ? 0 : debug_lines.size() - 1;
  debug_scroll_from_bottom = std::min(debug_scroll_from_bottom, max_scroll);

  if (debug_log_file.is_open()) {
    debug_log_file << debug_lines.back() << '\n';
    debug_log_file.flush();
  }
}

void append_debug_line(const std::string& line) {
  {
    std::lock_guard<std::mutex> lock(debug_mutex);
    append_buffered_line_locked(add_cycle_prefix(line));
  }
  request_redraw();
}

bool open_debug_log_file() {
  std::error_code error;
  std::filesystem::create_directories("logs", error);

  std::lock_guard<std::mutex> lock(debug_mutex);
  debug_lines.clear();
  uart_line.clear();
  debug_scroll_from_bottom = 0;
  debug_log_file.close();
  debug_log_file.clear();
  if (error) {
    return false;
  }
  debug_log_file.open(kDebugLogPath, std::ios::out | std::ios::trunc);
  return debug_log_file.is_open();
}

void close_debug_log_file() {
  std::lock_guard<std::mutex> lock(debug_mutex);
  if (!uart_line.empty()) {
    append_buffered_line_locked(add_cycle_prefix("UART: " + uart_line));
    uart_line.clear();
  }
  if (debug_log_file.is_open()) {
    debug_log_file.flush();
    debug_log_file.close();
  }
}

void append_multiline_debug(const std::string& text) {
  std::stringstream stream(text);
  std::string line;
  while (std::getline(stream, line)) {
    append_debug_line(line);
  }
}

size_t debug_page_size() {
  return static_cast<size_t>(
      std::max(1, debug_panel_box.y_max - debug_panel_box.y_min + 1));
}

void scroll_debug_older(size_t lines) {
  std::lock_guard<std::mutex> lock(debug_mutex);
  const size_t max_scroll = debug_lines.empty() ? 0 : debug_lines.size() - 1;
  debug_scroll_from_bottom =
      std::min(max_scroll, debug_scroll_from_bottom + lines);
}

void scroll_debug_newer(size_t lines) {
  std::lock_guard<std::mutex> lock(debug_mutex);
  debug_scroll_from_bottom =
      lines >= debug_scroll_from_bottom ? 0 : debug_scroll_from_bottom - lines;
}

void scroll_debug_to_oldest() {
  std::lock_guard<std::mutex> lock(debug_mutex);
  debug_scroll_from_bottom = debug_lines.empty() ? 0 : debug_lines.size() - 1;
}

void scroll_debug_to_latest() {
  std::lock_guard<std::mutex> lock(debug_mutex);
  debug_scroll_from_bottom = 0;
}

bool handle_debug_scroll(ftxui::Event event) {
  using namespace ftxui;

  if (event == Event::PageUp) {
    scroll_debug_older(debug_page_size());
    return true;
  }
  if (event == Event::PageDown) {
    scroll_debug_newer(debug_page_size());
    return true;
  }
  if (event == Event::Home) {
    scroll_debug_to_oldest();
    return true;
  }
  if (event == Event::End) {
    scroll_debug_to_latest();
    return true;
  }
  if (!event.is_mouse()) {
    return false;
  }

  const Mouse &mouse = event.mouse();
  if (!debug_panel_box.Contain(mouse.x, mouse.y)) {
    return false;
  }
  if (mouse.button == Mouse::WheelUp) {
    scroll_debug_older(kMouseScrollLines);
    return true;
  }
  if (mouse.button == Mouse::WheelDown) {
    scroll_debug_newer(kMouseScrollLines);
    return true;
  }
  return false;
}

void append_prefixed_pipe_output(int fd, const std::string& prefix) {
  char buffer[512];
  std::string pending;
  while (true) {
    const ssize_t n = read(fd, buffer, sizeof(buffer));
    if (n == 0) {
      break;
    }
    if (n < 0) {
      if (errno == EINTR) {
        continue;
      }
      break;
    }

    for (ssize_t i = 0; i < n; ++i) {
      const char ch = buffer[i];
      if (ch == '\0' || ch == '\r') {
        continue;
      }
      if (ch == '\n') {
        if (!pending.empty()) {
          append_debug_line(prefix + pending);
          pending.clear();
        }
        continue;
      }
      pending.push_back(ch);
      if (pending.size() >= MAX_LINE_LENGTH) {
        append_debug_line(prefix + pending);
        pending.clear();
      }
    }
  }

  if (!pending.empty()) {
    append_debug_line(prefix + pending);
  }
}

std::string format_time_mmss(double seconds) {
  if (seconds < 0.0) {
    seconds = 0.0;
  }
  const int total = static_cast<int>(seconds);
  char buffer[16];
  snprintf(buffer, sizeof(buffer), "%02d:%02d", total / 60, total % 60);
  return buffer;
}

std::string format_speed_string(double speed) {
  char buffer[32];
  return format_progress_speed(speed, buffer, sizeof(buffer));
}

Element render_debug_panel() {
  using namespace ftxui;

  std::vector<std::string> lines;
  size_t scroll_from_bottom = 0;
  {
    std::lock_guard<std::mutex> lock(debug_mutex);
    lines.assign(debug_lines.begin(), debug_lines.end());
    scroll_from_bottom = debug_scroll_from_bottom;
    if (scroll_from_bottom == 0 && !uart_line.empty()) {
      lines.push_back("UART: " + uart_line);
    }
  }

  Elements items;
  const size_t target =
      lines.empty()
          ? 0
          : lines.size() - 1 - std::min(scroll_from_bottom, lines.size() - 1);
  for (size_t i = 0; i < lines.size(); ++i) {
    Element item = paragraph(lines[i]);
    if (i == target) {
      item = focus(std::move(item));
    }
    items.push_back(std::move(item));
  }
  if (items.empty()) {
    items.push_back(focus(text("等待命令或仿真调试输出...") | dim));
  }

  const std::string title = scroll_from_bottom == 0
                                ? " Debug Output [Follow] "
                                : " Debug Output [" +
                                      std::to_string(scroll_from_bottom) +
                                      " lines back] ";
  return window(text(title) | bold | color(Color::CyanLight),
                vbox(std::move(items)) | vscroll_indicator | frame | flex |
                    reflect(debug_panel_box)) |
         flex;
}

Element render_progress_panel() {
  using namespace ftxui;

  const progress_snapshot_t snapshot = get_progress_snapshot();
  const std::string status =
      snapshot.completed ? (snapshot.success ? "Success" : "Failed")
                         : (snapshot.active ? "Running" : "Idle");
  const Color status_color =
      snapshot.completed ? (snapshot.success ? Color::GreenLight : Color::RedLight)
                         : (snapshot.active ? Color::YellowLight
                                            : Color::GrayLight);

  Element bar = gauge(static_cast<float>(snapshot.progress)) | flex;
  if (snapshot.progress < 0.3) {
    bar = bar | color(Color::RedLight);
  } else if (snapshot.progress < 0.7) {
    bar = bar | color(Color::YellowLight);
  } else {
    bar = bar | color(Color::GreenLight);
  }

  const bool bounded = snapshot.total > 0;
  const std::string cycles = format_count(snapshot.current) +
      (bounded ? "/" + format_count(snapshot.total) : "");
  const std::string elapsed = format_time_mmss(snapshot.elapsed_seconds) +
      (bounded ? "<" + format_time_mmss(snapshot.remaining_seconds) : "");

  return window(text(" Simulation Progress ") | bold | color(Color::GreenLight),
                vbox({
                    hbox({text(status) | bold | color(status_color), filler(),
                          text("Cycles " + cycles)}),
                    hbox({text(format_speed_string(snapshot.speed)), filler(),
                          text("Avg " + format_speed_string(snapshot.avg_speed))}),
                    hbox({text(elapsed), filler(),
                          bounded ? text(std::to_string(static_cast<int>(
                                        snapshot.progress * 100.0)) + "%")
                                  : text("")}),
                    bounded ? bar : text(""),
                })) |
         size(ftxui::HEIGHT, ftxui::EQUAL, 6);
}

Element metric_line(const std::string& label, const std::string& value,
                    const std::string& rate = "") {
  using namespace ftxui;
  return hbox({
      text(label) | dim | size(WIDTH, EQUAL, 11),
      text(value) | bold | flex,
      rate.empty() ? text("") : text(rate) | color(Color::CyanLight),
  });
}

Element utilization_bar(const std::string& label, double utilization,
                        ftxui::Color color_value) {
  using namespace ftxui;
  const double clamped = std::clamp(utilization, 0.0, 1.0);
  return dbox({
             gauge(static_cast<float>(clamped)) | color(color_value) | flex,
             hbox({
                 text(" " + label) | bold,
                 filler(),
                 text(format_percent(clamped) + " ") | bold,
             }) |
                 flex,
         }) |
         size(HEIGHT, EQUAL, 1);
}

std::string format_compact_percent(double value) {
  char buffer[16];
  snprintf(buffer, sizeof(buffer), "%.0f%%", value * 100.0);
  return buffer;
}

Element compact_utilization_bar(const std::string& label, double utilization,
                                ftxui::Color color_value) {
  using namespace ftxui;
  const double clamped = std::clamp(utilization, 0.0, 1.0);
  return dbox({
      gauge(static_cast<float>(clamped)) | color(color_value) | flex,
      text(label + format_compact_percent(clamped)) | bold | center,
  });
}

Element render_uram_bank_chart(const PerfCoreCounters& delta,
                               uint64_t delta_cycles, int panel_width) {
  using namespace ftxui;

  constexpr size_t kBanksPerRow = 4;
  const int chart_width = std::max(48, panel_width - 4);
  const int bank_width =
      std::max(12, (chart_width - static_cast<int>(kBanksPerRow - 1)) /
                       static_cast<int>(kBanksPerRow));
  const uint64_t uram_read_total = perf_uram_read_total(delta);
  const uint64_t uram_write_total = perf_uram_write_total(delta);
  const double read_utilization =
      delta_cycles > 0 && PERF_URAM_BANK_COUNT > 0
          ? static_cast<double>(uram_read_total) /
                (static_cast<double>(delta_cycles) * PERF_URAM_BANK_COUNT)
          : 0.0;
  const double write_utilization =
      delta_cycles > 0 && PERF_URAM_BANK_COUNT > 0
          ? static_cast<double>(uram_write_total) /
                (static_cast<double>(delta_cycles) * PERF_URAM_BANK_COUNT)
          : 0.0;

  Elements rows;
  for (size_t base = 0; base < PERF_URAM_BANK_COUNT; base += kBanksPerRow) {
    Elements columns;
    for (size_t i = 0; i < kBanksPerRow && base + i < PERF_URAM_BANK_COUNT; ++i) {
      const size_t bank = base + i;
      const double read_occupancy =
          delta_cycles > 0
              ? std::min(1.0, static_cast<double>(delta.uram_bank_read[bank]) /
                                    static_cast<double>(delta_cycles))
              : 0.0;
      const double write_occupancy =
          delta_cycles > 0
              ? std::min(1.0, static_cast<double>(delta.uram_bank_write[bank]) /
                                    static_cast<double>(delta_cycles))
              : 0.0;
      char label[8];
      snprintf(label, sizeof(label), "B%02zu", bank);
      columns.push_back(
          hbox({text(label) | dim | size(WIDTH, EQUAL, 4),
                compact_utilization_bar("R", read_occupancy,
                                        Color::CyanLight) |
                    flex,
                compact_utilization_bar("W", write_occupancy,
                                        Color::MagentaLight) |
                    flex}) |
          size(WIDTH, EQUAL, bank_width));
    }
    rows.push_back(hbox(std::move(columns)));
  }

  return vbox({
      hbox({
          text("URAM Bank Occupancy") | bold | color(Color::YellowLight),
          filler(),
          text("R") | color(Color::CyanLight) | bold,
          text("/"),
          text("W") | color(Color::MagentaLight) | bold,
      }),
      utilization_bar("URAM R Util", read_utilization, Color::CyanLight),
      utilization_bar("URAM W Util", write_utilization, Color::MagentaLight),
      vbox(std::move(rows)),
  });
}

Element render_vec_group_window(const PerfCoreCounters& delta,
                                uint64_t delta_cycles, size_t group) {
  const auto& events = delta.vec_group[group];
  const auto fraction = [delta_cycles](uint64_t cycles) {
    return delta_cycles > 0
               ? static_cast<double>(cycles) / static_cast<double>(delta_cycles)
               : 0.0;
  };

  char ipc[16];
  snprintf(ipc, sizeof(ipc), "%.3f", fraction(events[PERF_VEC_ISSUE]));
  constexpr std::array<const char*, 7> kAluLabels = {"MUX", "FP",  "MUL", "INT",
                                                     "SFU", "CVT", "ERU"};
  size_t top_alu = 0;
  for (size_t alu = 1; alu < kAluLabels.size(); ++alu) {
    if (events[PERF_VEC_ALU_MUX_MIN_MAX + alu] >
        events[PERF_VEC_ALU_MUX_MIN_MAX + top_alu]) {
      top_alu = alu;
    }
  }
  const uint64_t top_alu_cycles = events[PERF_VEC_ALU_MUX_MIN_MAX + top_alu];
  const std::string detail =
      "RF" + format_compact_percent(fraction(events[PERF_VEC_RF_WAIT])) + " A" +
      format_compact_percent(fraction(events[PERF_VEC_ALU_CONFLICT])) +
      (top_alu_cycles == 0
           ? ""
           : "(" + std::string(kAluLabels[top_alu]) +
                 format_compact_percent(fraction(top_alu_cycles)) + ")") +
      " D" +
      format_compact_percent(fraction(events[PERF_VEC_SOURCE_DEPENDENCY]));
  return metric_line("Vec G" + std::to_string(group) + " IPC", ipc, detail);
}

Element render_perf_core_panel(size_t core_id, const PerfSnapshot& snapshot,
                               int panel_width) {
  using namespace ftxui;

  const auto& total = snapshot.cores[core_id];
  const auto& delta = snapshot.delta[core_id];
  const uint64_t uram_total = perf_uram_total(total);
  const double ipc = snapshot.delta_cycles > 0
                         ? static_cast<double>(delta.committed_instr) /
                               static_cast<double>(snapshot.delta_cycles)
                         : 0.0;
  const double dma_read_bandwidth = requests_to_gb_per_second(
      delta.dma_read_complete, 64, snapshot.delta_time_ps);
  const double dma_write_bandwidth = requests_to_gb_per_second(
      delta.dma_write_complete, 64, snapshot.delta_time_ps);
  const double axi_slave_read_bandwidth = requests_to_gb_per_second(
      delta.axi_slave_read_beats, PERF_AXI_SLAVE_BYTES_PER_BEAT,
      snapshot.delta_time_ps);
  const double axi_slave_write_bandwidth = requests_to_gb_per_second(
      delta.axi_slave_write_beats, PERF_AXI_SLAVE_BYTES_PER_BEAT,
      snapshot.delta_time_ps);
  const double matmul_utilization =
      snapshot.delta_cycles > 0
          ? static_cast<double>(delta.matmul_exec) /
                static_cast<double>(snapshot.delta_cycles)
          : 0.0;
  const double matmul_flops =
      matmul_to_flops(delta.matmul_exec, snapshot.delta_time_ps);

  char ipc_buffer[32];
  snprintf(ipc_buffer, sizeof(ipc_buffer), "%.3f", ipc);

  const std::string title =
      " Core " + std::to_string(core_id) + " Performance ";
  Elements vec_groups;
  for (size_t group = 0; group < SIM_VEC_GROUP_COUNT; ++group)
    vec_groups.push_back(render_vec_group_window(delta, snapshot.delta_cycles, group));
  return window(
             text(title) | bold | color(Color::GreenLight),
             vbox({
	                 hbox({
	                     text("Window: ") | dim,
	                     text(std::to_string(snapshot.delta_cycles) + " cyc"),
	                     text(" / ") | dim,
	                     text(format_hardware_time(snapshot.delta_time_ps)),
	                     filler(),
	                     text(fmt::format("{:.3f} MHz", core_frequency_mhz())) |
	                         color(Color::YellowLight),
	                 }),
	                 separator(),
	                 metric_line("IPC", ipc_buffer),
	                 vbox(std::move(vec_groups)),
	                 metric_line("DMA R BW", format_gb_per_second(dma_read_bandwidth),
	                             "req " + format_count(delta.dma_read_complete)),
	                 metric_line("DMA W BW", format_gb_per_second(dma_write_bandwidth),
	                             "req " + format_count(delta.dma_write_complete)),
	                 metric_line(
	                     "AXI S R BW",
	                     format_gb_per_second(axi_slave_read_bandwidth),
	                     "window " + format_count(delta.axi_slave_read_beats) +
	                         " beats"),
	                 metric_line(
	                     "AXI S W BW",
	                     format_gb_per_second(axi_slave_write_bandwidth),
	                     "window " + format_count(delta.axi_slave_write_beats) +
	                         " beats"),
	                 metric_line("Mat util", format_percent(matmul_utilization),
	                             "exec " + format_count(delta.matmul_exec)),
	                 metric_line("Mat perf", format_flops(matmul_flops),
	                             std::to_string(kFlopsPerMatmul) + "F/op"),
	                 separator(),
	                 metric_line("Scalar insn", format_count(total.committed_instr)),
	                 metric_line("DMA total", format_count(perf_dma_total(total)),
	                             "R " + format_count(total.dma_read_complete) +
	                                 " W " +
	                                 format_count(total.dma_write_complete)),
	                 metric_line("URAM total", format_count(uram_total)),
	                 metric_line("Mat total", format_count(total.matmul_exec)),
	                 separator(),
	                 render_uram_bank_chart(delta, snapshot.delta_cycles,
	                                        panel_width) |
	                     flex,
	             }) |
                 flex) |
         flex;
}

Element render_cluster_axi_panel(const PerfSnapshot& snapshot) {
  using namespace ftxui;

  Elements ports;
  for (size_t port = 0; port < PERF_AXI_MASTER_PORT_COUNT; ++port) {
    const uint64_t read_beats =
        snapshot.cluster_delta.axi_master_read_beats[port];
    const uint64_t write_beats =
        snapshot.cluster_delta.axi_master_write_beats[port];
    ports.push_back(
        window(text(" AXI Master " + std::to_string(port) + " ") | bold |
                   color(Color::YellowLight),
               vbox({
                   metric_line(
                       "Read BW",
                       format_gb_per_second(requests_to_gb_per_second(
                           read_beats, PERF_AXI_MASTER_BYTES_PER_BEAT,
                           snapshot.delta_time_ps)),
                       "window " + format_count(read_beats) + " beats"),
                   metric_line(
                       "Write BW",
                       format_gb_per_second(requests_to_gb_per_second(
                           write_beats, PERF_AXI_MASTER_BYTES_PER_BEAT,
                           snapshot.delta_time_ps)),
                       "window " + format_count(write_beats) + " beats"),
               })) |
        flex);
  }
  return hbox(std::move(ports));
}

Element render_perf_panel(int width) {
  using namespace ftxui;

  const PerfSnapshot snapshot = get_perf_snapshot_for_render();
  const int columns = PERF_CORE_COUNT == 1 ? 1 : 2;
  const int core_panel_width = std::max(24, (width - 2) / columns);
  Elements core_rows;
  for (int base = 0; base < PERF_CORE_COUNT; base += columns) {
    Elements row;
    for (int core = base; core < std::min(base + columns, PERF_CORE_COUNT); ++core)
      row.push_back(render_perf_core_panel(core, snapshot, core_panel_width));
    core_rows.push_back(hbox(std::move(row)) | flex);
  }
  return window(
             text(" Performance Counters ") | bold | color(Color::MagentaLight),
             vbox({
                 hbox({
                     text("Profile interval: ") | dim,
                     text(std::to_string(snapshot.refresh_cycles) + " cyc"),
                     text(" / ") | dim,
                     text(std::to_string(snapshot.refresh_ms) + " ms"),
                     filler(),
                     text("refresh on both limits") | dim,
                 }),
                 separator(),
                 render_cluster_axi_panel(snapshot),
                 vbox(std::move(core_rows)) | flex,
             }) |
                 flex) |
         flex;
}

void add_to_history(const char* command) {
  if (command[0] == '\0' || command[0] == '\n') {
    return;
  }

  if (history.count > 0 &&
      strcmp(history.commands[history.count - 1], command) == 0) {
    history.current = history.count;
    return;
  }

  if (history.count >= MAX_HISTORY_SIZE) {
    for (int i = 1; i < MAX_HISTORY_SIZE; i++) {
      strcpy(history.commands[i - 1], history.commands[i]);
    }
    history.count--;
  }

  strncpy(history.commands[history.count], command, MAX_LINE_LENGTH - 1);
  history.commands[history.count][MAX_LINE_LENGTH - 1] = '\0';
  history.count++;
  history.current = history.count;
}

bool parse_number(const char* str, uint64_t* result) {
  char* endptr = nullptr;
  uint64_t num = strtoull(str, &endptr, 10);

  if (endptr == str) {
    return false;
  }

  if (endptr[0] == 'k' || endptr[0] == 'K') {
    num *= 1000;
  }

  *result = num;
  return true;
}

void run_next_cycle_abstract(uint64_t n) {
  append_debug_line("执行 run_next_cycle(" + std::to_string(n) + ")");
  run_next_cycle(n, true);
}

void dump_waveform_abstract() {
  append_debug_line("执行 dump_waveform()");
  dump_waveform();
}

void set_profile_interval(uint64_t cycles, uint64_t milliseconds) {
  if (cycles == 0 || milliseconds == 0) {
    append_debug_line("错误：profile 间隔必须大于 0");
    return;
  }

  {
    std::lock_guard<std::mutex> lock(perf_mutex);
    perf_refresh_cycles = cycles;
    perf_refresh_ms = milliseconds;
    perf_visible_snapshot.cores = perf_counters;
    perf_visible_snapshot.cluster = perf_cluster_counters;
    perf_visible_snapshot.delta = {};
    perf_visible_snapshot.cluster_delta = {};
    perf_visible_snapshot.cycle = perf_cycle.load();
    perf_visible_snapshot.uncore_cycles = perf_uncore_cycles;
    perf_visible_snapshot.time_ps = perf_time_ps;
    perf_visible_snapshot.delta_cycles = 0;
    perf_visible_snapshot.delta_uncore_cycles = 0;
    perf_visible_snapshot.delta_time_ps = 0;
    perf_visible_snapshot.refresh_cycles = cycles;
    perf_visible_snapshot.refresh_ms = milliseconds;
    perf_visible_snapshot.elapsed_seconds = 0.0;
    perf_visible_snapshot.valid = true;
    perf_last_publish_cycle = perf_visible_snapshot.cycle;
    perf_last_publish_time = std::chrono::steady_clock::now();
  }

  append_debug_line("Profile 间隔设置为 " + std::to_string(cycles) +
                    " cycles / " + std::to_string(milliseconds) + " ms");
}

PerfSnapshot capture_perf_totals() {
  std::lock_guard<std::mutex> lock(perf_mutex);
  PerfSnapshot result;
  result.cores = perf_counters;
  result.cluster = perf_cluster_counters;
  result.cycle = perf_cycle.load();
  result.uncore_cycles = perf_uncore_cycles;
  result.time_ps = perf_time_ps;
  return result;
}

void print_pcu_window(const PerfSnapshot& window) {
  const uint64_t cycles = window.delta_cycles;
  const uint64_t time_ps = window.delta_time_ps;
  append_debug_line("PCU window: " + std::to_string(window.cycle - cycles) + ".." +
      std::to_string(window.cycle) + ", " + std::to_string(cycles) +
      " core cycles, " + std::to_string(window.delta_uncore_cycles) +
      " uncore cycles / " + format_hardware_time(time_ps) + ", wall " +
      std::to_string(window.elapsed_seconds) + " s");
  if (!cycles) {
    append_debug_line("PCU: 尚无采样周期；使用 pcu 10k 或 pcu 10us 收集新窗口");
    return;
  }
  for (size_t port = 0; port < PERF_AXI_MASTER_PORT_COUNT; ++port) {
    const auto read = window.cluster_delta.axi_master_read_beats[port];
    const auto write = window.cluster_delta.axi_master_write_beats[port];
    append_debug_line("AXI Master " + std::to_string(port) +
        ": R=" + std::to_string(read) + " beats " + format_gb_per_second(requests_to_gb_per_second(read, PERF_AXI_MASTER_BYTES_PER_BEAT, time_ps)) +
        "; W=" + std::to_string(write) + " beats " + format_gb_per_second(requests_to_gb_per_second(write, PERF_AXI_MASTER_BYTES_PER_BEAT, time_ps)));
  }
  for (size_t core = 0; core < PERF_CORE_COUNT; ++core) {
    const auto& d = window.delta[core];
    const auto committed = d.committed_instr;
    const auto mat = d.matmul_exec;
    const auto dma_read = d.dma_read_complete;
    const auto dma_write = d.dma_write_complete;
    append_debug_line("Core " + std::to_string(core) + ": committed=" + std::to_string(committed) +
        ", IPC=" + std::to_string(static_cast<double>(committed) / cycles) +
        ", MAT=" + std::to_string(mat) + " (" + format_percent(static_cast<double>(mat) / cycles) + ")");
    append_debug_line("  DMA: R=" + std::to_string(dma_read) + " " + format_gb_per_second(requests_to_gb_per_second(dma_read, 64, time_ps)) +
        "; W=" + std::to_string(dma_write) + " " + format_gb_per_second(requests_to_gb_per_second(dma_write, 64, time_ps)));
    const auto axi_read = d.axi_slave_read_beats;
    const auto axi_write = d.axi_slave_write_beats;
    append_debug_line("  AXI Slave: R=" + std::to_string(axi_read) + " beats " + format_gb_per_second(requests_to_gb_per_second(axi_read, PERF_AXI_SLAVE_BYTES_PER_BEAT, time_ps)) +
        "; W=" + std::to_string(axi_write) + " beats " + format_gb_per_second(requests_to_gb_per_second(axi_write, PERF_AXI_SLAVE_BYTES_PER_BEAT, time_ps)));
    constexpr std::array<const char*, PERF_VEC_GROUP_EVENT_COUNT> names = {
        "issue", "idle", "fetch_wait", "source_dependency", "destination_queue",
        "variable_id", "rf_wait", "alu_conflict", "lsu_credit", "lsu_data",
        "shuffle_data", "scalar", "writeback", "other", "alu_mux", "alu_fp",
        "alu_mul", "alu_int", "alu_sfu", "alu_convert", "alu_eru"};
    for (size_t group = 0; group < SIM_VEC_GROUP_COUNT; ++group) {
      std::string line = "  Vec G" + std::to_string(group) + ":";
      for (size_t event = 0; event < PERF_VEC_GROUP_EVENT_COUNT; ++event)
        line += " " + std::string(names[event]) + "=" + std::to_string(d.vec_group[group][event]);
      append_debug_line(line);
    }
    for (size_t bank = 0; bank < PERF_URAM_BANK_COUNT; ++bank) {
      const auto read = d.uram_bank_read[bank];
      const auto write = d.uram_bank_write[bank];
      append_debug_line("  URAM B" + std::to_string(bank) + ": R=" + std::to_string(read) +
          " (" + format_percent(static_cast<double>(read) / cycles) + "); W=" + std::to_string(write) +
          " (" + format_percent(static_cast<double>(write) / cycles) + ")");
    }
  }
}

void pcu_command(const std::string& argument) {
  static std::optional<PerfSnapshot> latest;
  if (argument.empty()) {
    print_pcu_window(latest ? *latest : get_perf_snapshot_for_render());
    return;
  }
  char* end;
  errno = 0;
  const long double count = std::strtold(argument.c_str(), &end);
  const std::string_view suffix(end);
  long double cycles = count;
  if (suffix == "k" || suffix == "K") cycles *= 1000;
  else if (suffix == "ns") cycles *= 1000.0L / (2 * core_half_period_ps.load());
  else if (suffix == "us") cycles *= 1'000'000.0L / (2 * core_half_period_ps.load());
  else if (suffix == "ms") cycles *= 1'000'000'000.0L / (2 * core_half_period_ps.load());
  else if (!suffix.empty()) cycles = 0;
  if (errno || end == argument.c_str() || !std::isfinite(cycles) || cycles <= 0 ||
      std::ceil(cycles) >= static_cast<long double>(UINT64_MAX)) {
    append_debug_line("PCU: 无效窗口；使用 pcu 10k 或 pcu 10us (ns/us/ms 为仿真时间)");
    return;
  }
  const auto before = capture_perf_totals();
  const auto started = std::chrono::steady_clock::now();
  run_next_cycle(static_cast<uint64_t>(std::ceil(cycles)), true);
  const auto after = capture_perf_totals();
  latest = perf_interval(before, after);
  latest->elapsed_seconds = std::chrono::duration<double>(std::chrono::steady_clock::now() - started).count();
  print_pcu_window(*latest);
}

void process_command(const char* command) {
  while (isspace((unsigned char)*command)) {
    command++;
  }

  if (*command == '\0' || *command == '#') {
    return;
  }
  const auto full_command = trim_copy(command);
  if (full_command == "v" || full_command == "version") {
    cli_debug_message(sim::version().c_str());
    return;
  }
  if (strncmp(command, "pcu", 3) == 0 &&
      (command[3] == '\0' || isspace(static_cast<unsigned char>(command[3])))) {
    pcu_command(trim_copy(command + 3));
    return;
  }

  switch (command[0]) {
    case 'n': {
      const char* arg = command[1] == 'd' ? command + 2 : command + 1;

      while (isspace((unsigned char)*arg)) {
        arg++;
      }

      if (*arg == '\0') {
        append_debug_line("错误：n 命令需要参数");
        return;
      }

      uint64_t n = 0;
      if (parse_number(arg, &n)) {
        run_next_cycle_abstract(n);
      } else {
        append_debug_line(std::string("错误：无效的数字参数 '") + arg + "'");
      }
      if (command[1] == 'd') {
        dump_waveform_abstract();
      }
      break;
    }

    case 'f': {
      const char* arg = command + 2;

      while (isspace((unsigned char)*arg)) {
        arg++;
      }

      if (*arg == '\0') {
        append_debug_line("错误：f 命令需要参数");
        return;
      }

      uint64_t n = 0;
      if (parse_number(arg, &n) && n > 0) {
        if (command[1] == 'n') {
          if (n > 500'000) {
            append_debug_line("错误：core 频率超过 1 ps 仿真精度可表示的范围");
            return;
          }
          const auto half_period = std::llround(500'000.0 / n);
          core_half_period_ps = half_period;
          char buffer[128];
          snprintf(buffer, sizeof(buffer),
                   "core 频率 %.3f MHz (周期 %lld ps)，core 与 uncore 共用时钟",
                   core_frequency_mhz(), 2 * half_period);
          append_debug_line(buffer);
        } else if (command[1] == 'd') {
          dram_freq = (double)n;
          dram_cycle = 2000.f / dram_freq;
          char buffer[128];
          snprintf(buffer, sizeof(buffer),
                   "调整 DRAM 数据速率为 %lfMT/s (CK %lfMHz，"
                   "周期长 %0.4lf ns)",
                   dram_freq, dram_freq / 2.0, dram_cycle);
          append_debug_line(buffer);
        } else {
          append_debug_line("错误：f[d/n] 命令需要制定目标 [d/n]");
        }
      } else {
        append_debug_line(std::string("错误：无效的数字参数 '") + arg + "'");
      }
      break;
    }

    case 'p': {
      const char* arg = command + 1;
      if (strncmp(command, "profile", 7) == 0) {
        arg = command + 7;
      }

      while (isspace((unsigned char)*arg)) {
        arg++;
      }

      uint64_t cycles = 0;
      if (!parse_number(arg, &cycles)) {
        append_debug_line("错误：profile 命令需要周期数参数");
        return;
      }

      while (*arg && !isspace((unsigned char)*arg)) {
        arg++;
      }
      while (isspace((unsigned char)*arg)) {
        arg++;
      }

      uint64_t milliseconds = 0;
      if (!parse_number(arg, &milliseconds)) {
        append_debug_line("错误：profile 命令需要毫秒数参数");
        return;
      }

      set_profile_interval(cycles, milliseconds);
      break;
    }

    case 'c': {
      run_continuous(true);
      break;
    }

    case 'd':
      dump_waveform_abstract();
      break;

    case 't':
#if VM_TRACE
      enable_waveform = !enable_waveform;
      append_debug_line(std::string("硬件波形记录已") +
                        (enable_waveform ? "开启" : "关闭"));
#else
      append_debug_line("波形记录功能未启用（请重新编译以支持波形记录）");
#endif
      break;

    default:
      append_debug_line(std::string("错误：未知命令 '") + command[0] + "'");
      append_multiline_debug(kHelpText);
      break;
  }
}

void enqueue_command(const std::string& command) {
  {
    std::lock_guard<std::mutex> lock(command_mutex);
    command_queue.push(command);
  }
  command_cv.notify_one();
}

void command_worker_entry() {
  while (!command_worker_done.load()) {
    std::string command;
    {
      std::unique_lock<std::mutex> lock(command_mutex);
      command_cv.wait(lock, [] {
        return command_worker_done.load() || !command_queue.empty();
      });
      if (command_worker_done.load() && command_queue.empty()) {
        break;
      }
      command = command_queue.front();
      command_queue.pop();
    }

    command_running = true;
    process_command(command.c_str());
    command_running = false;
    request_redraw();
  }
}

void install_tui_log_sink() {
  if (tui_log_sink) {
    return;
  }

  tui_log_sink = std::make_shared<spdlog::sinks::callback_sink_mt>(
      [](const spdlog::details::log_msg& msg) {
        std::string payload(msg.payload.data(), msg.payload.size());
        if (msg.logger_name.size()) {
          payload = "[" +
                    std::string(msg.logger_name.data(), msg.logger_name.size()) +
                    "] " + payload;
        }
        append_debug_line(payload);
      });

  log_sink_backups.clear();
  spdlog::apply_all([](std::shared_ptr<spdlog::logger> logger) {
    auto& sinks = logger->sinks();
    log_sink_backups.push_back({logger, sinks});
    sinks.clear();
    sinks.push_back(tui_log_sink);
  });
}

void restore_log_sinks() {
  for (auto& backup : log_sink_backups) {
    if (auto logger = backup.logger.lock()) {
      logger->sinks() = std::move(backup.sinks);
    }
  }
  log_sink_backups.clear();
  tui_log_sink.reset();
}

}  // namespace

extern "C" void npu_pmu_event(int core_id, int event_id, char increment) {
  if (core_id < 0 || event_id < 0) {
    return;
  }

  std::lock_guard<std::mutex> lock(perf_mutex);
  record_perf_increment(static_cast<uint32_t>(core_id),
                        static_cast<uint32_t>(event_id),
                        static_cast<uint8_t>(increment));
}

extern "C" void npu_pmu_reset() {
  std::lock_guard<std::mutex> lock(perf_mutex);
  perf_counters = {};
  perf_cluster_counters = {};
  perf_visible_snapshot = {};
  perf_last_publish_cycle = perf_cycle.load();
  perf_last_publish_time = std::chrono::steady_clock::now();
}

pid_t start_surfer_process(char* filename) {
  static pid_t child_pid = 0;

  if (child_pid > 0) {
    // if (kill(child_pid, 0) == 0) {
    //   if (kill(child_pid, SIGTERM) == 0) {
    //     for (int i = 0; i < 50; ++i) {
    //       if (kill(child_pid, 0) == -1) {
    //         break;
    //       }
    //       usleep(100000);
    //     }

    //     if (kill(child_pid, 0) == 0) {
    //       kill(child_pid, SIGKILL);
    //     }
    //   }
    // }
    return child_pid;
  }

  int output_pipe[2];
  if (pipe(output_pipe) != 0) {
    append_debug_line("surver: failed to create output pipe");
    return -1;
  }
  fcntl(output_pipe[0], F_SETFD, FD_CLOEXEC);
  fcntl(output_pipe[1], F_SETFD, FD_CLOEXEC);

  pid_t pid = fork();

  if (pid == -1) {
    close(output_pipe[0]);
    close(output_pipe[1]);
    return -1;
  } else if (pid == 0) {
    close(output_pipe[0]);
    int devnull = open("/dev/null", O_RDONLY);
    if (devnull < 0) {
      perror("open /dev/null");
      _exit(EXIT_FAILURE);
    }
    dup2(devnull, STDIN_FILENO);
    close(devnull);
    dup2(output_pipe[1], STDOUT_FILENO);
    dup2(output_pipe[1], STDERR_FILENO);
    close(output_pipe[1]);
    prctl(PR_SET_PDEATHSIG, SIGHUP);
    execlp("surver", "surver", filename, "--port", "4000", "--token",
           "00000000", NULL);
    perror("execlp surver");
    // Leave the parent's trace files intact if the viewer cannot start.
    _exit(EXIT_FAILURE);
  } else {
    close(output_pipe[1]);
    child_pid = pid;
    std::thread([fd = output_pipe[0]] {
      append_prefixed_pipe_output(fd, "[surver] ");
      close(fd);
    }).detach();
    signal(SIGCHLD, SIG_IGN);
    return pid;
  }
}

void cli_debug_message(const char* message) {
  if (message) {
    append_multiline_debug(message);
  }
}

void cli_debug_uart_char(char ch) {
  if (!output_started) {
    putchar(ch);
    fflush(stdout);
    return;
  }

  {
    std::lock_guard<std::mutex> lock(debug_mutex);
    if (ch == '\n' || ch == '\r') {
      if (!uart_line.empty()) {
        append_buffered_line_locked(add_cycle_prefix("UART: " + uart_line));
        uart_line.clear();
      }
    } else {
      uart_line.push_back(ch);
      if (uart_line.size() >= 160) {
        append_buffered_line_locked(add_cycle_prefix("UART: " + uart_line));
        uart_line.clear();
      }
    }
  }
  request_redraw();
}

void cli_perf_note_cycle(uint64_t core_cycles, uint64_t uncore_cycles,
                         uint64_t time_ps) {
  std::lock_guard<std::mutex> lock(perf_mutex);
  perf_cycle = core_cycles;
  perf_uncore_cycles = uncore_cycles;
  perf_time_ps = time_ps;
}

int cli_main(std::function<void()> initialize, std::function<void()> finalize) {
  using namespace ftxui;
  std::atomic_bool initializing{static_cast<bool>(initialize)};
  std::atomic_bool first_frame{false};
  std::exception_ptr startup_error;

  const bool debug_log_opened = debug_log_file.is_open();
  append_multiline_debug(
      "=================== RVTNG CLI Shell ===================\n"
      "输入 'quit' 或 'exit' 退出 Shell\n"
      "输入 'h' 或 'help' 显示帮助信息\n"
      "使用 ↑/↓ 键浏览历史命令\n"
      "使用 PageUp/PageDown、Home/End 或鼠标滚轮浏览日志");
  append_debug_line(debug_log_opened
                        ? std::string("日志同步写入 ") + kDebugLogPath
                        : std::string("警告：无法打开日志文件 ") +
                              kDebugLogPath);

  std::string input;
  InputOption input_option;
  input_option.content = &input;
  input_option.placeholder = "输入命令，例如 n 1000 / nd 10k / help";
  input_option.multiline = false;
  input_option.transform = [](InputState state) {
    Element element = state.element | flex;
    if (state.is_placeholder) {
      element |= dim;
    }
    if (state.focused) {
      element |= color(Color::White);
    } else {
      element |= color(Color::GrayLight);
    }
    return element | size(HEIGHT, EQUAL, 1);
  };
  input_option.on_enter = [&] {
    const std::string command = trim_copy(input);
    input.clear();
    history.current = history.count;

    if (command.empty()) {
      return;
    }

    append_debug_line("➜ " + command);
    add_to_history(command.c_str());

    if (command == "quit" || command == "exit" || command == "q") {
      append_debug_line("RVT CLI退出");
      exit_active_screen();
      return;
    }

    if (command == "h" || command == "help") {
      append_multiline_debug(kHelpText);
      return;
    }

    if (initializing) {
      append_debug_line("启动中，请等待固件就绪后执行仿真命令；quit 可退出");
      return;
    }

    enqueue_command(command);
  };

  auto input_component = Input(input_option);
  input_component |= CatchEvent([&](Event event) {
    if (event == Event::Custom) {
      redraw_pending = false;
      return false;
    }

    if (handle_debug_scroll(event)) {
      return true;
    }

    if (event == Event::ArrowUp) {
      if (history.count > 0) {
        if (history.current > 0) {
          history.current--;
        }
        input = history.commands[history.current];
      }
      return true;
    }

    if (event == Event::ArrowDown) {
      if (history.count > 0) {
        if (history.current < history.count - 1) {
          history.current++;
          input = history.commands[history.current];
        } else {
          history.current = history.count;
          input.clear();
        }
      }
      return true;
    }

    if (event == Event::CtrlC) {
      append_debug_line("SIGINT: 请求停止当前仿真");
      extern std::atomic<uint32_t> stopFlag;
      stopFlag += 2;
      return true;
    }

    return false;
  });

  auto renderer = Renderer(input_component, [&] {
    first_frame = true;
    const std::string run_state =
        initializing.load() ? "启动中" :
        command_running.load() ? "命令执行中" : "等待命令";
    const int content_width = std::max(88, Terminal::Size().dimx - 2);
    const int left_width = std::max(29, content_width / 3);
    const int right_width = content_width - left_width;
    Element left_panel =
        vbox({
            render_debug_panel(),
            render_progress_panel(),
            window(text(" Command ") | bold | color(Color::YellowLight),
                   hbox({
                       text("➜ ") | color(Color::GreenLight) | bold,
                       input_component->Render() | flex,
                       text("  " + run_state) | dim,
                   }) | size(HEIGHT, EQUAL, 1)),
        }) |
        size(WIDTH, EQUAL, left_width) | flex;
    Element right_panel =
        render_perf_panel(right_width) | size(WIDTH, EQUAL, right_width) |
        flex;
    return hbox({
               left_panel,
               right_panel,
           }) |
           borderHeavy;
  });

  auto screen = App::Fullscreen();
  screen.ForceHandleCtrlC(false);
  set_active_screen(&screen);

  command_worker_done = false;
  std::thread worker([&] {
    // Let the UI render before initializing the model or booting firmware.
    while (!first_frame && !command_worker_done)
      std::this_thread::sleep_for(std::chrono::milliseconds(5));
    if (command_worker_done) return;
    try {
      if (initialize) initialize();
      initializing = false;
      request_redraw();
      if (!command_worker_done) command_worker_entry();
    } catch (...) {
      startup_error = std::current_exception();
    }
    // Verilator and DPI state belong to this model worker, including the
    // final firmware RPCs that advance RTL during shutdown.
    try {
      if (finalize) finalize();
    } catch (...) {
      if (!startup_error) startup_error = std::current_exception();
    }
    if (startup_error) exit_active_screen();
  });
  std::atomic<bool> refresher_done{false};
  std::thread refresher([&] {
    while (!refresher_done.load()) {
      std::this_thread::sleep_for(std::chrono::milliseconds(100));
      extern std::atomic_bool termination_requested;
      if (termination_requested) exit_active_screen();
      request_redraw();
    }
  });

  screen.Loop(renderer);
  set_active_screen(nullptr);

  command_worker_done = true;
  if (initializing) {
    extern std::atomic_bool termination_requested;
    termination_requested = true;
  }
  extern std::atomic<uint32_t> stopFlag;
  stopFlag += 2;
  {
    std::lock_guard<std::mutex> lock(command_mutex);
    std::queue<std::string> empty;
    command_queue.swap(empty);
  }
  command_cv.notify_all();
  if (worker.joinable()) {
    worker.join();
  }
  refresher_done = true;
  if (refresher.joinable()) {
    refresher.join();
  }
  if (startup_error) std::rethrow_exception(startup_error);
  return 0;
}

void cli_output_begin(bool tui) {
  if (output_started) return;
  plain_output = !tui;
  open_debug_log_file();
  install_tui_log_sink();
  // Server diagnostics use C stderr; leave stdout attached to the terminal
  // because FTXUI renders there. Device printf uses the Service callback.
  int pipe_fds[2];
  if (pipe2(pipe_fds, O_CLOEXEC) != 0)
    throw std::runtime_error("Cannot create Host output pipe");
  saved_stderr = dup(STDERR_FILENO);
  if (saved_stderr < 0 || dup2(pipe_fds[1], STDERR_FILENO) < 0) {
    close(pipe_fds[0]); close(pipe_fds[1]);
    if (saved_stderr >= 0) close(saved_stderr);
    saved_stderr = -1;
    throw std::runtime_error("Cannot capture Host stderr");
  }
  fcntl(saved_stderr, F_SETFD, FD_CLOEXEC);
  close(pipe_fds[1]);
  stderr_reader = std::thread([fd = pipe_fds[0]] {
    append_prefixed_pipe_output(fd, "[host] ");
    close(fd);
  });
  output_started = true;
}

void cli_output_end() {
  if (!output_started) return;
  fflush(stderr);
  dup2(saved_stderr, STDERR_FILENO);
  close(saved_stderr);
  saved_stderr = -1;
  if (stderr_reader.joinable()) stderr_reader.join();
  restore_log_sinks();
  close_debug_log_file();
  output_started = false;
}

int cli_shell() {
  append_debug_line("Dayan CLI: h/help 显示帮助；c 连续运行；quit 或 EOF 退出");
  const bool terminal = isatty(STDIN_FILENO);
  extern std::atomic_bool termination_requested;
  extern std::atomic<uint32_t> stopFlag;
  std::string pending;
  auto execute = [&](const std::string &line) {
    const std::string command = trim_copy(line);
    if (command == "q" || command == "quit" || command == "exit") return false;
    stopFlag = 0;
    if (command == "h" || command == "help") append_multiline_debug(kHelpText);
    else if (!command.empty()) process_command(command.c_str());
    if (terminal) std::cout << "TestCluster> " << std::flush;
    return true;
  };
  if (terminal) std::cout << "TestCluster> " << std::flush;
  while (!termination_requested) {
    pollfd input{STDIN_FILENO, POLLIN, 0};
    const int status = poll(&input, 1, 100);
    if (status < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (status == 0) continue;
    char buffer[4096];
    const ssize_t count = read(STDIN_FILENO, buffer, sizeof(buffer));
    if (count < 0 && errno == EINTR) continue;
    if (count <= 0) {
      if (!pending.empty()) execute(pending);
      break;
    }
    pending.append(buffer, static_cast<size_t>(count));
    size_t newline;
    while ((newline = pending.find('\n')) != std::string::npos) {
      const std::string line = pending.substr(0, newline);
      pending.erase(0, newline + 1);
      if (!execute(line) || termination_requested) return 0;
    }
  }
  return 0;
}
