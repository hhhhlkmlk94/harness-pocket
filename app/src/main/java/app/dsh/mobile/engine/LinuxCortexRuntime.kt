package app.dsh.mobile.engine

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest

/**
 * DSH's rootfs-side setup for the borrowed Cortex v1.28.0 runtime.
 *
 * This replaces the old seccomp loader's runtime with Cortex's rootless
 * LD_PRELOAD hook: Ubuntu 24.04 / glibc 2.39 programs start through their own
 * ld.so with `libcortex-hook.so`, and the hook maps paths and shims Android's
 * forbidden syscalls.
 *
 * The setup is performed once for an existing rootfs and again after a rootfs
 * reinstall. It only touches files, never starts a guest program, so it is safe
 * before the launcher exists. The final `probe()` in the engine readiness path
 * proves that the resulting rootfs is actually executable.
 */
object LinuxCortexRuntime {
    private const val TAG = "LinuxCortex"

    /** Bump together with the borrowed hook binary. */
    const val VERSION = "cortex-v1.28.0-dsh2"

    const val HOOK_ASSET = "linux/libcortex-hook-arm64.so"

    // AGP stores a source .tar.gz asset in the APK as the uncompressed .tar
    // (the APK then compresses the tar as a whole).  Accept both names so a
    // plugin/debug build that leaves the gzip suffix untouched still works.
    const val DEVPKGS_ASSET = "linux/devpkgs-arm64.tar"
    const val DEVPKGS_ASSET_GZ = "linux/devpkgs-arm64.tar.gz"
    const val RUNNER_ASSET = "linux/dsh_linux.sh"

    const val HOOK_REL = "usr/lib/libcortex-hook.so"
    private const val RUNTIME_MARKER = "etc/dsh-cortex-runtime"
    private const val GLIBC_MARKER = "etc/dsh-cortex-glibc"
    private const val APT_PIN_FILE = "etc/apt/preferences.d/01dsh-cortex-pins"
    private const val HOOK_SIZE = 263_976L

    /**
     * fix.7：hook 资产的内容指纹（本树源码重建：v1.28.0 源 + DSH spawn/execveat 修复）。
     * 字节数可被「恰好同长度的坏资产」骗过，SHA-256 不可；与
     * scripts/probes/_test_cortex_runtime.py 的 A2 断言、scripts/verify-apk-assets.py
     * 的发布校验共用同一常量值。升级 hook 时必须与本文件 [VERSION]、
     * [HOOK_SIZE] 三处同步，且探针 A1/A2 会强制资产本身一致。重建命令见
     * third_party/cortex/README.md「Rebuild reference」。
     */
    private const val HOOK_SHA256 =
        "9c130f80c5e842626acbb9035dfdcff280a1ca0fcd0e3d6245ce4dce0596f65a"

    private val APT_PINS = """
        Explanation: Keep the Android-safe patched glibc; stock upgrades would restore syscalls blocked by Android's seccomp filter.
        Package: libc6 libc6-dev libc6-dbg
        Pin: release *
        Pin-Priority: -1

        Package: libc-bin
        Pin: release *
        Pin-Priority: -1

        Package: libc-dev-bin
        Pin: release *
        Pin-Priority: -1

        Package: locales
        Pin: release *
        Pin-Priority: -1
    """.trimIndent() + "\n"

    /**
     * Materialise one DSH bind alias inside the rootfs as a symlink to its host
     * directory. Cortex's hook passes `/data` and `/storage` through natively, so
     * identity binds (`/data/...` -> `/data/...`) need no work. DSH's virtual
     * aliases (`/eng`, `/ws`, `/dsh`) become host-path symlinks under the rootfs.
     *
     * Returns false when a non-symlink file/directory already occupies the alias
     * (the old seccomp mount table could shadow a real path; replacing a real
     * directory here would destroy rootfs content).
     */
    fun ensureAlias(rootfs: File, guestPath: String, host: File): Boolean {
        if (guestPath == host.absolutePath) return true
        if (!guestPath.startsWith("/") || guestPath == "/") return false
        val link = File(rootfs, guestPath.trimStart('/'))
        return try {
            val p = link.toPath()
            if (Files.isSymbolicLink(p)) {
                val current = runCatching { Files.readSymbolicLink(p).toString() }.getOrNull()
                if (current == host.absolutePath) return true
            } else if (link.exists()) {
                Log.w(TAG, "bind alias $guestPath is occupied by a real path in rootfs")
                return false
            }
            link.parentFile?.mkdirs()
            Files.deleteIfExists(p)
            Files.createSymbolicLink(p, Paths.get(host.absolutePath))
            Log.i(TAG, "bind alias $guestPath -> ${host.absolutePath}")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "bind alias $guestPath failed: ${t.message}")
            false
        }
    }

    /**
     * Materialise the DSH aliases that Cortex cannot infer from a host path:
     * `/eng`, `/ws` and `/dsh`. Only existing host directories are linked.
     * Returns false when an alias is occupied by a real rootfs path, so the
     * readiness path can report the conflict instead of silently losing data.
     */
    fun ensureAliases(ctx: Context, rootfs: File): Boolean {
        if (!rootfs.isDirectory) return false
        val aliases = listOf(
            "/eng" to EngineConfig.engineRoot(ctx),
            "/ws" to EngineConfig.workspaces(ctx),
            "/dsh" to EngineConfig.dshHome(ctx),
        )
        var ok = true
        for ((guest, host) in aliases) {
            if (!host.isDirectory) continue
            if (!ensureAlias(rootfs, guest, host)) ok = false
        }
        return ok
    }

    /** Cortex's hook source is arm64-only in this build. */
    fun isSupportedAbi(): Boolean {
        val abi = runCatching { Build.SUPPORTED_ABIS.firstOrNull() }.getOrNull() ?: return false
        return abi == "arm64-v8a" || abi == "aarch64"
    }

    /**
     * Ensure hook + glibc patch + apt pins + `libc6-dev` overlay are present.
     *
     * @param extractTar extracts an uncompressed tar (the overlay is decompressed by
     *   [CortexDevPackages]) into the rootfs; supplied by [LinuxEnvironmentManager].
     */
    fun ensure(
        ctx: Context,
        root: File,
        option: LinuxRootfsCatalog.Option,
        extractTar: (File, File) -> Boolean,
        log: (String) -> Unit = {},
    ): Boolean {
        if (!isSupportedAbi()) {
            log("Cortex runtime requires arm64 devices")
            return false
        }
        if (!root.isDirectory) {
            log("rootfs does not exist: ${root.absolutePath}")
            return false
        }

        val marker = File(root, RUNTIME_MARKER)
        val previousVersion = runCatching { marker.readText().trim() }.getOrDefault("")
        val hook = File(root, HOOK_REL)
        if (previousVersion != VERSION || !hook.isFile || hook.length() != HOOK_SIZE) {
            if (!deployHook(ctx, hook)) return false
        }

        if (!writePins(root)) return false
        if (!ensureGlibc(root, option, log)) return false

        var overlay = CortexDevPackages.ensureInstalled(
            root = root,
            tmpDir = ctx.cacheDir,
            openOverlay = {
                listOf(DEVPKGS_ASSET, DEVPKGS_ASSET_GZ).asSequence()
                    .mapNotNull { name -> runCatching { ctx.assets.open(name) }.getOrNull() }
                    .firstOrNull()
            },
            extract = extractTar,
            log = log,
        )
        if (overlay.result == CortexDevPackages.Result.BUSY) {
            // fix.6：BUSY 是「可重试的软失败」，不是环境坏。并发窗口两种成因：
            //   · 另一线程正持进程内锁解 overlay（秒级）；
            //   · 容器内 apt 正占着 dpkg 文件锁。
            // 旧实现把 BUSY 归入失败分支 → readiness 判 Unavailable，UI 刷新与
            // AgentBridge 并发冷启时后到者直接被判死，还可能反复重撞。先短暂
            // 等一次再试；仍 BUSY 则放行 —— overlay 是 libc6-dev 头文件，轻量
            // 命令（probe、sh -c）不依赖它，真正写 dpkg 状态的操作由 dpkg/apt
            // 自己的文件锁兜底。
            runCatching { Thread.sleep(300) }
            overlay = CortexDevPackages.ensureInstalled(
                root = root,
                tmpDir = ctx.cacheDir,
                openOverlay = {
                    listOf(DEVPKGS_ASSET, DEVPKGS_ASSET_GZ).asSequence()
                        .mapNotNull { name -> runCatching { ctx.assets.open(name) }.getOrNull() }
                        .firstOrNull()
                },
                extract = extractTar,
                log = log,
            )
        }
        if (overlay.result != CortexDevPackages.Result.INSTALLED &&
            overlay.result != CortexDevPackages.Result.ALREADY_DONE &&
            overlay.result != CortexDevPackages.Result.NOT_NEEDED &&
            overlay.result != CortexDevPackages.Result.BUSY
        ) {
            log("dev package overlay failed: $overlay")
            return false
        }

        if (!ensureAliases(ctx, root)) {
            log("a DSH bind alias is occupied by a real rootfs path")
            return false
        }

        // Cortex redirects /dev/shm to <root>/tmp/shm; X11 and DBus also expect
        // <root>/dev/shm to exist when a caller passes the host path through.
        for (rel in listOf("tmp/shm", "dev/shm")) {
            val dir = File(root, rel)
            runCatching {
                if (!dir.isDirectory) dir.mkdirs()
                dir.setReadable(true, false)
                dir.setWritable(true, false)
                dir.setExecutable(true, false)
            }.onFailure { Log.w(TAG, "cannot prepare $rel: ${it.message}") }
        }

        if (previousVersion != VERSION) {
            runCatching {
                marker.parentFile?.mkdirs()
                marker.writeText("$VERSION\n${System.currentTimeMillis()}\n")
            }.onFailure {
                log("could not write runtime marker: ${it.message}")
                return false
            }
            log("Cortex runtime $VERSION installed at ${root.absolutePath}")
        }
        return true
    }

    private fun deployHook(ctx: Context, dst: File): Boolean {
        return try {
            dst.parentFile?.mkdirs()
            val tmp = File(dst.parentFile, dst.name + ".tmp")
            ctx.assets.open(HOOK_ASSET).use { input ->
                tmp.outputStream().use { output ->
                    // 流式复制时同步算 SHA-256：字节数可被同长度的坏资产骗过，
                    // 内容哈希不可（fix.6）。与 HOOK_SHA256 常量、探针 A2、
                    // verify-apk-assets.py 三方共用同一指纹。
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        digest.update(buf, 0, n)
                        output.write(buf, 0, n)
                    }
                    val sha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (sha != HOOK_SHA256) {
                        tmp.delete()
                        Log.e(TAG, "hook asset sha256 mismatch: expected $HOOK_SHA256")
                        return false
                    }
                }
            }
            if (tmp.length() != HOOK_SIZE) {
                tmp.delete()
                Log.e(TAG, "hook asset size mismatch: ${tmp.length()} != $HOOK_SIZE")
                return false
            }
            tmp.setReadable(true, false)
            if (!CortexLinkerPatcher.atomicReplace(tmp, dst)) {
                tmp.delete()
                Log.e(TAG, "cannot replace hook at ${dst.absolutePath}")
                return false
            }
            Log.i(TAG, "Cortex hook installed: ${dst.absolutePath} (${dst.length()} bytes)")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "hook install failed", t)
            false
        }
    }

    private fun writePins(root: File): Boolean {
        return try {
            val f = File(root, APT_PIN_FILE)
            if (!f.isFile || f.readText() != APT_PINS) {
                f.parentFile?.mkdirs()
                f.writeText(APT_PINS)
                Log.i(TAG, "wrote $APT_PIN_FILE")
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "apt pin write failed", t)
            false
        }
    }

    /**
     * Patch glibc's early `set_robust_list`, `clone3` and `rseq` calls before the
     * preload library can run. A signature of the patched files lets us detect
     * an apt upgrade that replaced them despite the apt pin.
     */
    private fun ensureGlibc(
        root: File,
        option: LinuxRootfsCatalog.Option,
        log: (String) -> Unit,
    ): Boolean {
        val marker = File(root, GLIBC_MARKER)
        val wanted = glibcSignature(root, option)
        val previous = runCatching { marker.readText().trim() }.getOrDefault("")
        if (previous == wanted) return true

        // fix.6：patch 结果按三态判定，旧实现（`patched <= 0` 即失败）有两个死局：
        //   ① 部分文件写盘失败也被折叠进总数，只要有一个成功就写下「全部文件当前
        //      签名」的 marker —— 半 patch 状态被永久固化，未 patch 的 glibc 在
        //      Android seccomp 下触发 SIGSYS 且无自愈路径；
        //   ② marker 丢失（用户清理/备份恢复）后，所有文件已 patch 过，二遍扫描
        //      零命中 → 旧实现报「无 eligible 调用点」拒绝，环境已完全可用却每次
        //      冷启都失败，报错文案与真实状态相反。
        // 新判定：无候选文件才硬失败；有写盘失败则不写 marker 下一轮重试；
        // 「扫过但零命中」视为已 patch 放行，最终可执行性由 probe() 兜底证明。
        val outcome = CortexLinkerPatcher.patchAllDynamicLinkers(root)
        if (outcome.eligible <= 0) {
            log("glibc patch found no eligible ld/libc files; refusing an unpatched rootfs")
            return false
        }
        if (outcome.writeFailures > 0) {
            // 关键：不写 marker。marker 落盘后下一次 ensureGlibc 会因签名一致直接
            // 跳过，半 patch 状态就再也修不回来了；保持未写，下一次 ensure 重试。
            log(
                "glibc patch write failed for " + outcome.writeFailures +
                    " file(s); marker not written, will retry on next ensure",
            )
            return false
        }
        val after = glibcSignature(root, option)
        runCatching {
            marker.parentFile?.mkdirs()
            marker.writeText(after + "\n")
        }.onFailure {
            log("could not write glibc marker: ${it.message}")
            return false
        }
        log(
            if (outcome.patchedSites > 0) {
                "patched " + outcome.patchedSites + " glibc syscall site(s) for Android seccomp"
            } else {
                "glibc call sites already patched (marker was missing); verified " +
                    outcome.eligible + " file(s)"
            },
        )
        return true
    }

    private fun glibcSignature(root: File, option: LinuxRootfsCatalog.Option): String {
        fun statSig(f: File?): String = if (f == null || !f.isFile) "missing" else "${f.length()}:${f.lastModified()}"
        val ld = runCatching { File(root, option.interpPath.trimStart('/')).canonicalFile }.getOrNull()
        val libc = listOf(
            "usr/lib/aarch64-linux-gnu/libc.so.6",
            "lib/aarch64-linux-gnu/libc.so.6",
        ).map { File(root, it) }.firstOrNull { it.isFile }
            ?.let { runCatching { it.canonicalFile }.getOrNull() }
        return "v1\nld=${statSig(ld)}\nlibc=${statSig(libc)}"
    }
}
