FROM ubuntu:24.04 AS media

RUN apt-get update \
    && apt-get install -y --no-install-recommends build-essential ca-certificates curl xz-utils
COPY build-mediacodec-ffmpeg.sh mediacodec-ffmpeg.patch mediacodec-ffmpeg.inc.c install-mediacodec-ffmpeg.sh /build/
RUN sh /build/build-mediacodec-ffmpeg.sh /opt/ubuntuvm-ffmpeg \
    && sh /build/install-mediacodec-ffmpeg.sh /opt/ubuntuvm-ffmpeg /out

FROM ubuntu:24.04 AS window-stream
RUN apt-get update \
    && apt-get install -y --no-install-recommends gcc libc6-dev libdrm-dev libx11-dev \
        libxcomposite-dev libxdamage-dev libxext-dev libxrender-dev libxtst-dev libxcb-dri3-dev \
        libpipewire-0.3-dev
COPY build-window-stream.sh window-stream.c input-only.c dri3-ring.c build-audio-bridge.sh audio-bridge.c /build/
RUN sh /build/build-window-stream.sh /window-stream \
    && sh /build/build-audio-bridge.sh /audio-bridge

FROM ubuntu:24.04 AS guest

COPY install-tigervnc.sh /build/install-tigervnc.sh
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        ca-certificates dbus-x11 dbus-user-session iproute2 libpam-systemd sudo systemd systemd-sysv udev \
        fonts-dejavu-core fonts-ubuntu util-linux \
        x11-utils xauth xserver-xorg-core libgl1-mesa-dri libegl-mesa0 \
        ubuntu-session ubuntu-settings ubuntu-wallpapers yaru-theme-gtk yaru-theme-icon \
        gnome-shell-extension-appindicator gnome-shell-extension-desktop-icons-ng \
        gnome-shell-extension-ubuntu-dock gnome-shell-extension-ubuntu-tiling-assistant \
        at-spi2-core evolution-data-server gnome-control-center gnome-terminal ibus nautilus xdg-user-dirs \
    && sh /build/install-tigervnc.sh \
    && rm /build/install-tigervnc.sh \
    && apt-get -o Dir::Etc::Parts=/dev/null install -y --download-only --no-install-recommends \
        openbox wmctrl python3-gi gir1.2-gtk-3.0 libxcomposite1 libxdamage1 libxrender1 libxtst6 libxcb-dri3-0 \
        pipewire pipewire-pulse wireplumber libpipewire-0.3-0t64 \
    && mkdir /integration-deps \
    && find /var/cache/apt/archives -maxdepth 1 -name '*.deb' -exec cp -t /integration-deps {} + \
    && mkdir /bootstrap \
    && (cd /bootstrap && apt-get download busybox-static && dpkg-deb -x ./busybox-static_*.deb .) \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        openbox wmctrl python3-gi gir1.2-gtk-3.0 libxcomposite1 libxdamage1 libxrender1 libxtst6 libxcb-dri3-0 \
        pipewire pipewire-pulse wireplumber libpipewire-0.3-0t64 \
    && rm -rf /var/lib/apt/lists/*

RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        dbus busybox-initramfs initramfs-tools linux-image-virtual \
    && printf 'virtio_pci\nvirtio_blk\nvirtio_net\nvirtio_gpu\next4\n' >> /etc/initramfs-tools/modules \
    && printf 'RESUME=none\n' > /etc/initramfs-tools/conf.d/resume \
    && update-initramfs -u \
    && rm -rf /var/lib/apt/lists/*

COPY --from=media /out/ /
COPY --from=window-stream /window-stream /usr/local/libexec/ubuntuvm/window-stream
COPY --from=window-stream /input-only.so /usr/local/libexec/ubuntuvm/input-only.so
COPY --from=window-stream /dri3-ring.so /usr/local/libexec/ubuntuvm/dri3-ring.so
COPY --from=window-stream /audio-bridge /usr/local/libexec/ubuntuvm/audio-bridge
RUN if ! id ubuntu >/dev/null 2>&1; then useradd --uid 1000 --create-home ubuntu; fi \
    && usermod --shell /bin/bash --password '*' --append --groups render ubuntu \
    && printf 'ubuntu ALL=(ALL) NOPASSWD: ALL\n' > /etc/sudoers.d/ubuntuvm \
    && chmod 0440 /etc/sudoers.d/ubuntuvm

FROM --platform=$BUILDPLATFORM ubuntu:24.04 AS integration
RUN apt-get update && apt-get install -y --no-install-recommends cpio
COPY --from=guest /bootstrap/usr/bin/busybox /build/busybox
COPY --from=guest /usr/local/libexec/ubuntuvm/window-stream /input/usr/local/libexec/ubuntuvm/window-stream
COPY --from=guest /usr/local/libexec/ubuntuvm/input-only.so /input/usr/local/libexec/ubuntuvm/input-only.so
COPY --from=guest /usr/local/libexec/ubuntuvm/dri3-ring.so /input/usr/local/libexec/ubuntuvm/dri3-ring.so
COPY --from=guest /usr/local/libexec/ubuntuvm/audio-bridge /input/usr/local/libexec/ubuntuvm/audio-bridge
COPY --from=guest /usr/lib/ubuntuvm-ffmpeg /input/usr/lib/ubuntuvm-ffmpeg
COPY --from=guest /usr/share/doc/ubuntuvm-ffmpeg /input/usr/share/doc/ubuntuvm-ffmpeg
COPY --from=guest /integration-deps /dependencies
COPY files/ /build/files/
COPY package-integration.sh integration-init.sh integration-install.sh integration-maintscript.sh integration-version /build/
RUN sh /build/package-integration.sh /input /dependencies /build/busybox /out

FROM guest AS configured-guest
RUN --mount=from=integration,source=/out,target=/integration,ro \
    dpkg -i /integration/ubuntuvm-guest-integration.deb && rm -r /integration-deps /bootstrap

FROM --platform=$BUILDPLATFORM ubuntu:24.04 AS pack
RUN apt-get update \
    && apt-get install -y --no-install-recommends e2fsprogs \
    && rm -rf /var/lib/apt/lists/*
COPY --from=configured-guest / /guest/
COPY --from=integration /out/integration.cpio.gz /out/integration.cpio.gz
RUN mkdir -p /out /guest/dev /guest/proc /guest/sys /guest/run /guest/tmp \
    && chmod 1777 /guest/tmp \
    && printf 'ubuntu-vm\n' > /guest/etc/hostname \
    && printf '127.0.0.1 localhost\n127.0.1.1 ubuntu-vm\n::1 localhost ip6-localhost\n' > /guest/etc/hosts \
    && cp /guest/boot/vmlinuz-* /out/kernel \
    && cp /guest/boot/initrd.img-* /out/initrd \
    && mke2fs -q -t ext4 -d /guest /out/system.img 4G \
    && gzip -1 /out/system.img \
    && cd /out && sha256sum system.img.gz integration.cpio.gz > runtime.sha256

FROM scratch AS artifact
COPY --from=pack /out/ /
