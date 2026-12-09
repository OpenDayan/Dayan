/* Reuse Dayan's callback control plane without modifying the submodule. The
 * normal interactive server exports shared DRAM using Runtime's existing
 * SOC_MMAP ABI; AUTOTEST retains the original same-process data provider. */
#define npu_hal_inprocess_backend_ops sim_dayan_callback_backend_ops
#include "backend/inprocess/inprocess.c"
#undef npu_hal_inprocess_backend_ops
#include <fcntl.h>

#include "backend/soc_mmap/io.h"
#include "backend/soc_mmap/npu_hal_soc_mmap.h"

static int shared_fd = -1;
static uint64_t shared_size;

void sim_dayan_set_shared_memory(int fd, uint64_t size) {
  shared_fd = fd;
  shared_size = size;
}

static int shared_info(void* state, npu_hal_info_t* info) {
  int status = inprocess_info(state, info);
  if (shared_fd >= 0) {
    info->data_provider = NPU_HAL_DATA_PROVIDER_SOC_MMAP;
    info->data_handle_count = 1;
  }
  return status;
}

static int shared_export(void* state, npu_hal_data_export_t* out,
                         int handles[NPU_HAL_DATA_MAX_HANDLES]) {
  if (shared_fd < 0) return export_data(state, out, handles);
  handles[0] = fcntl(shared_fd, F_DUPFD_CLOEXEC, 0);
  if (handles[0] < 0) return -errno;
  memset(out, 0, sizeof(*out));
  out->version = NPU_HAL_DATA_EXPORT_VERSION;
  out->provider = NPU_HAL_DATA_PROVIDER_SOC_MMAP;
  out->handle_count = 1;
  out->opaque[0] = NPU_HAL_SOC_MMAP_TOKEN_LAYOUT;
  out->opaque[1] = NPU_HAL_SOC_MMAP_DDR_COHERENT;
  out->opaque[2] = 4096;
  out->opaque[3] = shared_size;
  return 0;
}

static int shared_prepare(void* state, uint32_t cluster, uint64_t address,
                          size_t size, npu_hal_data_direction_t direction,
                          npu_hal_data_token_t* token) {
  if (shared_fd < 0)
    return prepare(state, cluster, address, size, direction, token);
  if (cluster || address < 0x80000000ULL ||
      address - 0x80000000ULL > shared_size ||
      size > shared_size - (address - 0x80000000ULL))
    return -EFAULT;
  memset(token, 0, sizeof(*token));
  token->version = NPU_HAL_DATA_TOKEN_VERSION;
  token->provider = NPU_HAL_DATA_PROVIDER_SOC_MMAP;
  token->direction = direction;
  token->size = size;
  token->opaque[0] = 4096;
  token->opaque[1] = shared_size;
  token->opaque[2] = address - 0x80000000ULL;
  return 0;
}

static int shared_finish(void* state, const npu_hal_data_token_t* token,
                         int status) {
  if (shared_fd < 0) return finish(state, token, status);
  if (token->version != NPU_HAL_DATA_TOKEN_VERSION ||
      token->provider != NPU_HAL_DATA_PROVIDER_SOC_MMAP || token->flags ||
      token->opaque[0] != 4096 || token->opaque[1] != shared_size ||
      token->opaque[2] > shared_size || token->opaque[3] ||
      token->size > shared_size - token->opaque[2] ||
      (token->direction != NPU_HAL_DATA_HOST_TO_DEVICE &&
       token->direction != NPU_HAL_DATA_DEVICE_TO_HOST))
    return -EINVAL;
  return status;
}

const struct npu_hal_backend_ops npu_hal_inprocess_backend_ops = {
    .backend = NPU_HAL_BACKEND_INPROCESS,
    .open = inprocess_open,
    .close = inprocess_close,
    .get_info = shared_info,
    .copy_to_address = inprocess_write,
    .copy_from_address = inprocess_read,
    .register_read = register_read,
    .register_write = register_write,
    .export_data_plane = shared_export,
    .prepare_transfer = shared_prepare,
    .finish_transfer = shared_finish,
};
