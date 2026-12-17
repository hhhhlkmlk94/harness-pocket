#!/system/bin/sh
# dsh-linux-runner-cortex-v1
#
# DSH Linux Workspace launcher for the Cortex v1.28.0 rootless glibc runtime.
# CLI: dsh_linux [-m guest:host]... <host-rootfs> <guest-interp> <guest-program> [args...]
#
# The -m bind entries are kept in the CLI for compatibility with the existing callers.
# The guest aliases (/eng, /ws, /dsh) are materialised as symlinks by the app; Cortex's
# root-less hook maps the rest of the rootfs itself. Every real execution starts with
# Ubuntu's ld.so and the Cortex preload library, so no seccomp/ptrace loader is involved.

while [ "$#" -gt 0 ] && [ "$1" = "-m" ]; do
  [ "$#" -ge 2 ] || exit 64
  shift 2
done

if [ "$#" -lt 3 ]; then
  printf '%s\n' "dsh_linux: usage: dsh_linux [-m guest:host]... rootfs interp program [args...]" >&2
  exit 64
fi

ROOTFS="$1"
INTERP="$2"
GUEST="$3"
shift 3

case "$ROOTFS" in
  */) ROOTFS="${ROOTFS%/}" ;;
esac
[ -n "$ROOTFS" ] || ROOTFS="/"

# dsh_pty_exec runs as a bionic host helper; Cortex's exec wrapper prefixes the
# Android system directories to PATH while handing the helper a clean environment.
# Remove that host-only prefix before entering the Ubuntu environment.
case "$PATH" in
  "/system/bin:/system/xbin:/sbin:/vendor/bin:"*)
    PATH="${PATH#/system/bin:/system/xbin:/sbin:/vendor/bin:}"
    ;;
esac
export PATH

export CORTEX_ROOT="$ROOTFS"
export LD_PRELOAD="$ROOTFS/usr/lib/libcortex-hook.so"
export LD_LIBRARY_PATH="$ROOTFS/lib/aarch64-linux-gnu:$ROOTFS/usr/lib/aarch64-linux-gnu:$ROOTFS/lib:$ROOTFS/usr/lib:$ROOTFS/usr/local/lib:$ROOTFS/usr/lib/systemd:$ROOTFS/lib/systemd:$ROOTFS/usr/lib/aarch64-linux-gnu/systemd:$ROOTFS/lib/aarch64-linux-gnu/systemd"
export GLIBC_TUNABLES=glibc.pthread.rseq=0
# Same Android-safe defaults Cortex installs in /etc/profile.d: package
# maintainer scripts must not prompt, and Go programs must use the libc
# resolver (the pure-Go resolver issues raw syscalls that bypass the hook).
export DEBIAN_FRONTEND=noninteractive
export DEBCONF_FRONTEND=noninteractive
export DEBCONF_NONINTERACTIVE_SEEN=true
export DPKG_DEB_THREADS_MAX=1
export XZ_OPT=-T1
export XZ_DEFAULTS=-T1
export TAR_OPTIONS=--no-same-owner
export GODEBUG="${GODEBUG:-netdns=cgo}"

# Run the target through the hooked guest shell. This also lets Cortex's exec hook
# handle scripts, static binaries and the Android-safe glibc syscall shims after the
# initial preload. The shell uses exec, so no extra process remains.
exec "$ROOTFS$INTERP" --argv0 sh "$ROOTFS/bin/sh" -c 'exec "$0" "$@"' "$GUEST" "$@"
