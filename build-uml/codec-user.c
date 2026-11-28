// SPDX-License-Identifier: GPL-2.0

#include <errno.h>
#include <stdbool.h>
#include <stddef.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

int uml_codec_connect(const char *name);
int uml_codec_transfer(int fd, void *buffer, size_t size, bool write);

int uml_codec_connect(const char *name)
{
	struct sockaddr_un address = { .sun_family = AF_UNIX };
	size_t length = strlen(name);
	int fd, error;

	if (length >= sizeof(address.sun_path))
		return -ENAMETOOLONG;
	memcpy(address.sun_path + 1, name, length);
	fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
	if (fd < 0)
		return -errno;
	if (!connect(fd, (struct sockaddr *)&address,
		     offsetof(struct sockaddr_un, sun_path) + 1 + length))
		return fd;
	error = -errno;
	close(fd);
	return error;
}

int uml_codec_transfer(int fd, void *buffer, size_t size, bool write)
{
	ssize_t result;

	result = write ? send(fd, buffer, size, MSG_NOSIGNAL) : recv(fd, buffer, size, 0);
	return result < 0 ? -errno : result;
}
