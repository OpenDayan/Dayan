#include "workload.h"
#ifdef GRHSIM
#include "grhsim_Rvtsoc.hpp"
using Model = GrhSIM_Rvtsoc;
#define AXI(bus, signal) dut.bus##__DOT__##signal
#else
#include "VRvtsoc.h"
using Model = VRvtsoc;
#define AXI(bus, signal) dut.bus##_##signal
#endif

#include <array>
#include <bit>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <stdexcept>

using Beat = std::array<uint32_t, 16>;

struct Soc {
  Model& dut;
  std::array<Beat, 64> code{};
  unsigned cycle = 0;
  unsigned remaining = 0;
  unsigned stride = 0;
  uint64_t address = 0;
  unsigned fetches = 0;

  Soc(Model& model, const char* path) : dut(model) {
    std::ifstream file(path, std::ios::binary);
    file.read(reinterpret_cast<char*>(code.data()), sizeof(code));
    if (!file.eof() || !file.gcount())
      throw std::runtime_error("Invalid firmware");
#ifdef GRHSIM
    dut.init();
#endif
    dut.reset = 1;
    for (int count = 0; count < 16; ++count) tick();
    dut.reset = 0;
    AXI(s_axi, bready) = AXI(s_axi, rready) = 1;
    AXI(s_axi, awburst) = AXI(s_axi, arburst) = 1;
    AXI(s_axi, wlast) = 1;
    AXI(s_axi, arsize) = 6;
  }

  void tick(Beat* response = nullptr) {
    AXI(m_axi, arready) = !remaining;
    AXI(m_axi, rvalid) = remaining != 0;
    AXI(m_axi, rlast) = remaining == 1;
    if (remaining) {
      const auto& beat = code.at((address - 0x80000000) / 64);
      std::memcpy(&AXI(m_axi, rdata), beat.data(), 64);
    }
    dut.clock = 0;
    dut.eval();
    const bool aw = AXI(s_axi, awvalid) && AXI(s_axi, awready);
    const bool data = AXI(s_axi, wvalid) && AXI(s_axi, wready);
    const bool read = AXI(s_axi, arvalid) && AXI(s_axi, arready);
    const bool done = AXI(s_axi, rvalid) && AXI(s_axi, rready);
    const bool written = AXI(s_axi, bvalid) && AXI(s_axi, bready);
    if (done && response) std::memcpy(response->data(), &AXI(s_axi, rdata), 64);
    if ((done && (AXI(s_axi, rresp) || !AXI(s_axi, rlast))) ||
        (written && AXI(s_axi, bresp)) || AXI(m_axi, awvalid))
      throw std::runtime_error("Unexpected AXI transaction");
    const bool fetch = AXI(m_axi, arvalid) && AXI(m_axi, arready);
    const auto id = AXI(m_axi, arid);
    if (fetch) {
      ++fetches;
      address = AXI(m_axi, araddr);
      remaining = AXI(m_axi, arlen) + 1;
      stride = 1u << AXI(m_axi, arsize);
    } else if (AXI(m_axi, rvalid) && AXI(m_axi, rready)) {
      --remaining;
      address += stride;
    }
    dut.clock = 1;
    dut.eval();
    if (fetch) AXI(m_axi, rid) = id;
    if (aw) AXI(s_axi, awvalid) = 0;
    if (data) AXI(s_axi, wvalid) = 0;
    if (read) AXI(s_axi, arvalid) = 0;
    complete = written || done;
    ++cycle;
  }

  bool complete = false;

  void transact(Beat* response) {
    const unsigned limit = cycle + 2000;
    do {
      tick(response);
      if (cycle == limit) throw std::runtime_error("AXI timeout");
    } while (!complete);
  }

  void write(unsigned target, const Beat& beat, unsigned size = 6) {
    AXI(s_axi, awaddr) = target;
    AXI(s_axi, awsize) = size;
    AXI(s_axi, awvalid) = AXI(s_axi, wvalid) = 1;
    AXI(s_axi, wstrb) = size == 6 ? UINT64_MAX : 15;
    std::memcpy(&AXI(s_axi, wdata), beat.data(), 64);
    transact(nullptr);
  }

  Beat read(unsigned target) {
    AXI(s_axi, araddr) = target;
    AXI(s_axi, arvalid) = 1;
    Beat beat;
    transact(&beat);
    return beat;
  }
};

int operand(unsigned side, unsigned row, unsigned index) {
  return int((row * 13 + index * 5 + side * 11 + row * index) % 17) - 8;
}

int main(int argc, char** argv) {
  if (argc < 2) return 2;
#ifdef GRHSIM
  Model::RuntimeOptions options;
  options.plusargs.assign(argv + 2, argv + argc);
  Model model(options);
#else
  Verilated::commandArgs(argc, argv);
  Model model;
#endif
  Soc soc(model, argv[1]);
  for (unsigned side = 0; side < 2; ++side) {
    for (unsigned offset = 0; offset < 2048; offset += 64) {
      Beat beat{};
      for (unsigned lane = 0; lane < 64; ++lane)
        reinterpret_cast<uint8_t*>(beat.data())[lane] =
            operand(side, offset / 128, offset % 128 + lane);
      const unsigned target = 0x800000 + side * 4096 + offset;
      soc.write(target, beat);
      if (soc.read(target) != beat)
        throw std::runtime_error("URAM readback mismatch");
    }
  }
  std::array<Beat, 16> expected{};
  for (unsigned row = 0; row < 16; ++row) {
    for (unsigned col = 0; col < 16; ++col) {
      int dot = 0;
      for (unsigned index = 0; index < 128; ++index)
        dot += operand(0, row, index) * operand(1, col, index);
      expected[row][col] =
          std::bit_cast<uint32_t>(float(dot * int(iterations)));
    }
  }
  soc.write(0x1000, Beat{0x80000000}, 2);
  const auto start = std::chrono::steady_clock::now();
  const auto first = soc.cycle;
  soc.write(0x20000, Beat{1}, 2);
  for (unsigned poll = 0; poll < 1000; ++poll) {
    for (unsigned count = 0; count < 1024; ++count) soc.tick();
    const auto last = soc.read(0x8023c0);
    if (poll < 3 || poll % 100 == 99)
      std::fprintf(stderr, "cycles=%u fetches=%u last=%g expected=%g\n",
                   soc.cycle, soc.fetches, std::bit_cast<float>(last.back()),
                   std::bit_cast<float>(expected.back().back()));
    if (last != expected.back()) continue;
    const auto elapsed =
        std::chrono::duration<double>(std::chrono::steady_clock::now() - start)
            .count();
    const unsigned cycles = soc.cycle - first;
    for (unsigned row = 0; row < 16; ++row)
      if (soc.read(0x802000 + row * 64) != expected[row])
        throw std::runtime_error("Matrix mismatch");
    std::printf("PASS 256/256 cycles=%u fetches=%u seconds=%.6f kHz=%.3f\n",
                cycles, soc.fetches, elapsed, cycles / elapsed / 1000);
    return 0;
  }
  std::fprintf(stderr, "Matrix timeout\n");
  return 1;
}
