package app.dsh.mobile.engine

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Linux 容器包管理器 —— 只服务 Ubuntu 24.04 的 apt/dpkg。
 *
 * 安装走 [LinuxEnvironmentManager.installPackagesApt] 的两步法：
 * `apt-get -d install` 下载到 cache，再 `dpkg --force-not-root -i` + `configure -a`。
 * 本类只保留状态查询、卸载、搜索和结果包装；早期的 Alpine `apk` 路径已移除。
 */
class LinuxPackageManager(private val ctx: Context) {

    private val runner = LinuxContainerRunner.get(ctx)
    private val env = LinuxEnvironmentManager.get(ctx)

    private fun activeOption(): LinuxRootfsCatalog.Option = env.activeOption()

    private fun resolve(option: LinuxRootfsCatalog.Option?): LinuxRootfsCatalog.Option =
        option ?: activeOption()

    private val installedSnapshots = TargetScopedCache<String, InstalledSnapshot>(15_000L)

    // fix.6：key 必须含 flavor —— 同 family 不同 flavor（BASE/DEV…）的已装快照
    // 是不同的 dpkg 数据库视图，只用 family.id 会在 15s TTL 内互相污染（切换
    // 形态后短暂显示错误状态）。invalidate 同键删除，跨 flavor 误清方向保守。
    private fun cacheKey(option: LinuxRootfsCatalog.Option): String =
        option.family.id + ":" + option.flavor.id

    fun invalidate(option: LinuxRootfsCatalog.Option? = null) {
        installedSnapshots.remove(cacheKey(resolve(option)))
    }

    fun invalidateAll() {
        installedSnapshots.clear()
    }

    data class OpResult(
        val ok: Boolean,
        val packages: List<String>,
        val rawOutput: String,
    )

    data class InstalledSnapshot(
        val ok: Boolean,
        val packages: Map<String, String>,
        val error: String? = null,
    )

    /** Ubuntu 的索引刷新由 [LinuxEnvironmentManager.installPackagesApt] 内部完成。 */
    fun refreshIndex(
        force: Boolean = false,
        onLine: ((String) -> Unit)? = null,
        option: LinuxRootfsCatalog.Option? = null,
    ): OpResult = OpResult(true, emptyList(), "apt: index handled by installPackagesApt")

    fun install(
        packages: List<String>,
        timeoutMs: Long = 600_000L,
        onLine: ((String) -> Unit)? = null,
        option: LinuxRootfsCatalog.Option? = null,
    ): OpResult {
        if (packages.isEmpty()) return OpResult(true, emptyList(), "")
        val opt = resolve(option)
        val r = env.installPackagesApt(opt, packages, timeoutMs, onLine)
        runCatching { healPackageFiles(packages, opt) }
            .onFailure { Log.w(TAG, "post-apt heal failed: " + it.message) }
        invalidate(opt)
        Log.i(TAG, "apt install ${packages.joinToString(",")}: ok=${r.ok} target=${opt.family.id}")
        return OpResult(r.ok, packages, r.raw)
    }

    fun remove(
        packages: List<String>,
        timeoutMs: Long = 180_000L,
        onLine: ((String) -> Unit)? = null,
        option: LinuxRootfsCatalog.Option? = null,
    ): OpResult {
        if (packages.isEmpty()) return OpResult(true, emptyList(), "")
        val opt = resolve(option)
        val r = LinuxPkgLock.withLock {
            runner.run(
                "/usr/bin/apt-get",
                listOf(
                    "-o", "APT::Sandbox::User=",
                    "-o", "dpkg::options::=--force-not-root",
                    "remove", "-y",
                ) + packages,
                timeoutMs,
                skipReady = true,
                onLine = onLine,
                option = opt,
            )
        }
        invalidate(opt)
        return OpResult(r.ok, packages, r.combined())
    }

    private fun healPackageFiles(packages: List<String>, option: LinuxRootfsCatalog.Option) {
        val root = env.rootfsDir(option)
        val fixed = RootfsModes.repairExecBits(root)
        val relinked = RootfsModes.repairAbsoluteLinksDeep(root)
        if (fixed > 0 || relinked > 0) {
            Log.i(TAG, "post-apt heal: execBits=$fixed absoluteLinks=$relinked for ${packages.joinToString(",")}")
        }
    }

    fun snapshot(
        option: LinuxRootfsCatalog.Option? = null,
        force: Boolean = false,
    ): InstalledSnapshot {
        val opt = resolve(option)
        val key = cacheKey(opt)
        if (!force) installedSnapshots.get(key)?.let { return it }
        val map = ConcurrentHashMap<String, String>()
        val rq = runner.run(
            "/usr/bin/dpkg-query",
            listOf("-W", "-f=\${db:Status-Abbrev}\t\${Package}\t\${Version}\n"),
            60_000,
            skipReady = true,
            option = opt,
        )
        if (!rq.ok) {
            return InstalledSnapshot(
                false,
                emptyMap(),
                "dpkg-query failed rc=${rq.exitCode}: ${rq.combined().take(400)}",
            )
        }
        rq.stdout.lineSequence().forEach { line ->
            val parts = line.split('\t')
            if (parts.size >= 3 && parts[0].trim().startsWith("ii")) {
                val name = parts[1].trim()
                if (name.isNotEmpty()) map[name] = parts[2].trim()
            }
        }
        // 脚本型扩展（jadx/dex2jar/uv/Android SDK 等）不经过 dpkg，安装成功后由
        // LinuxExtensionBridge 写入 var/lib/dsh-ext/<id>/installed。把它们映射成
        // 虚拟包 dsh-script:<id>，后续 UI、/ext/list、health 与 repair 全部共用同一份
        // 已安装快照，不必再维护第二套状态源。
        val extDir = File(env.rootfsDir(opt), "var/lib/dsh-ext")
        extDir.listFiles()?.forEach { dir ->
            val marker = File(dir, "installed")
            if (dir.isDirectory && marker.isFile) {
                val version = runCatching {
                    marker.readText().lineSequence().firstOrNull()?.trim().orEmpty()
                }.getOrDefault("")
                map[LinuxExtensionBridge.SCRIPT_PREFIX + dir.name] =
                    version.ifBlank { "installed" }
            }
        }
        Log.i(TAG, "installed packages: ${map.size} (incl. script markers) target=$key")
        val snap = InstalledSnapshot(true, map)
        installedSnapshots.put(key, snap)
        return snap
    }

    fun installed(
        option: LinuxRootfsCatalog.Option? = null,
        force: Boolean = false,
    ): Map<String, String> = snapshot(option, force).packages

    fun search(
        keyword: String,
        limit: Int = 30,
        option: LinuxRootfsCatalog.Option? = null,
    ): List<String> {
        if (keyword.isBlank()) return emptyList()
        val opt = resolve(option)
        val ra = runner.run(
            "/usr/bin/apt-cache",
            listOf("search", keyword),
            60_000,
            skipReady = true,
            option = opt,
        )
        if (!ra.ok) return emptyList()
        return ra.stdout.lines()
            .map { it.substringBefore(" - ").trim() }
            .filter { it.isNotEmpty() }
            .take(limit)
    }

    fun isInstalled(pkg: String, option: LinuxRootfsCatalog.Option? = null): Boolean =
        installed(option).containsKey(pkg)

    fun installDevToolbox(
        timeoutMs: Long = 900_000L,
        option: LinuxRootfsCatalog.Option? = null,
    ): OpResult = install(listOf("git", "make", "python3"), timeoutMs, option = option)

    companion object {
        private const val TAG = "LinuxPkg"

        @Volatile
        private var instance: LinuxPackageManager? = null

        fun get(ctx: Context): LinuxPackageManager =
            instance ?: synchronized(this) {
                instance ?: LinuxPackageManager(ctx.applicationContext).also { instance = it }
            }
    }
}
