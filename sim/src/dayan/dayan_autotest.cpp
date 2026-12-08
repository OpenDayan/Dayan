#if NPU_USE_DAYAN_BASE

#include "dayan_autotest.h"
#include "backend/inprocess/npu_hal_inprocess.h"
#include "devices/axi4master.h"
#include "devices/ddr4.h"
#include "cliUtils.h"
extern "C" {
#include "server.h"
void sim_dayan_set_shared_memory(int fd, uint64_t size);
}

#include <algorithm>
#include <cerrno>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <deque>
#include <filesystem>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>
#include <thread>
#include <atomic>

namespace {
constexpr uint64_t ddr_base = 0x80000000ULL;
constexpr uint64_t ddr_end = 16ULL * 1024 * 1024 * 1024;
struct MemoryRequest {
  uint64_t address;
  std::vector<uint8_t> data;
  bool write;
  std::mutex mutex;
  std::condition_variable ready;
  bool done = false;
  int status = 0;
};
std::mutex queue_mutex;
std::deque<std::shared_ptr<MemoryRequest>> requests;
bool cancelled = false;
std::thread server_thread;
std::mutex server_mutex;
dayan_server_t *active_server = nullptr;
std::atomic_bool server_ready = false, server_done = false;
int server_status = EXIT_SUCCESS;

void complete(const std::shared_ptr<MemoryRequest> &request, int status) {
  std::lock_guard lock(request->mutex);
  request->status = status;
  request->done = true;
  request->ready.notify_one();
}

int memory_copy(uint64_t address, void *data, size_t size, bool write) {
  // Bound copies; only the model thread accesses the backing memory.
  auto *bytes = static_cast<uint8_t *>(data);
  while (size) {
    const size_t chunk = std::min(size, size_t{64 * 1024});
    auto request = std::make_shared<MemoryRequest>();
    request->address = address;
    request->write = write;
    request->data.resize(chunk);
    if (write)
      std::memcpy(request->data.data(), bytes, chunk);
    {
      std::lock_guard lock(queue_mutex);
      if (cancelled || is_shutting_down)
        return -ESHUTDOWN;
      requests.push_back(request);
    }
    std::unique_lock lock(request->mutex);
    request->ready.wait(lock, [&] { return request->done; });
    if (request->status < 0)
      return request->status;
    if (!write)
      std::memcpy(bytes, request->data.data(), chunk);
    address += chunk;
    bytes += chunk;
    size -= chunk;
  }
  return 0;
}

int address_io(uint32_t cluster, uint64_t address, void *data, size_t size,
               bool write) noexcept {
  try {
    if (is_shutting_down)
      return -ESHUTDOWN;
    if (cluster != 0 || (!data && size) || size > UINT64_MAX - address)
      return -EINVAL;
    if (!size)
      return 0;
    if (address >= ddr_base && size <= ddr_end - ddr_base && address <= ddr_end - size)
      return memory_copy(address, data, size, write);
    // MMIO, coherent memory and URAM use AXI. Unmapped DRAM must fail.
    if (address >= ddr_base || size > ddr_base - address)
      return -EFAULT;
    if (write) {
      auto result = AXI4Master.write(address, std::span<const uint8_t>(
          static_cast<uint8_t *>(data), size));
      return result == static_cast<ssize_t>(size) ? 0 : -EIO;
    }
    auto result = AXI4Master.read(address, size);
    if (!result || result->size() != size)
      return -EIO;
    std::memcpy(data, result->data(), size);
    return 0;
  } catch (const std::bad_alloc &) {
    return -ENOMEM;
  } catch (...) {
    return -EIO;
  }
}

int read_address(void *, uint32_t cluster, uint64_t address, void *data,
                 size_t size) {
  return address_io(cluster, address, data, size, false);
}
int write_address(void *, uint32_t cluster, uint64_t address, const void *data,
                  size_t size) {
  return address_io(cluster, address, const_cast<void *>(data), size, true);
}

} // namespace

void dayan_autotest_service_memory() {
  std::deque<std::shared_ptr<MemoryRequest>> pending;
  {
    std::lock_guard lock(queue_mutex);
    pending.swap(requests);
  }
  for (const auto &request : pending) {
    int status = 0;
    try {
      if (is_shutting_down) {
        status = -ESHUTDOWN;
      } else if (request->write) {
        DDR4::fuse_write(request->address, request->data);
      } else {
        auto bytes = DDR4::fuse_read(request->address, request->data.size());
        std::copy(bytes.begin(), bytes.end(), request->data.begin());
      }
    } catch (...) {
      status = -EIO;
    }
    complete(request, status);
  }
}

void dayan_server_request_shutdown() {
    std::lock_guard lock(server_mutex);
    if (active_server)
      dayan_server_request_stop(active_server);
}

void dayan_autotest_cancel() {
  dayan_server_request_shutdown();
  std::lock_guard lock(queue_mutex);
  cancelled = true;
  for (const auto &request : requests)
    complete(request, -ESHUTDOWN);
  requests.clear();
}


void dayan_server_start(const sim::Options &options) {
  sim_dayan_set_shared_memory(DDR4Mod.shared_fd(), ddr_end - ddr_base);

  server_thread = std::thread([options] {
    uint64_t device_id = 0;
    const npu_hal_inprocess_device_desc_t device = {
        .cluster_count = 1, .context = nullptr,
        .read = read_address, .write = write_address,
    };
    int status = npu_hal_inprocess_device_register(&device, &device_id);
    dayan_server_t *server = nullptr;
    if (status == 0) {
      npu_hal_inprocess_options_t backend;
      npu_hal_inprocess_options_init(&backend, device_id);
      dayan_server_options_t config;
      dayan_server_options_init(&config);
      config.hal.backend_options = &backend.base;
      config.hal.cluster_count = 1;
      config.hal.cores_per_cluster = SIM_CORE_COUNT;
      config.hal.uram_size = SIM_URAM_SIZE;
      config.hal.normal_memory_size_mib = (ddr_end - ddr_base) / (1024 * 1024);
      config.enabled_cluster_mask = 1;
      config.enabled_core_mask = options.core_mask;
      config.socket_path = options.socket.c_str();
      config.firmware_path = options.firmware.c_str();
      config.api_elf_path = options.api.c_str();
      config.service.default_timeout_ms = options.timeout_ms;
      status = dayan_server_create(&server, &config);
      if (status == 0) {
        {
          std::lock_guard lock(server_mutex);
          active_server = server;
          if (is_shutting_down)
            dayan_server_request_stop(server);
        }
        server_ready = true;
        status = dayan_server_run(server, nullptr);
        {
          std::lock_guard lock(server_mutex);
          active_server = nullptr;
        }
        dayan_server_destroy(server);
      }
      const int close_status = npu_hal_inprocess_device_unregister(device_id);
      if (status == 0) status = close_status;
    }
    if (status < 0) {
      const std::string error = "[dayan] server failed: " + std::string(std::strerror(-status));
      cli_debug_message(error.c_str());
    }
    server_status = status < 0 ? EXIT_FAILURE : EXIT_SUCCESS;
    server_done = true;
  });
}

bool dayan_server_ready() { return server_ready; }
bool dayan_server_finished() { return server_done; }
int dayan_server_join() {
  if (server_thread.joinable()) server_thread.join();
  return server_status;
}

#endif
