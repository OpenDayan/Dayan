#ifndef SIM_DAYAN_AUTOTEST_H
#define SIM_DAYAN_AUTOTEST_H
#include <cstdint>

#include <string>
#include "test_rvtsoc_config.h"

namespace sim {
struct Options {
  std::string firmware;
  std::string api;
  std::string socket;
  uint32_t timeout_ms = 300000;
  uint32_t core_mask = 1;
};
}

// Called only by the model thread, outside eval().
void dayan_autotest_service_memory();
void dayan_autotest_cancel();
void dayan_server_start(const sim::Options& options);
void dayan_server_request_shutdown();
bool dayan_server_ready();
bool dayan_server_finished();
int dayan_server_join();

#endif
