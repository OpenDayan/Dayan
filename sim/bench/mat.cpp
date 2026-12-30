#include "tx_mat_enc.h"
#include "workload.h"

extern "C" [[noreturn]] void _start() {
  using namespace txenc;
  constexpr unsigned left = 0x00800000;
  constexpr unsigned right = 0x801000;
  constexpr unsigned result = 0x802000;
  write_tcsr<UNIT_MAT, 0>(127);
  write_tcsr<UNIT_MAT, 3>(15);
  write_tcsr<UNIT_MAT, 7>(15);
  write_tcsr<UNIT_MAT, 8>(128);
  write_tcsr<UNIT_MAT, 9>(0);
  write_tcsr<UNIT_MAT, 12>(128);
  write_tcsr<UNIT_MAT, 13>(64);
  write_tcsr<UNIT_MAT, 15>(0);
  write_tcsr<UNIT_MAT, 16>(0);
  write_tcsr<UNIT_MAT, 17>(0);
  write_tcsr<UNIT_MAT, 18>(0x8208);
  emit32_a0_a1_a2<mat_enc(MAT_MM)>(left, right, result);
  sb_bar<UNIT_MAT>();
  for (unsigned iteration = 1; iteration < iterations; ++iteration) {
    emit32_a0_a1_a2<mat_enc(MAT_MMA)>(left, right, result);
    sb_bar<UNIT_MAT>();
  }
  for (;;) {
    asm volatile("nop");
  }
}
