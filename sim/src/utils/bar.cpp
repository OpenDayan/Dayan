#include "utils/bar.h"

#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <sys/time.h>

typedef struct {
  uint64_t current;
  uint64_t total;
  long long start_time_ms;
  long long last_time_ms;
  uint64_t last_count;
  double smoothed_speed;
  double avg_speed;
  double elapsed_seconds;
  double remaining_seconds;
  int update_count;
  int active;
  int completed;
  int success;
} progress_state_t;

static progress_state_t progress_state = {0};
static pthread_mutex_t progress_mutex = PTHREAD_MUTEX_INITIALIZER;

static inline long long get_time_ms() {
  struct timeval tv;
  gettimeofday(&tv, NULL);
  return (long long)tv.tv_sec * 1000 + tv.tv_usec / 1000;
}

const char *format_progress_speed(double speed, char *buffer, int buffer_size) {
  if (speed >= 1000000) {
    snprintf(buffer, buffer_size, "%.1fMHz", speed / 1000000.0);
  } else if (speed >= 10000) {
    snprintf(buffer, buffer_size, "%.1fkHz", speed / 1000.0);
  } else if (speed >= 1000) {
    snprintf(buffer, buffer_size, "%.2fkHz", speed / 1000.0);
  } else if (speed >= 100) {
    snprintf(buffer, buffer_size, "%.1fHz", speed);
  } else if (speed >= 10) {
    snprintf(buffer, buffer_size, "%.2fHz", speed);
  } else if (speed >= 1) {
    snprintf(buffer, buffer_size, "%.3fHz", speed);
  } else if (speed > 0.001) {
    snprintf(buffer, buffer_size, "%.4fHz", speed);
  } else {
    snprintf(buffer, buffer_size, "0Hz");
  }
  return buffer;
}

void print_progress_with_speed_multithread(uint64_t current, uint64_t total,
                                           int style) {
  (void)style;

  const long long now = get_time_ms();

  pthread_mutex_lock(&progress_mutex);

  const int new_run =
      !progress_state.active || progress_state.completed ||
      progress_state.total != total || current < progress_state.current;
  if (new_run) {
    memset(&progress_state, 0, sizeof(progress_state));
    progress_state.start_time_ms = now;
    progress_state.last_time_ms = now;
    progress_state.last_count = current;
    progress_state.active = 1;
    progress_state.success = 1;
  }

  const long long diff_ms = now - progress_state.last_time_ms;
  const uint64_t diff_count =
      current >= progress_state.last_count
          ? current - progress_state.last_count
          : 0;
  if (diff_ms > 10) {
    const double instant_speed = diff_count / (diff_ms / 1000.0);
    if (progress_state.smoothed_speed == 0.0) {
      progress_state.smoothed_speed = instant_speed;
    } else {
      const double alpha = progress_state.update_count < 5 ? 0.8 : 0.5;
      progress_state.smoothed_speed =
          alpha * instant_speed + (1.0 - alpha) * progress_state.smoothed_speed;
    }
    progress_state.update_count++;
    progress_state.last_time_ms = now;
    progress_state.last_count = current;
  }

  progress_state.current = current;
  progress_state.total = total;
  progress_state.elapsed_seconds =
      (now - progress_state.start_time_ms) / 1000.0;
  progress_state.avg_speed =
      progress_state.elapsed_seconds > 0.0
          ? (double)current / progress_state.elapsed_seconds
          : 0.0;

  const double progress =
      total > 0 ? (double)current / (double)total : 0.0;
  progress_state.remaining_seconds =
      progress > 0.01 ? (progress_state.elapsed_seconds / progress -
                         progress_state.elapsed_seconds)
                      : 0.0;

  if (total > 0 && current >= total) {
    progress_state.current = total;
    progress_state.completed = 1;
  }

  pthread_mutex_unlock(&progress_mutex);
}

void set_progress_result(int success) {
  pthread_mutex_lock(&progress_mutex);
  progress_state.success = success;
  progress_state.completed = 1;
  progress_state.active = 1;
  pthread_mutex_unlock(&progress_mutex);
}

progress_snapshot_t get_progress_snapshot(void) {
  pthread_mutex_lock(&progress_mutex);

  progress_snapshot_t snapshot = {
      .current = progress_state.current,
      .total = progress_state.total,
      .progress = progress_state.total > 0
                      ? (double)progress_state.current /
                            (double)progress_state.total
                      : 0.0,
      .speed = progress_state.smoothed_speed,
      .avg_speed = progress_state.avg_speed,
      .elapsed_seconds = progress_state.elapsed_seconds,
      .remaining_seconds = progress_state.remaining_seconds,
      .active = progress_state.active,
      .completed = progress_state.completed,
      .success = progress_state.success,
  };

  pthread_mutex_unlock(&progress_mutex);

  if (snapshot.progress < 0.0) {
    snapshot.progress = 0.0;
  } else if (snapshot.progress > 1.0) {
    snapshot.progress = 1.0;
  }

  return snapshot;
}

void wait_for_render_completion(void) {
  pthread_mutex_lock(&progress_mutex);
  progress_state.completed = 1;
  progress_state.active = 1;
  pthread_mutex_unlock(&progress_mutex);
}
