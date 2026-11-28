// SPDX-License-Identifier: GPL-2.0

#include <linux/fs.h>
#include <linux/hrtimer.h>
#include <linux/init.h>
#include <linux/jiffies.h>
#include <linux/miscdevice.h>
#include <linux/mutex.h>
#include <linux/sched.h>
#include <linux/sched/signal.h>
#include <linux/slab.h>
#include <linux/string.h>
#include <linux/uaccess.h>
#include <linux/un.h>
#include <os.h>

#define CODEC_CHUNK (64 * 1024)

static char codec_socket[UNIX_PATH_MAX] __initdata;
static char codec_address[UNIX_PATH_MAX];

struct codec_session {
	struct mutex lock;
	int fd;
	u8 buffer[CODEC_CHUNK];
};

int uml_codec_connect(const char *name);
int uml_codec_transfer(int fd, void *buffer, size_t size, bool send);

static int __init codec_setup(char *name)
{
	strscpy(codec_socket, name, sizeof(codec_socket));
	return 1;
}
__setup("uml_codec_socket=", codec_setup);

static int codec_open(struct inode *inode, struct file *file)
{
	struct codec_session *session;
	int fd;

	fd = uml_codec_connect(codec_address);
	if (fd < 0)
		return fd;
	session = kmalloc(sizeof(*session), GFP_KERNEL);
	if (!session) {
		os_close_file(fd);
		return -ENOMEM;
	}
	session->fd = fd;
	mutex_init(&session->lock);
	file->private_data = session;
	return stream_open(inode, file);
}

static int codec_release(struct inode *inode, struct file *file)
{
	struct codec_session *session = file->private_data;

	os_close_file(session->fd);
	kfree(session);
	return 0;
}

static ssize_t codec_transfer(struct file *file, char __user *buffer,
			      size_t size, bool send)
{
	struct codec_session *session = file->private_data;
	unsigned long deadline = jiffies + 5 * HZ;
	int result;

	size = min_t(size_t, size, CODEC_CHUNK);
	if (!size)
		return 0;
	if (mutex_lock_interruptible(&session->lock))
		return -ERESTARTSYS;
	if (send && copy_from_user(session->buffer, buffer, size)) {
		result = -EFAULT;
		goto out;
	}
	for (;;) {
		ktime_t delay = ms_to_ktime(1);

		result = uml_codec_transfer(session->fd, session->buffer, size, send);
		if (result != -EAGAIN && result != -EINTR)
			break;
		if (file->f_flags & O_NONBLOCK)
			break;
		if (time_after_eq(jiffies, deadline)) {
			result = -ETIMEDOUT;
			break;
		}
		set_current_state(TASK_INTERRUPTIBLE);
		schedule_hrtimeout(&delay, HRTIMER_MODE_REL);
		if (signal_pending(current)) {
			result = -ERESTARTSYS;
			break;
		}
	}
	if (!send && result > 0 && copy_to_user(buffer, session->buffer, result))
		result = -EFAULT;
out:
	mutex_unlock(&session->lock);
	return result;
}

static ssize_t codec_read(struct file *file, char __user *buffer,
			  size_t size, loff_t *offset)
{
	return codec_transfer(file, buffer, size, false);
}

static ssize_t codec_write(struct file *file, const char __user *buffer,
			   size_t size, loff_t *offset)
{
	return codec_transfer(file, (char __user *)buffer, size, true);
}

static const struct file_operations codec_fops = {
	.open = codec_open,
	.release = codec_release,
	.read = codec_read,
	.write = codec_write,
};

static struct miscdevice codec_device = {
	.minor = MISC_DYNAMIC_MINOR,
	.name = "ubuntuvm-codec",
	.nodename = "dri/ubuntuvm-codec",
	.mode = 0666,
	.fops = &codec_fops,
};

static int __init codec_init(void)
{
	if (!codec_socket[0])
		return 0;
	strscpy(codec_address, codec_socket, sizeof(codec_address));
	return misc_register(&codec_device);
}
device_initcall(codec_init);
