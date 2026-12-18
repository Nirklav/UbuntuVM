/* SPDX-License-Identifier: GPL-2.0 */
#ifndef UBUNTUVM_VSYNC_SHM_H
#define UBUNTUVM_VSYNC_SHM_H

#include <stdint.h>

#define UBUNTUVM_VSYNC_SHM_MAGIC   0x55565359U /* "UVSY" */
#define UBUNTUVM_VSYNC_SHM_VERSION 1U
#define UBUNTUVM_VSYNC_SHM_SIZE    4096U

struct ubuntuvm_vsync_shm {
	uint32_t magic;
	uint32_t version;
	uint32_t seq;            /* even = consistent, odd = write in progress */
	uint32_t reserved;
	int64_t  vsync_ns;       /* Android Choreographer frameTimeNanos (CLOCK_MONOTONIC) */
	int64_t  period_ns;      /* Android display VSYNC period in ns */
	int64_t  phase_offset_ns;/* Tunable phase offset for guest vblank in ns */
};

#endif
