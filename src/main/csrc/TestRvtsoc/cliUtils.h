#ifndef CLI_UTILS_H
#define CLI_UTILS_H

#include <sys/types.h>

#include <atomic>
#include <cstdint>
#include <functional>

extern int enable_waveform;
extern std::atomic<uint64_t> core_half_period_ps;
inline constexpr uint64_t uncore_half_period_ps = 625;
extern double dram_cycle, dram_freq;
pid_t start_surfer_process(char *filename);
int cli_main(std::function<void()> initialize = {},
             std::function<void()> finalize = {});
int cli_shell();
void cli_output_begin(bool tui);
void cli_output_end();
void run_continuous(bool print_progress);
void cli_debug_message(const char *message);
void cli_debug_uart_char(char ch);
void cli_perf_note_cycle(uint64_t core_cycles, uint64_t uncore_cycles,
                         uint64_t time_ps);

// 需要实现的函数声明
void run_next_cycle(uint64_t n, bool print_progress);
void run_until_success(bool print_progress);
// void run_until_empty(void);
void dump_waveform(void);

#endif
