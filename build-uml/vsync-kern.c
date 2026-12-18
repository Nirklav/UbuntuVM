// SPDX-License-Identifier: GPL-2.0

#include <linux/init.h>
#include <linux/ktime.h>
#include <linux/minmax.h>
#include <linux/printk.h>
#include <linux/string.h>
#include <os.h>

#define VSYNC_SHM_PATH_MAX 512
#define VSYNC_STALE_NS     (10LL * NSEC_PER_SEC)
#define VSYNC_FUTURE_NS    (1LL * NSEC_PER_SEC)
#define VSYNC_MIN_PERIOD   (2LL * NSEC_PER_MSEC)   /* 500 Hz */
#define VSYNC_MAX_PERIOD   (100LL * NSEC_PER_MSEC) /* 10 Hz */

static char vsync_shm_path[VSYNC_SHM_PATH_MAX] __initdata;

int uml_vsync_map(const char *path);
bool uml_vsync_read(long long *vsync_ns, long long *period_ns, long long *phase_offset_ns);
s64 ubuntuvm_vsync_adjust_ns(ktime_t now_ktime, ktime_t next_ktime, s64 interval_ns, bool initial);

static int __init vsync_setup(char *path)
{
	strscpy(vsync_shm_path, path, sizeof(vsync_shm_path));
	return 1;
}
__setup("uml_vsync_shm=", vsync_setup);

static int __init vsync_init(void)
{
	int err;

	if (!vsync_shm_path[0])
		return 0;
	err = uml_vsync_map(vsync_shm_path);
	if (err)
		pr_warn("ubuntuvm-vsync: failed to map %s: %d\n", vsync_shm_path, err);
	else
		pr_info("ubuntuvm-vsync: mapped %s\n", vsync_shm_path);
	return 0;
}
subsys_initcall(vsync_init);

s64 ubuntuvm_vsync_adjust_ns(ktime_t now_ktime, ktime_t next_ktime, s64 interval_ns, bool initial)
{
	long long vsync_ns, period_ns, phase_offset_ns;
	s64 now_host, next_host, target_host, diff, rem, err;

	if (interval_ns <= 0)
		return 0;
	if (!uml_vsync_read(&vsync_ns, &period_ns, &phase_offset_ns))
		return 0;
	if (period_ns < VSYNC_MIN_PERIOD || period_ns > VSYNC_MAX_PERIOD)
		return 0;
	if (interval_ns * 4 < period_ns * 3)
		return 0;

	now_host = os_nsecs();
	if (now_host - vsync_ns > VSYNC_STALE_NS || vsync_ns - now_host > VSYNC_FUTURE_NS)
		return 0;

	next_host = now_host + ktime_to_ns(ktime_sub(next_ktime, now_ktime));
	target_host = vsync_ns + phase_offset_ns;
	diff = next_host - target_host;
	rem = diff % period_ns;
	if (rem < 0)
		rem += period_ns;
	if (rem > period_ns / 2)
		rem -= period_ns;
	err = -rem;

	if (initial) {
		s64 delay_ns = ktime_to_ns(ktime_sub(next_ktime, now_ktime)) + err;

		if (delay_ns < interval_ns / 4)
			err += period_ns;
		return err;
	}

	return clamp(err, -(interval_ns / 8), interval_ns / 8);
}
