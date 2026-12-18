// SPDX-License-Identifier: GPL-2.0

#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stddef.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include "ubuntuvm_vsync_shm.h"

static const volatile struct ubuntuvm_vsync_shm *vsync_shm;

int uml_vsync_map(const char *path);
bool uml_vsync_read(long long *vsync_ns, long long *period_ns, long long *phase_offset_ns);

int uml_vsync_map(const char *path)
{
	struct stat st;
	void *mapped;
	int fd, err;

	if (!path || !path[0])
		return -EINVAL;
	fd = open(path, O_RDONLY | O_CLOEXEC);
	if (fd < 0)
		return -errno;
	if (fstat(fd, &st) < 0 || st.st_size < (off_t)sizeof(struct ubuntuvm_vsync_shm)) {
		err = fd >= 0 ? -EINVAL : -errno;
		close(fd);
		return err;
	}
	mapped = mmap(NULL, UBUNTUVM_VSYNC_SHM_SIZE, PROT_READ, MAP_SHARED, fd, 0);
	err = mapped == MAP_FAILED ? -errno : 0;
	close(fd);
	if (err)
		return err;
	__atomic_store_n(&vsync_shm, (const volatile struct ubuntuvm_vsync_shm *)mapped,
			 __ATOMIC_RELEASE);
	return 0;
}

bool uml_vsync_read(long long *vsync_ns, long long *period_ns, long long *phase_offset_ns)
{
	const volatile struct ubuntuvm_vsync_shm *shm;

	shm = __atomic_load_n(&vsync_shm, __ATOMIC_ACQUIRE);
	if (!shm)
		return false;

	for (int attempt = 0; attempt < 4; attempt++) {
		uint32_t seq1 = __atomic_load_n(&shm->seq, __ATOMIC_ACQUIRE);

		if (seq1 & 1U)
			continue;
		uint32_t magic = shm->magic;
		uint32_t version = shm->version;
		int64_t v = shm->vsync_ns;
		int64_t p = shm->period_ns;
		int64_t off = shm->phase_offset_ns;
		__atomic_thread_fence(__ATOMIC_ACQUIRE);
		uint32_t seq2 = __atomic_load_n(&shm->seq, __ATOMIC_RELAXED);

		if (seq1 == seq2) {
			if (magic != UBUNTUVM_VSYNC_SHM_MAGIC ||
			    version != UBUNTUVM_VSYNC_SHM_VERSION ||
			    v <= 0 || p <= 0)
				return false;
			*vsync_ns = (long long)v;
			*period_ns = (long long)p;
			*phase_offset_ns = (long long)off;
			return true;
		}
	}
	return false;
}
