#ifndef _BAR_H_
#define _BAR_H_

#include <stdint.h>

typedef struct {
    uint64_t current;
    uint64_t total;
    double progress;
    double speed;
    double avg_speed;
    double elapsed_seconds;
    double remaining_seconds;
    int active;
    int completed;
    int success;
} progress_snapshot_t;

/**
 * 多线程版本的进度条函数
 */
void print_progress_with_speed_multithread(uint64_t current, uint64_t total, int style);
/**
 * 等待渲染线程结束（用于主线程在任务完成后等待渲染完成）
 */
void wait_for_render_completion(void);

progress_snapshot_t get_progress_snapshot(void);
void set_progress_result(int success);
const char *format_progress_speed(double speed, char *buffer, int buffer_size);

#endif
