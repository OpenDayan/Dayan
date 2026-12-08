#include <stdio.h>

#include "service.h"

/* The Server replaces service.output to deliver Device printf to its client.
 * Mirror it into the simulator log while preserving that delivery. This build
 * hosts exactly one Server; AUTOTEST uses its original output handling. */
static npu_service_output_fn server_output;

static void mirror_output(void* context, uint32_t cluster, uint32_t core,
                          uint32_t proc, const void* data, size_t size,
                          uint32_t flags) {
  if (data && size) {
    flockfile(stderr);
    fprintf(stderr, "[dayan %u:%u:%u] ", cluster, core, proc);
    fwrite(data, 1, size, stderr);
    if (((const char*)data)[size - 1] != '\n') fputc('\n', stderr);
    funlockfile(stderr);
  }
  if (server_output)
    server_output(context, cluster, core, proc, data, size, flags);
}

int sim_dayan_service_open(npu_service_device_t** device_out, npu_hal_t* hal,
                           const npu_service_options_t* options) {
  npu_service_options_t mirrored = *options;
  server_output = options->output;
  mirrored.output = mirror_output;
  return npu_service_open(device_out, hal, &mirrored);
}

int sim_dayan_shutdown_kill_all(npu_service_device_t* device,
                                npu_hal_core_t core, uint32_t timeout_ms,
                                npu_service_kill_result_t* result) {
  // The standalone Server assumes hardware speed and allows only one second
  // here. RTL can need several seconds to advance the same firmware RPC.
  return npu_service_rpc_kill_all_timeout(
      device, core, timeout_ms < 30000 ? 30000 : timeout_ms, result);
}
