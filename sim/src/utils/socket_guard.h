#pragma once

#include <fcntl.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include <cerrno>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <sstream>
#include <stdexcept>
#include <string>

namespace sim {
// Hold this lock for the full server lifetime. Leave the lock file in place:
// unlinking it would let another launcher lock a different inode concurrently.
class SocketGuard {
  int lock_fd = -1;
  int listener_fd = -1;
  std::string socket_path;
  struct stat owned{};

  void remove_stale(const std::string& path) {
    struct stat before{};
    if (lstat(path.c_str(), &before) != 0) {
      if (errno == ENOENT) return;
      throw std::runtime_error("Cannot inspect socket: " + path);
    }
    if (!S_ISSOCK(before.st_mode))
      throw std::runtime_error(
          "Socket path already exists and is not a socket: " + path);
    // /proc includes bound but not yet listening sockets, so an active
    // startup cannot be mistaken for a stale ECONNREFUSED endpoint.
    std::ifstream sockets("/proc/net/unix");
    if (!sockets)
      throw std::runtime_error(
          "Cannot verify socket ownership via /proc/net/unix");
    std::string line;
    while (std::getline(sockets, line)) {
      std::istringstream fields(line);
      std::string field;
      for (int i = 0; i < 7; ++i) fields >> field;
      std::string bound_path;
      std::getline(fields >> std::ws, bound_path);
      std::error_code path_error;
      if (bound_path == path ||
          (!bound_path.empty() &&
           std::filesystem::equivalent(bound_path, path, path_error)))
        throw std::runtime_error("Socket is still bound by a live process: " +
                                 path);
    }
    int probe = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (probe < 0) throw std::runtime_error("Cannot probe socket: " + path);
    sockaddr_un address{};
    address.sun_family = AF_UNIX;
    std::memcpy(address.sun_path, path.c_str(), path.size() + 1);
    const int result =
        connect(probe, reinterpret_cast<sockaddr*>(&address), sizeof(address));
    const int error = errno;
    close(probe);
    if (result == 0 || error != ECONNREFUSED)
      throw std::runtime_error("Socket is active or cannot be proven stale: " +
                               path);
    struct stat after{};
    if (lstat(path.c_str(), &after) != 0 || after.st_dev != before.st_dev ||
        after.st_ino != before.st_ino || unlink(path.c_str()) != 0)
      throw std::runtime_error("Socket changed while checking ownership: " +
                               path);
  }

 public:
  explicit SocketGuard(const std::string& path) {
    if (path.empty() || path.size() >= sizeof(sockaddr_un::sun_path) ||
        path.find_first_of("\n\r") != std::string::npos)
      throw std::invalid_argument("Invalid Unix socket path: " + path);
    const std::string lock_path = path + ".lock";
    lock_fd = open(lock_path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW,
                   0600);
    if (lock_fd < 0)
      throw std::runtime_error("Cannot open socket lock " + lock_path + ": " +
                               std::strerror(errno));
    if (flock(lock_fd, LOCK_EX | LOCK_NB) != 0) {
      close(lock_fd);
      lock_fd = -1;
      throw std::runtime_error("Socket is owned by another launcher: " + path);
    }
    try {
      remove_stale(path);
      listener_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
      if (listener_fd < 0)
        throw std::runtime_error("Cannot reserve socket: " + path);
      sockaddr_un address{};
      address.sun_family = AF_UNIX;
      std::memcpy(address.sun_path, path.c_str(), path.size() + 1);
      if (bind(listener_fd, reinterpret_cast<sockaddr*>(&address),
               sizeof(address)) != 0)
        throw std::runtime_error("Cannot reserve socket " + path + ": " +
                                 std::strerror(errno));
      socket_path = path;
      if (lstat(path.c_str(), &owned) != 0)
        throw std::runtime_error("Cannot inspect reserved socket: " + path);
    } catch (...) {
      if (listener_fd >= 0) close(listener_fd);
      close(lock_fd);
      lock_fd = -1;
      throw;
    }
  }
  int listen_reserved(const char* path, unsigned backlog) {
    if (socket_path != path || listener_fd < 0) return -EINVAL;
    if (chmod(path, 0660) != 0 ||
        listen(listener_fd, backlog ? backlog : 32) != 0)
      return -errno;
    const int result = listener_fd;
    listener_fd = -1;
    return result;
  }
  ~SocketGuard() {
    if (listener_fd >= 0) close(listener_fd);
    struct stat current{};
    if (!socket_path.empty() && lstat(socket_path.c_str(), &current) == 0 &&
        current.st_dev == owned.st_dev && current.st_ino == owned.st_ino)
      unlink(socket_path.c_str());
    if (lock_fd >= 0) close(lock_fd);
  }
  SocketGuard(const SocketGuard&) = delete;
  SocketGuard& operator=(const SocketGuard&) = delete;
};
}  // namespace sim
