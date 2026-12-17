package app.dsh.mobile.engine

import android.content.Context
import android.util.Log
import app.dsh.mobile.R
import java.io.File

/**
 * Linux rootfs 目录 —— 只保留联网下载的 Ubuntu 24.04 (glibc / APT)。
 *
 * 早期版本同时提供随包 Alpine（musl / APK）和两种 Alpine 版本；项目现在只跑
 * Ubuntu：一套 rootfs、一个包管理器（apt/dpkg）、一个 Node 来源（官方 tarball）。
 * 随包的 Alpine 根文件系统、APK 索引快照和 Alpine 专用安装路径已经移除。
 *
 * 上层仍通过 [Option] 读取 interp 路径、镜像来源和安装配置，因此运行器与 UI
 * 不需要知道具体发行版名。
 */
object LinuxRootfsCatalog {

    private const val TAG = "LinuxRootfsCatalog"

    /** 只保留 Ubuntu；旧偏好里的 alpine/alpine323 会被 [active] 忽略并回落到默认项。 */
    enum class Family(val id: String) {
        UBUNTU("ubuntu"),
        ;

        val libc: String get() = "glibc"
    }

    /** 唯一保留的包管理器实现。 */
    enum class PackageManager { APT }

    /** 归档格式（Ubuntu base 使用 tar.gz；保留 xz 分支供兼容）。 */
    enum class ArchiveFormat { TAR_GZ, TAR_XZ }

    /** rootfs 下载来源：所有镜像指向同一份上游归档，sha256 固定校验。 */
    sealed class RootfsSource {
        data class Remote(
            val urls: List<String>,
            val sha256: String,
            val compressedBytes: Long,
            val extractedBytes: Long,
            val format: ArchiveFormat,
        ) : RootfsSource()
    }

    /** 引擎 Node 的唯一来源：官方 linux-<arch> tarball（Ubuntu 24.04 仓库的 18.x 太旧）。 */
    enum class NodeStrategy { OFFICIAL_TARBALL }

    /** 同一 Ubuntu rootfs 的预装包形态。现在只剩基础形态。 */
    enum class Flavor(
        val id: String,
        val label: String,
        val extraDownloadBytes: Long,
        val extraExtractBytes: Long,
        val useCaseRes: Int,
        val extraPackages: List<String>,
    ) {
        BASE(
            "base", "", 0L, 0L,
            R.string.linux_flavor_base_use,
            emptyList(),
        ),
    }

    data class Option(
        val family: Family,
        val displayName: String,
        val versionLabel: String,
        val libc: String,
        val pkgManager: PackageManager,
        val source: RootfsSource,
        /** 容器内动态链接器绝对路径（按设备 ABI 选择）。 */
        val interpPath: String,
        val installCommand: String,
        val nodeStrategy: NodeStrategy,
        val needsGlibcQuirks: Boolean,
        val isDefault: Boolean = false,
        val flavor: Flavor = Flavor.BASE,
    )

    fun availableOnThisAbi(@Suppress("UNUSED_PARAMETER") flavor: Flavor): Boolean = IS_ARM64

    /** Node 官方预编译 tarball（glibc；架构随设备） */
    data class NodeTarball(
        val version: String,
        val urls: List<String>,
        val sha256: String,
        val bytes: Long,
        val installDir: String,
    )

    private val IS_ARM64: Boolean = run {
        val abi = runCatching { android.os.Build.SUPPORTED_ABIS.firstOrNull() }.getOrNull()
        abi == null || abi == "arm64-v8a" || abi == "aarch64"
    }

    val nodeTarball = NodeTarball(
        version = "24.9.0",
        urls = listOf(
            "https://cdn.npmmirror.com/binaries/node/v24.9.0/node-v24.9.0-linux-arm64.tar.xz",
            "https://registry.npmmirror.com/-/binary/node/v24.9.0/node-v24.9.0-linux-arm64.tar.xz",
            "https://nodejs.org/dist/v24.9.0/node-v24.9.0-linux-arm64.tar.xz",
        ),
        sha256 = if (IS_ARM64)
            "5a5b1dc4906e891a655d2f0689db664879724f2d9e63309486fd588172a052bc"
        else
            "f52ec50e959d72d5c680d9731420b2661cd2a8070e94c7369b6ddfcd8b7278be",
        bytes = if (IS_ARM64) 31_085_180L else 32_131_120L,
        installDir = "/opt/node",
    )

    const val GLIBC_NODE_PATH = "/opt/node/bin/node"

    /** 唯一的 Ubuntu 选项：首次使用需要联网下载约 30MB 的官方 base 归档。 */
    val options: List<Option> = listOf(
        Option(
            family = Family.UBUNTU,
            displayName = "Ubuntu",
            versionLabel = "24.04 base",
            libc = "glibc 2.39",
            pkgManager = PackageManager.APT,
            source = RootfsSource.Remote(
                urls = if (IS_ARM64) listOf(
                    "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                    "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                    "https://mirrors.ustc.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                    "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz",
                ) else listOf(
                    "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
                    "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
                    "https://mirrors.ustc.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
                    "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
                ),
                sha256 = if (IS_ARM64)
                    "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
                else
                    "e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86",
                compressedBytes = if (IS_ARM64) 29_936_675L else 30_028_293L,
                extractedBytes = 100_784_109L,
                format = ArchiveFormat.TAR_GZ,
            ),
            interpPath = "/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
            installCommand = "apt-get install",
            nodeStrategy = NodeStrategy.OFFICIAL_TARBALL,
            needsGlibcQuirks = true,
            isDefault = true,
        ),
    )

    /**
     * 可选 x86_64/QEMU 支持使用的 amd64 最小 sysroot。
     * 与 Ubuntu amd64 主选项同源；只由用户显式触发下载，不参与默认部署。
     */
    fun amd64BaseSource(): RootfsSource.Remote = RootfsSource.Remote(
        urls = listOf(
            "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
            "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
            "https://mirrors.ustc.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-amd64.tar.gz",
        ),
        sha256 = "e77b6f10c2590cef872b33ee9f635a0e3fd1f57fb074c0e52b5c7f56147a0c86",
        compressedBytes = 30_028_293L,
        extractedBytes = 100_784_109L,
        format = ArchiveFormat.TAR_GZ,
    )

    const val QEMU_AMD64_SYSROOT = "/opt/dsh-amd64"

    val catalog: List<Option> = options
    val usableCatalog: List<Option> = options

    fun findExact(family: String?, flavor: String?): Option? {
        val fam = family ?: return null
        return catalog.firstOrNull {
            it.family.id == fam && it.flavor.id == (flavor ?: Flavor.BASE.id)
        }
    }

    fun find(id: String?): Option? = id?.let { i -> options.firstOrNull { it.family.id == i } }

    fun byFamily(family: Family): Option =
        options.firstOrNull { it.family == family } ?: error("no option for ${family.id}")

    val defaultOption: Option = options.firstOrNull { it.isDefault } ?: options.first()

    fun active(ctx: Context): Option {
        val hit = find(prefs(ctx).getString(KEY_ACTIVE, null))
        if (hit != null) return hit.copy(flavor = Flavor.BASE)
        return defaultOption
    }

    fun setActive(ctx: Context, family: Family) {
        prefs(ctx).edit().putString(KEY_ACTIVE, family.id).apply()
        Log.i(TAG, "active rootfs -> ${family.id}")
    }

    fun clearActive(ctx: Context) {
        prefs(ctx).edit().remove(KEY_ACTIVE).remove(KEY_ACTIVE_FLAVOR).apply()
        Log.i(TAG, "active rootfs cleared")
    }

    fun setActiveExact(ctx: Context, family: Family, flavor: Flavor) {
        prefs(ctx).edit()
            .putString(KEY_ACTIVE, family.id)
            .putString(KEY_ACTIVE_FLAVOR, Flavor.BASE.id)
            .apply()
        Log.i(TAG, "active -> ${family.id}/${Flavor.BASE.id}")
    }

    fun setActiveFlavor(ctx: Context, flavor: Flavor) {
        prefs(ctx).edit().putString(KEY_ACTIVE_FLAVOR, Flavor.BASE.id).apply()
    }

    fun activeFlavor(ctx: Context): Flavor = Flavor.BASE

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun rootfsDir(ctx: Context, option: Option): File = File(distrosDir(ctx), option.family.id)

    fun distrosDir(ctx: Context): File = File(File(ctx.filesDir, "linux"), "distros")

    /** Ubuntu 24.04 的 deb822 软件源（清华镜像，arm64 走 ubuntu-ports、amd64 走 ubuntu）。 */
    fun aptSources(option: Option): List<String> = listOf(
        "Types: deb",
        "URIs: http://mirrors.tuna.tsinghua.edu.cn/" +
            (if (IS_ARM64) "ubuntu-ports" else "ubuntu") + "/",
        "Suites: noble noble-updates",
        "Components: main universe",
        "Trusted: yes",
    )

    val APT_SOURCES_REL: String = "etc/apt/sources.list.d/ubuntu.sources"

    val APT_CONF: List<String> = listOf(
        "Acquire::ForceIPv4 \"true\";",
        // APT's own seccomp filter is stacked on Android's app filter and kills
        // its http/https/gpgv methods under Cortex.  Keep the sandbox user
        // disabled (dpkg still needs --force-not-root) and let Cortex's hook
        // provide the uid/chown emulation.  GPG signature checks stay enforced.
        "APT::Sandbox::User \"root\";",
        "APT::Sandbox::Seccomp \"false\";",
        "Acquire::AllowInsecureRepositories \"false\";",
        "Acquire::AllowDowngradeToInsecureRepositories \"false\";",
        "APT::Get::AllowUnauthenticated \"false\";",
        "Acquire::Languages \"none\";",
        "Acquire::GzipIndexes \"true\";",
        "DPkg::Options {\"--force-not-root\";};",
        "DPkg::Options {\"--force-confdef\";};",
        "DPkg::Options {\"--force-confold\";};",
        "DPkg::Options {\"--force-unsafe-io\";};",
    )

    /**
     * 部署后执行的 glibc 适配脚本：ldconfig 静态 PIE 在无 chroot 运行器下会段错误，
     * 用空脚本 divert 掉；同时清理 apt 半成品索引。
     */
    fun glibcQuirksScript(): String = buildString {
        appendLine("set -e")
        appendLine("if [ -e /usr/sbin/ldconfig.dshreal ] || [ ! -e /usr/sbin/ldconfig.real ]; then")
        appendLine("  :")
        appendLine("else")
        appendLine("  dpkg-divert --add --no-rename --divert /usr/sbin/ldconfig.dshreal /usr/sbin/ldconfig.real")
        appendLine("  mv -f /usr/sbin/ldconfig.real /usr/sbin/ldconfig.dshreal 2>/dev/null || true")
        appendLine("  printf '#!/bin/sh\\nexit 0\\n' > /usr/sbin/ldconfig.real")
        appendLine("  chmod 755 /usr/sbin/ldconfig.real")
        appendLine("fi")
        appendLine("if [ -e /usr/sbin/ldconfig.dshreal ]; then")
        appendLine("  printf '#!/bin/sh\\nexit 0\\n' > /usr/sbin/ldconfig.real")
        appendLine("  chmod 755 /usr/sbin/ldconfig.real")
        appendLine("fi")
        appendLine("rm -rf /var/lib/apt/lists/partial 2>/dev/null || true")
        appendLine("mkdir -p /var/lib/apt/lists/partial 2>/dev/null || true")
        appendLine("exit 0")
    }

    fun postInstallArgv(option: Option): List<List<String>> = when (option.pkgManager) {
        PackageManager.APT -> listOf(
            listOf("/bin/sh", "/etc/dsh-glibc-quirks.sh"),
            listOf("/usr/bin/dpkg", "--force-not-root", "--configure", "-a"),
        )
    }

    private const val PREFS = "dsh_linux_rootfs"
    private const val KEY_ACTIVE = "active_family"
    private const val KEY_ACTIVE_FLAVOR = "active_flavor"
}
