---
name: linux-env
description: Alpine Linux environment on this phone, with apk packages (git, Python, Node, compilers…). Use when a task needs a tool Android's shell lacks, or to run or build a project, and no Linux environment is already known on this phone.
---

Alpine runs through **proot** from `run_shell`, without rooting the phone. It needs Shizuku or root, and an arm64 phone.

## Set up

If `/data/local/tmp/linux/alpine` exists, skip to Use. Otherwise run this in `run_shell` (about 5 MB to download):

```sh
set -e
D=/data/local/tmp/linux; mkdir -p $D/rootfs $D/tmp $D/proot $D/dl; cd $D/dl
A=https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/aarch64
F=$(curl -fsSL $A/latest-releases.yaml | grep -o 'alpine-minirootfs-[0-9.]*-aarch64.tar.gz' | head -1)
curl -fsSL $A/$F | tar xz -C $D/rootfs
printf 'nameserver 1.1.1.1\nnameserver 8.8.8.8\n' > $D/rootfs/etc/resolv.conf
# Termux's proot. Android has no xz: borrow Alpine's.
R=$D/rootfs; unxz_() { $R/lib/ld-musl-aarch64.so.1 --library-path $R/lib:$R/usr/lib $R/bin/busybox unxz; }
T=https://packages.termux.dev/apt/termux-main
curl -fsSL $T/dists/stable/main/binary-aarch64/Packages > index
for p in proot libtalloc libandroid-shmem; do
  curl -fsSL -o $p.deb $T/$(awk -v p=$p '$1=="Package:"{k=($2==p)} k&&$1=="Filename:"{print $2; exit}' index)
  o=$(grep -abo data.tar.xz $p.deb | head -1 | cut -d: -f1)
  tail -c +$((o+61)) $p.deb | unxz_ | tar x
done
U=data/data/com.termux/files/usr
cp -L $U/bin/proot $U/libexec/proot/loader $U/lib/*.so* $D/proot/; chmod 755 $D/proot/*
cat > $D/alpine <<'EOF'
#!/system/bin/sh
# Usage: alpine 'command'
D=/data/local/tmp/linux
unset LD_PRELOAD
export PROOT_TMP_DIR=$D/tmp PROOT_LOADER=$D/proot/loader LD_LIBRARY_PATH=$D/proot
exec $D/proot/proot --kill-on-exit -0 --link2symlink -r $D/rootfs \
  -b /dev -b /proc -b /sys -b /sdcard -b $D/tmp:/tmp \
  -w /root /usr/bin/env -i HOME=/root TERM=xterm LANG=C.UTF-8 \
  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  /bin/sh -c "$1"
EOF
chmod 755 $D/alpine; cd $D; rm -rf dl
./alpine 'apk add --no-progress git && ln /etc/hostname /tmp/l && rm /tmp/l && echo READY'
```

Done when it prints `READY`. Then `remember` the path and how to use it, so later conversations find it.

## Use

- `/data/local/tmp/linux/alpine 'cd /root/app && make'` runs a command; `apk add PACKAGE` installs.
- `/root/app` inside is `/data/local/tmp/linux/rootfs/root/app` outside: use that path with the file tools and `set_working_directory`. `/sdcard` is the phone's real storage.
- Every process ends with its `alpine` call. Run a server in the foreground of a call with `background=true`.

## Limits

- **Hard links** are emulated with hidden symlinks (`.l2s.*`): move or copy folders that contain them from inside Alpine, or they break.
- **Unix sockets** cannot be created (SELinux): make programs listen on `127.0.0.1`.
- **SysV shared memory** is missing: Postgres needs an `LD_PRELOAD` shim for `shmget`.
- Alpine uses **musl**: prefer its packages to downloaded binaries, which usually expect glibc.
- Root is simulated: no real mounts, no Docker.
