#include <laserpants/dotenv/dotenv.h>
#include <spdlog/sinks/stdout_color_sinks.h>
#include <verilated.h>

#include <chrono>
#include <csignal>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <memory>
#include <limits>

#include "VTestRvtsoc.h"
#include "cliUtils.h"
#include "configuration.h"
#include "devices/DPIAXI4.h"
#include "devices/axi4master.h"
#include "devices/ddr4.h"
#include "spdlog/spdlog.h"
#include "utils/bar.h"
#include "utils/config.h"
#if VM_TRACE_FST
#include "utils/fst_snapshot.h"
#endif
#include "utils/fuse_driver.h"
#include "utils/logger.h"
#if NPU_USE_DAYAN_BASE
#include "dayan/dayan_autotest.h"
#include "utils/socket_guard.h"
static std::unique_ptr<sim::SocketGuard> socket_guard;
extern "C" int npu_ipc_listen(const char *path, unsigned backlog) {
  return socket_guard ? socket_guard->listen_reserved(path, backlog) : -EINVAL;
}
#endif

const size_t reset_cycles = 5;
const std::filesystem::path log_path = "logs";
const std::filesystem::path fst_log_file = log_path / "TestRvtsoc.fst";

const std::string default_ddr_config =
    "../deps/RVTNG/csrc/DRAMsim3/configs/DDR4_8Gb_x8_2400.ini";
const std::string default_mount_point = "/tmp/virtual_npu";

std::shared_ptr<spdlog::logger> logger = nullptr;
std::unique_ptr<VerilatedContext> contextp = nullptr;
std::unique_ptr<VTestRvtsoc> top = nullptr;
#if VM_TRACE_FST
std::shared_ptr<FstHistoryWriter> fst_writer = nullptr;
#endif
std::unique_ptr<std::thread> fuse_thread;
// static uint64_t dump_offset;
std::atomic_bool is_shutting_down = false;
std::atomic_bool termination_requested = false;
const size_t max_cycle = 100'000'000;

const uint64_t bootrom_base = 0x10000;
const size_t bootrom_size = 0xc0;

const uint64_t boot_addr_base = 0x1000;

const uint64_t clint_base = 0x20000;
const size_t n_cores = 1;

const uint64_t dump_period = 5;

void shutdown() {
  signal(SIGSEGV, nullptr);
  logger->info("Try to Shutting down simulation...");
  is_shutting_down = true;
#if VM_TRACE
  if (fst_writer) {
    logger->info("Export Trace...");
    fst_writer->dump(contextp->time() * dump_period);
    fst_writer->snapshot(fst_log_file.c_str());
    fst_writer->close();
    fst_writer = nullptr;
  }
#endif
  if (fuse_thread && !FuseDriver::session_exited()) {
    logger->info("Try to stop fuse thread...");
    FuseDriver::session_stop();
  }
  // exit(EXIT_SUCCESS);
}

std::atomic<uint32_t> stopFlag = 0;
// ctrl-C handler
void sigint_handler(int signum) {
  if (signum == SIGTERM) {
    termination_requested = true;
    stopFlag = 2;
    return;
  }
  stopFlag += 2;
  if (signum == SIGINT && stopFlag <= 4) {
    logger->info("Caught interrupt signal {} (SIGINT), stopping simulation...",
                 signum);
    return;
  }

  logger->error("Interrupted with signal {} ({})", signum, strsignal(signum));
  shutdown();
  std::cerr << strsignal(signum) << "!" << std::endl;
  exit(signum);
}

void run_next_cycle(uint64_t n, bool print_progress) {
  static double npu_time = 0;
  static double dram_time = 0;
  unsigned long realN = n;
  for (unsigned long i = 0; i < realN;) {
#if NPU_USE_DAYAN_BASE
    dayan_autotest_service_memory();
#endif
    top->clock = 1;
    const uint64_t half_period = core_half_period_ps.load();
    npu_time += 2.0 * half_period / 1000.0;
    while (npu_time > dram_time) {
      DDR4Mod.tick();
      dram_time += dram_cycle;
    }
    top->eval();
#if VM_TRACE
    if (enable_waveform)
      fst_writer->dump(contextp->time() * dump_period);
#endif
    contextp->timeInc(1);
    top->clock = 0;
    top->eval();

#if VM_TRACE
    if (enable_waveform)
      fst_writer->dump(contextp->time() * dump_period);
#endif
    contextp->timeInc(1);

    static uint64_t cycles = 0, time_ps = 0;
    time_ps += 2 * half_period;
    ++cycles;
    cli_perf_note_cycle(cycles, cycles, time_ps);
    i++;
    if (print_progress) {
      print_progress_with_speed_multithread(i, realN, 0);
    }
    if (stopFlag || contextp->gotFinish())
      break;
  }

  if (print_progress) {
    print_progress_with_speed_multithread(realN, realN, 0);
    wait_for_render_completion();
    if (!stopFlag) {
      printf(
          "\033[42;32mVerilator: Simulator Run Next Cycle Success!\033[0m\n");
    } else {
      printf("\033[41;32mVerilator: Simulator Run Next Cycle FAILED!\033[0m\n");
    }
    stopFlag = 0;
  }
  stopFlag = 0;
}

void run_continuous(bool) {
  run_next_cycle(std::numeric_limits<uint64_t>::max(), false);
}

auto get_now() {
  return std::chrono::time_point_cast<std::chrono::milliseconds>(
             std::chrono::system_clock::now())
      .time_since_epoch()
      .count();
}

void run_until_success() {
  uint64_t current_sim_time;
  logger->info("Max cycle: {}", max_cycle);
  while ((!top->io_success) &&
         ((current_sim_time = contextp->time()) < max_cycle) && (!stopFlag)) {
    run_next_cycle(1, false);
    if ((current_sim_time & (4096 - 1)) == 0) {
      static uint64_t last_sim_time = 0;
      static auto last = get_now();
      auto now = get_now();
      if (now - last) {
        logger->info("Running: {} Hz", (current_sim_time - last_sim_time) *
                                           1000 / 2 / (now - last));
      }
      last_sim_time = current_sim_time;
      last = now;
    }
  }
  if ((current_sim_time = contextp->time()) >= max_cycle) {
    logger->info("Max cycle reached: {}", max_cycle);
  }
  stopFlag = 0;
}

void vl_fatal(const char *filename, int line, const char *func,
              const char *msg) {
  std::cerr << "Fatal error occurred at " << filename << ":" << line
            << " (function: " << func << ") - " << msg << std::endl;
  stopFlag = 2;
}

void vl_stop(const char *filename, int line, const char *func) {
  std::cerr << "stop occurred at " << filename << ":" << line
            << " (function: " << func << ")" << std::endl;
  stopFlag = 2;
}

void dump_waveform(void) {
#if VM_TRACE
  fst_writer->snapshot(fst_log_file.c_str());
  start_surfer_process((char *)fst_log_file.c_str());
#else
  logger->warn("Waveform dump is disabled. Rebuild with VM_TRACE to enable.");
#endif
}

void test_thread_entry() {
  // test Bootrom
  logger->info(
      "Read Bootrom: {}",
      spdlog::to_hex(*AXI4Master.read(bootrom_base, bootrom_size), 16));

  // load hello_multicore.bin into DRAM at 0x80000000
  {
    const std::filesystem::path bin_path = "src/software/helloworld/hello.bin";
    std::ifstream bin_file(bin_path, std::ios::binary | std::ios::ate);
    if (!bin_file) {
      logger->error("Failed to open binary: {}", bin_path.string());
      return;
    }
    auto bin_size = bin_file.tellg();
    bin_file.seekg(0);
    std::vector<uint8_t> bin_data(bin_size);
    bin_file.read(reinterpret_cast<char *>(bin_data.data()), bin_size);
    logger->info("Loading {} ({} bytes) to 0x80000000", bin_path.string(),
                 bin_data.size());
    AXI4Master.write(0x80000000, bin_data);
  }

  // test boot addr reg
  // logger->info("Read boot addr reg: {:#x}",
  //              AXI4Master.read64(boot_addr_base));
  AXI4Master.write32(boot_addr_base, 0x80000000);

  // test clint mtime
  // logger->info("Read clint msip mtime: {:#x}",
  //              AXI4Master.read64(client_base + 0xbff8));

  // test clint msip
  // for (size_t i = 0; i < n_cores; i++) {
  //   logger->debug("test clint msip hart {}: write msip", i);
  //   AXI4Master.write32(client_base + i * 4, 1);
  // }
  AXI4Master.write32(clint_base, 1);
}

int main(int argc, char **argv) {
  dotenv::init();

  const auto ddr_config_file =
      getEnvOrDefault("SIM_DRAM_CONFIG", default_ddr_config);
  const auto mount_point = std::filesystem::path(
      getEnvOrDefault("SIM_MOUNT_POINT", default_mount_point));

  logger = spdlog::stderr_color_mt("main");
  logger->set_formatter(std::move(make_sim_formatter()));
  logger->set_level(spdlog::level::info);

  std::filesystem::create_directory(log_path);
  const auto backend = getEnvOrDefault("SIM_BACKEND", "fuse");
  if (backend == "fuse") {
    std::filesystem::create_directory(mount_point);
    fuse_thread = std::make_unique<std::thread>([mount_point]() {
      const char *args[] = {"npu_fs", "-f", "-s", mount_point.c_str()};
      FuseDriver::main(sizeof(args) / sizeof(args[0]), (char **)args);
    });
  } else if (backend != "dayan") {
    logger->error("Unknown SIM_BACKEND: {}", backend);
    return EXIT_FAILURE;
  }
#if NPU_USE_DAYAN_BASE
  sim::Options dayan_options;
  if (backend == "dayan") {
    dayan_options.firmware = getEnvOrDefault("SIM_FIRMWARE",
        NPU_DAYAN_ROOT "/build/device/npu-os.elf");
    dayan_options.api = getEnvOrDefault("SIM_API_ELF",
        NPU_DAYAN_ROOT "/build/device/npu-os-api.elf");
    dayan_options.socket = getEnvOrDefault("DAYAN_SERVER_SOCKET", "/tmp/dayan-server.sock");
    socket_guard = std::make_unique<sim::SocketGuard>(dayan_options.socket);
  }
#else
  if (backend == "dayan") {
    logger->error("Embedded Dayan requires ENABLE_DAYAN");
    return EXIT_FAILURE;
  }
#endif

  signal(SIGINT, sigint_handler);
  signal(SIGTERM, sigint_handler);
  signal(SIGABRT, sigint_handler);
  signal(SIGSEGV, sigint_handler);

  // axi4 master dpi
  AXI4Master.init();
  // dramsim3
  logger->info("DRAMSim3 Config File: {}", ddr_config_file);
  auto ddr_config = dramsim3::Config(ddr_config_file, log_path);
  // DPIAXI4InitMem(ddr_config);
  DDR4Mod.init(ddr_config, backend == "dayan");

  // init_ram("/dev/zero", DEFAULT_EMU_RAM_SIZE);

  // verilator
  // Verilated::mkdir(log_path.c_str());
  contextp = std::unique_ptr<VerilatedContext>(new VerilatedContext);

  contextp->debug(0);
  contextp->randReset(2);
  contextp->traceEverOn(true);
  contextp->commandArgs(argc, argv);

  top = std::unique_ptr<VTestRvtsoc>(new VTestRvtsoc{contextp.get(), "TOP"});

#if VM_TRACE_FST
  fst_writer = std::make_unique<FstHistoryWriter>(top.get(), 99, dump_period);
  fst_writer->set_time_unit("ns");
  fst_writer->set_time_resolution("100ps");
  fst_writer->open((fst_log_file.string() + ".tmp").c_str());
#endif

  top->reset = 1;
  for (size_t i = 0; i < reset_cycles && !contextp->gotFinish(); i++) {
    run_next_cycle(1, false);
  }
  top->reset = 0;
  run_next_cycle(1, false);

  logger->info("Starting main CLI loop...");
  // std::thread test_thread(test_thread_entry);
  // test_thread.detach();
  const auto interface = getEnvOrDefault("SIM_INTERFACE", isatty(STDIN_FILENO) ? "tui" : "cli");
  const bool use_tui = interface == "tui";
  int result = EXIT_SUCCESS;
  auto initialize = [&] {
#if NPU_USE_DAYAN_BASE
    if (backend == "dayan") {
      dayan_server_start(dayan_options);
      const auto deadline = std::chrono::steady_clock::now() +
          std::chrono::milliseconds(dayan_options.timeout_ms);
      while (!dayan_server_ready() && !dayan_server_finished() &&
             !contextp->gotFinish() && !termination_requested &&
             std::chrono::steady_clock::now() < deadline)
        run_next_cycle(256, false);
      if (!dayan_server_ready()) {
        logger->error("Embedded Dayan startup failed");
        result = EXIT_FAILURE;
      } else {
        logger->info("Embedded Dayan ready: {}", dayan_options.socket);
      }
    }
#endif
  };
  cli_output_begin(use_tui);
  if (use_tui) {
    cli_main(initialize);
  } else {
    initialize();
    if (result == EXIT_SUCCESS) {
      if (interface == "run")
        run_continuous(false);
      else
        cli_shell();
    }
  }
#if NPU_USE_DAYAN_BASE
  if (backend == "dayan") {
    dayan_server_request_shutdown();
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(10);
    while (!dayan_server_finished() && !contextp->gotFinish() &&
           std::chrono::steady_clock::now() < deadline)
      run_next_cycle(128, false);
    is_shutting_down = true;
    dayan_autotest_cancel();
    if (dayan_server_join() != EXIT_SUCCESS)
      result = EXIT_FAILURE;
  }
#endif
  shutdown();
  if (fuse_thread && fuse_thread->joinable())
    fuse_thread->join();
  cli_output_end();
  top->final();
  return result;
}
