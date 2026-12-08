#pragma once
#include <iomanip>
#include <sstream>
#include <string>

#include "test_rvtsoc_config.h"

namespace sim {
inline std::string version() {
  // cK is operand bytes: FP8 has cK lanes, BF16/FP16 has cK/2.
  constexpr double fp8 = 2.0 * SIM_MAT_M * SIM_MAT_N * SIM_MAT_K_BYTES / 1000;
  std::ostringstream output;
  output << "TestRvtsoc\n  Config: " SIM_CONFIG_NAME << " ("
         << (SIM_CORE_COUNT == 1   ? "SingleCore"
             : SIM_CORE_COUNT == 4 ? "QuadCore"
                                   : "MultiCore")
         << ", " << SIM_CORE_COUNT << " core(s))"
         << "\n  MAT: " << SIM_MAT_M << "x" << SIM_MAT_N << "x"
         << SIM_MAT_K_BYTES
         << " bytes; theoretical peak @ 1 GHz, per core / cluster:"
         << std::fixed << std::setprecision(3);
  const auto peak = [&](const char* formats, double scale, const char* units) {
    output << "\n    " << formats << ": " << fp8 * scale << " / "
           << fp8 * scale * SIM_CORE_COUNT << " " << units;
  };
  peak("(MX)FP4/(MX)INT4", 4, "TFLOPS/TOPS");
  peak("(MX)TF16/(MX)FP8/(MX)INT8", 1, "TFLOPS/TOPS");
  peak("TF32/FP16/BF16", 0.5, "TFLOPS");
  output << "\n  VEC: " << SIM_VEC_GROUP_COUNT << " group(s)/core"
         << "\n  URAM: " << SIM_URAM_BANK_COUNT << " banks/core, "
         << SIM_URAM_SIZE << " bytes/core (" << SIM_URAM_SIZE / 1024 << " KiB)";
  return output.str();
}
}  // namespace sim
