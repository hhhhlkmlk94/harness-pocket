package app.dsh.mobile.engine

import android.content.Context
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * 扩展中心的 Linux 模式适配层（Ubuntu 24.04）。
 *
 * 不再维护 Termux→Alpine/Ubuntu 的包名映射表：每个条目在
 * `assets/linux/ubuntu-recipes.json` 里有一份明确配方：
 * id、apt 包集合、可选版本各自的包集合、安装命令和 dpkg 校验命令。
 * Linux 模式下状态/安装/卸载/健康检查都只读配方的包集合。
 *
 * 原生模式仍由 [ExtensionManager] 处理 Termux 扩展，本文件不参与。
 */
object LinuxExtensionBridge {

    private const val TAG = "LinuxExt"
    private const val RECIPE_ASSET = "linux/ubuntu-recipes.json"

    internal data class RecipeVersion(
        val id: String,
        val label: String,
        val packages: List<String>,
        val install: List<String>,
        val verify: List<String>,
        val unavailable: String?,
    )

    internal data class Recipe(
        val id: String,
        val packages: List<String>,
        val requires: List<String>,
        val versions: List<RecipeVersion>,
        val install: List<String>,
        val verify: List<String>,
        val bins: List<String>,
        val partial: List<String>,
        val unavailable: String?,
        val version: String,
        val remove: List<String>,
    )

    /**
     * 非 apt 工具用虚拟包名 `dsh-script:<recipe-id>` 表示。
     *
     * 这类条目仍通过扩展中心安装/删除/探活，但实际执行的是配方里的命令
     * （例如下载 jadx、dex2jar、uv 或 Android SDK 归档）。安装成功后写入
     * rootfs 标记，由 [LinuxPackageManager.snapshot] 合并进已安装表，
     * 因而 UI、/ext/list、健康检查和修复链路沿用同一套状态机。
     */
    internal const val SCRIPT_PREFIX = "dsh-script:"

    internal fun isScriptPackage(pkg: String): Boolean = pkg.startsWith(SCRIPT_PREFIX)

    private fun scriptRecipeId(pkg: String): String = pkg.removePrefix(SCRIPT_PREFIX)

    private fun parseList(o: JSONObject, key: String): List<String> {
        val a = o.optJSONArray(key) ?: return emptyList()
        val out = ArrayList<String>(a.length())
        for (i in 0 until a.length()) {
            val s = a.optString(i).trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun parseRecipes(text: String): Map<String, Recipe> {
        val arr = JSONObject(text).getJSONArray("recipes")
        val out = HashMap<String, Recipe>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val id = o.optString("id").trim()
            if (id.isEmpty()) continue
            val versions = ArrayList<RecipeVersion>()
            val va = o.optJSONArray("versions")
            if (va != null) {
                for (j in 0 until va.length()) {
                    val vo = va.getJSONObject(j)
                    versions.add(
                        RecipeVersion(
                            id = vo.optString("id").trim(),
                            label = vo.optString("label").trim(),
                            packages = parseList(vo, "packages"),
                            install = parseList(vo, "install"),
                            verify = parseList(vo, "verify"),
                            unavailable = vo.optString("unavailable").takeIf { it.isNotBlank() },
                        )
                    )
                }
            }
            out[id] = Recipe(
                id = id,
                packages = parseList(o, "packages"),
                requires = parseList(o, "requires"),
                versions = versions,
                install = parseList(o, "install"),
                verify = parseList(o, "verify"),
                bins = parseList(o, "bins"),
                partial = parseList(o, "partial"),
                unavailable = o.optString("unavailable").takeIf { it.isNotBlank() },
                version = o.optString("version").trim(),
                remove = parseList(o, "remove"),
            )
        }
        return out
    }

    @Volatile
    private var cachedApp: Context? = null
    @Volatile
    private var cachedRecipes: Map<String, Recipe>? = null
    @Volatile
    private var testRecipes: Map<String, Recipe>? = null

    internal fun installTestRecipes(json: String) {
        testRecipes = parseRecipes(json)
    }

    internal fun installTestRecipes(recipes: Map<String, Recipe>) {
        testRecipes = recipes
    }

    internal fun clearTestRecipes() {
        testRecipes = null
    }

    private fun recipes(ctx: Context?): Map<String, Recipe>? {
        testRecipes?.let { return it }
        if (ctx == null) return null
        val app = ctx.applicationContext
        cachedRecipes?.let { if (cachedApp === app) return it }
        synchronized(this) {
            cachedRecipes?.let { if (cachedApp === app) return it }
            val loaded = parseRecipes(app.assets.open(RECIPE_ASSET).bufferedReader().use { it.readText() })
            cachedApp = app
            cachedRecipes = loaded
            return loaded
        }
    }

    private fun recipe(ctx: Context?, ext: ExtensionManager.Extension): Recipe? =
        recipes(ctx)?.get(ext.id)

    private fun recipeVersion(ctx: Context?, ext: ExtensionManager.Extension, versionId: String?): RecipeVersion? {
        if (versionId.isNullOrBlank()) return null
        return recipe(ctx, ext)?.versions?.firstOrNull { it.id == versionId }
    }

    /** 当前容器只有 Ubuntu。 */
    fun activeFamily(@Suppress("UNUSED_PARAMETER") ctx: Context): LinuxRootfsCatalog.Family =
        LinuxRootfsCatalog.Family.UBUNTU

    /**
     * 一条扩展在 Ubuntu 配方中的 apt 包列表。
     * [versionId] 为空表示默认版；未知版本返回空列表（用 [resolvePackages] 区分未知）。
     */
    fun packagesOf(
        ext: ExtensionManager.Extension,
        versionId: String? = null,
        @Suppress("UNUSED_PARAMETER") family: LinuxRootfsCatalog.Family = LinuxRootfsCatalog.Family.UBUNTU,
        ctx: Context? = null,
    ): List<String> {
        val r = recipe(ctx, ext) ?: return emptyList()
        if (versionId.isNullOrBlank()) return r.packages
        return r.versions.firstOrNull { it.id == versionId }?.packages ?: emptyList()
    }

    /** 该条目在 Ubuntu 下是否整体可装；null = 可装。 */
    fun unavailableReason(
        ext: ExtensionManager.Extension,
        family: LinuxRootfsCatalog.Family,
        versionId: String? = null,
        ctx: Context? = null,
    ): String? {
        val r = recipe(ctx, ext)
            ?: return "no Ubuntu recipe for this entry"
        if (r.unavailable != null && versionId.isNullOrBlank()) return r.unavailable
        if (!versionId.isNullOrBlank()) {
            if (ext.versions.none { it.id == versionId }) return "unknown version: $versionId"
            val v = r.versions.firstOrNull { it.id == versionId }
                ?: return "version $versionId is not in the Ubuntu recipe"
            if (v.packages.isEmpty()) return v.unavailable ?: "version $versionId has no Ubuntu packages"
            return null
        }
        if (r.packages.isEmpty()) return r.unavailable ?: "no packages in the Ubuntu recipe"
        return null
    }

    /** 可装、但有部分 Termux 包在 Ubuntu 中缺失时的提示。 */
    fun partialNote(
        ext: ExtensionManager.Extension,
        family: LinuxRootfsCatalog.Family,
        versionId: String? = null,
        ctx: Context? = null,
    ): String? {
        val r = recipe(ctx, ext) ?: return null
        if (r.partial.isEmpty()) return null
        return r.partial.joinToString(", ")
    }

    fun label(@Suppress("UNUSED_PARAMETER") family: LinuxRootfsCatalog.Family): String = "Ubuntu"

    /** 选中版本对应的 Ubuntu 包集合；未知版本返回 null（不能静默回落到默认版）。 */
    fun resolvePackages(
        ext: ExtensionManager.Extension,
        versionId: String?,
        family: LinuxRootfsCatalog.Family,
        ctx: Context? = null,
    ): List<String>? {
        val r = recipe(ctx, ext) ?: return emptyList()
        if (versionId.isNullOrBlank()) return r.packages
        val v = r.versions.firstOrNull { it.id == versionId } ?: return null
        return v.packages
    }

    /** 配方的安装命令（默认版或指定版本）；UI/诊断与探针共享同一份数据。 */
    fun installCommands(
        ext: ExtensionManager.Extension,
        versionId: String? = null,
        ctx: Context? = null,
    ): List<String> {
        val r = recipe(ctx, ext) ?: return emptyList()
        if (versionId.isNullOrBlank()) return r.install
        return r.versions.firstOrNull { it.id == versionId }?.install.orEmpty()
    }

    /** 配方的 dpkg 校验命令。 */
    fun verifyCommands(
        ext: ExtensionManager.Extension,
        versionId: String? = null,
        ctx: Context? = null,
    ): List<String> {
        val r = recipe(ctx, ext) ?: return emptyList()
        if (versionId.isNullOrBlank()) return r.verify
        return r.versions.firstOrNull { it.id == versionId }?.verify.orEmpty()
    }

    fun install(
        ctx: Context,
        ext: ExtensionManager.Extension,
        versionId: String? = null,
        onLine: ((String) -> Unit)? = null,
        option: LinuxRootfsCatalog.Option? = null,
    ): LinuxPackageManager.OpResult {
        val target = option ?: LinuxRootfsCatalog.active(ctx)
        unavailableReason(ext, target.family, versionId, ctx)?.let {
            return LinuxPackageManager.OpResult(false, emptyList(), "unavailable: $it")
        }
        val pkgs = resolvePackages(ext, versionId, target.family, ctx)
            ?: return LinuxPackageManager.OpResult(false, emptyList(), "version has no Ubuntu packages")
        if (pkgs.isEmpty()) {
            return LinuxPackageManager.OpResult(false, emptyList(), "no packages to install")
        }
        val recipeCmds = installCommands(ext, versionId, ctx)
        Log.i(TAG, "installing ${ext.id}${versionId?.let { ":$it" } ?: ""} as ${pkgs.joinToString(" ")}; recipe=${recipeCmds.joinToString(" ; ")}")
        return installResolvedPackages(ctx, pkgs, onLine = onLine, option = target)
    }

    /**
     * 批量安装入口：扩展中心「安装全部缺失」和修复共用。
     * apt 包合并成一次调用，脚本型配方按各自的虚拟包名依次执行。
     */
    fun installPackages(
        ctx: Context,
        packages: List<String>,
        timeoutMs: Long = 900_000L,
        onLine: ((String) -> Unit)? = null,
        option: LinuxRootfsCatalog.Option? = null,
    ): LinuxPackageManager.OpResult = installResolvedPackages(
        ctx,
        packages.distinct(),
        timeoutMs = timeoutMs,
        onLine = onLine,
        option = option ?: LinuxRootfsCatalog.active(ctx),
    )

    private fun installResolvedPackages(
        ctx: Context,
        packages: List<String>,
        timeoutMs: Long = 900_000L,
        onLine: ((String) -> Unit)? = null,
        option: LinuxRootfsCatalog.Option,
    ): LinuxPackageManager.OpResult {
        val out = StringBuilder()
        val aptPackages = packages.filterNot(::isScriptPackage)
        val scriptIds = packages.filter(::isScriptPackage).map(::scriptRecipeId).distinct()
        if (aptPackages.isNotEmpty()) {
            val r = LinuxPackageManager.get(ctx).install(
                aptPackages,
                timeoutMs = timeoutMs,
                onLine = onLine,
                option = option,
            )
            if (out.isNotEmpty()) out.append('\n')
            out.append(r.rawOutput)
            if (!r.ok) return LinuxPackageManager.OpResult(false, packages, out.toString())
        }
        for (id in scriptIds) {
            val r = runScriptRecipe(ctx, id, option, onLine)
            if (out.isNotEmpty()) out.append('\n')
            out.append(r.rawOutput)
            if (!r.ok) return LinuxPackageManager.OpResult(false, packages, out.toString())
        }
        LinuxPackageManager.get(ctx).invalidate(option)
        return LinuxPackageManager.OpResult(true, packages, out.toString().trim())
    }

    private fun markerFile(ctx: Context, id: String, option: LinuxRootfsCatalog.Option): File =
        File(LinuxEnvironmentManager.get(ctx).rootfsDir(option), "var/lib/dsh-ext/$id/installed")

    private fun markScriptInstalled(
        ctx: Context,
        id: String,
        version: String,
        option: LinuxRootfsCatalog.Option,
    ) {
        val marker = markerFile(ctx, id, option)
        marker.parentFile?.mkdirs()
        marker.writeText(version.ifBlank { "installed" } + "\n")
    }

    private fun scriptOutput(sb: StringBuilder, line: String) {
        if (line.isBlank()) return
        if (sb.isNotEmpty() && !sb.endsWith("\n")) sb.append('\n')
        sb.append(line.trimEnd()).append('\n')
    }

    private fun runScriptRecipe(
        ctx: Context,
        id: String,
        option: LinuxRootfsCatalog.Option,
        onLine: ((String) -> Unit)? = null,
    ): LinuxPackageManager.OpResult {
        val recipe = recipes(ctx)?.get(id)
            ?: return LinuxPackageManager.OpResult(false, listOf("$SCRIPT_PREFIX$id"), "unknown script recipe: $id")
        val packages = listOf("$SCRIPT_PREFIX$id")
        val sb = StringBuilder()
        val pm = LinuxPackageManager.get(ctx)
        if (recipe.requires.isNotEmpty()) {
            val req = pm.install(recipe.requires, timeoutMs = 900_000L, onLine = onLine, option = option)
            scriptOutput(sb, req.rawOutput)
            if (!req.ok) {
                return LinuxPackageManager.OpResult(false, packages, sb.toString().trim())
            }
        }
        if (id == QEMU_AMD64_RECIPE) {
            // fix.8：已就绪时不再 force 全量重拉（旧值 force=true 让「已安装→再点
            // 安装」每次都重新下载整个 amd64 rootfs 归档）。真需要重装走卸载后再装；
            // 归档损坏的场景由 ensureQemuAmd64 内部 marker/校验兜底。
            val q = LinuxEnvironmentManager.get(ctx).ensureQemuAmd64(force = false, onLine = onLine)
            scriptOutput(sb, q.raw)
            if (!q.ok) {
                return LinuxPackageManager.OpResult(false, packages, sb.toString().trim().ifBlank { q.detail })
            }
        } else {
            if (recipe.install.isEmpty()) {
                return LinuxPackageManager.OpResult(false, packages, "script recipe $id has no install commands")
            }
            val runner = LinuxContainerRunner.get(ctx)
            for (cmd in recipe.install) {
                scriptOutput(sb, "$ $cmd")
                val r = runner.run(
                    "/bin/sh",
                    listOf("-c", cmd),
                    timeoutMs = 900_000L,
                    onLine = onLine,
                    option = option,
                )
                scriptOutput(sb, r.combined())
                if (!r.ok) {
                    return LinuxPackageManager.OpResult(
                        false,
                        packages,
                        sb.toString().trim().ifBlank { "script command failed: $cmd" },
                    )
                }
            }
        }
        if (recipe.verify.isEmpty()) {
            return LinuxPackageManager.OpResult(false, packages, "script recipe $id has no verify commands")
        }
        val runner = LinuxContainerRunner.get(ctx)
        for (cmd in recipe.verify) {
            scriptOutput(sb, "$ $cmd")
            val r = runner.run(
                "/bin/sh",
                listOf("-c", cmd),
                120_000L,
                onLine = onLine,
                option = option,
            )
            scriptOutput(sb, r.combined())
            if (!r.ok) {
                return LinuxPackageManager.OpResult(
                    false,
                    packages,
                    sb.toString().trim().ifBlank { "script verification failed: $cmd" },
                )
            }
        }
        markScriptInstalled(ctx, id, recipe.version, option)
        scriptOutput(sb, "installed $id${recipe.version.takeIf { it.isNotBlank() }?.let { " $it" } ?: ""}")
        return LinuxPackageManager.OpResult(true, packages, sb.toString().trim())
    }

    fun remove(
        ctx: Context,
        ext: ExtensionManager.Extension,
        versionId: String? = null,
        onLine: ((String) -> Unit)? = null,
        option: LinuxRootfsCatalog.Option? = null,
    ): LinuxPackageManager.OpResult {
        val target = option ?: LinuxRootfsCatalog.active(ctx)
        val pkgs = resolvePackages(ext, versionId, target.family, ctx)
            ?: return LinuxPackageManager.OpResult(false, emptyList(), "unknown version")
        if (pkgs.isEmpty()) {
            return LinuxPackageManager.OpResult(false, emptyList(), "no packages to remove")
        }
        val out = StringBuilder()
        val aptPackages = pkgs.filterNot(::isScriptPackage)
        val scriptIds = pkgs.filter(::isScriptPackage).map(::scriptRecipeId).distinct()
        if (aptPackages.isNotEmpty()) {
            val r = LinuxPackageManager.get(ctx).remove(aptPackages, onLine = onLine, option = target)
            scriptOutput(out, r.rawOutput)
            if (!r.ok) return LinuxPackageManager.OpResult(false, pkgs, out.toString().trim())
        }
        val runner = LinuxContainerRunner.get(ctx)
        for (id in scriptIds) {
            val recipe = recipes(ctx)?.get(id)
            if (recipe != null) {
                for (cmd in recipe.remove) {
                    scriptOutput(out, "$ $cmd")
                    val r = runner.run(
                        "/bin/sh",
                        listOf("-c", cmd),
                        180_000L,
                        onLine = onLine,
                        option = target,
                    )
                    scriptOutput(out, r.combined())
                    if (!r.ok) {
                        return LinuxPackageManager.OpResult(false, pkgs, out.toString().trim())
                    }
                }
            }
            markerFile(ctx, id, target).parentFile?.deleteRecursively()
        }
        LinuxPackageManager.get(ctx).invalidate(target)
        return LinuxPackageManager.OpResult(true, pkgs, out.toString().trim().ifBlank { "removed ${pkgs.joinToString(" ")}" })
    }

    private const val QEMU_AMD64_RECIPE = "qemu-amd64"

    fun state(
        ctx: Context,
        ext: ExtensionManager.Extension,
        installed: Map<String, String>? = null,
        versionId: String? = null,
        family: LinuxRootfsCatalog.Family = activeFamily(ctx),
    ): ExtensionManager.ExtState {
        if (ext.apkUrl.isNotBlank()) {
            val pkg = ext.apkPackage
            val installedApk = runCatching {
                ctx.packageManager.getInstalledPackages(0).any { it.packageName == pkg }
            }.getOrDefault(false)
            return if (installedApk) {
                ExtensionManager.ExtState.ACTIVATED
            } else {
                ExtensionManager.ExtState.NOT_DOWNLOADED
            }
        }
        if (unavailableReason(ext, family, versionId, ctx) != null) return ExtensionManager.ExtState.NOT_DOWNLOADED
        val pkgs = resolvePackages(ext, versionId, family, ctx)
            ?: return ExtensionManager.ExtState.NOT_DOWNLOADED
        if (pkgs.isEmpty()) return ExtensionManager.ExtState.NOT_DOWNLOADED
        val have = installed ?: LinuxPackageManager.get(ctx).installed()
        val present = pkgs.count { have.containsKey(it) }
        return when (present) {
            0 -> ExtensionManager.ExtState.NOT_DOWNLOADED
            pkgs.size -> ExtensionManager.ExtState.ACTIVATED
            else -> ExtensionManager.ExtState.DOWNLOADED
        }
    }

    fun inventory(
        ctx: Context,
        ext: ExtensionManager.Extension,
        installed: Map<String, String>? = null,
        @Suppress("UNUSED_PARAMETER") family: LinuxRootfsCatalog.Family = activeFamily(ctx),
    ): List<VersionPresence> = ExtensionVersionPlan.inventory(
        defaultPackages = packagesOf(ext, null, ctx = ctx),
        versions = ext.versions.map { it.id to packagesOf(ext, it.id, ctx = ctx) },
        installed = installed ?: LinuxPackageManager.get(ctx).installed(),
    )

    fun entryState(
        ctx: Context,
        ext: ExtensionManager.Extension,
        installed: Map<String, String>? = null,
        family: LinuxRootfsCatalog.Family = activeFamily(ctx),
    ): EntryState {
        if (ext.apkUrl.isNotBlank()) {
            return when (state(ctx, ext, installed, null, family)) {
                ExtensionManager.ExtState.ACTIVATED -> EntryState.COMPLETE
                ExtensionManager.ExtState.DOWNLOADED -> EntryState.PARTIAL
                ExtensionManager.ExtState.NOT_DOWNLOADED -> EntryState.NONE
            }
        }
        if (unavailableReason(ext, family, null, ctx) != null) return EntryState.NONE
        return ExtensionVersionPlan.state(inventory(ctx, ext, installed, family))
    }

    fun installedVersionId(
        ctx: Context,
        ext: ExtensionManager.Extension,
        installed: Map<String, String>? = null,
        prefer: String? = null,
        family: LinuxRootfsCatalog.Family = activeFamily(ctx),
    ): String? = ExtensionVersionPlan
        .installed(inventory(ctx, ext, installed, family), prefer)
        ?.versionId

    data class LinuxHealth(
        val ext: ExtensionManager.Extension,
        val entry: EntryState,
        val installedVersionId: String?,
        val repairVersionId: String?,
        val missingPackages: List<String>,
        val missingBins: List<String>,
    ) {
        val installed: Boolean get() = entry != EntryState.NONE
        val ok: Boolean get() = entry == EntryState.COMPLETE && missingBins.isEmpty()
    }

    fun health(
        catalog: List<ExtensionManager.Extension>,
        family: LinuxRootfsCatalog.Family,
        installed: Map<String, String>,
        missingBins: Map<String, List<String>> = emptyMap(),
        ctx: Context? = null,
    ): List<LinuxHealth> = catalog.map { ext ->
        val inv = ExtensionVersionPlan.inventory(
            defaultPackages = packagesOf(ext, null, ctx = ctx),
            versions = ext.versions.map { it.id to packagesOf(ext, it.id, ctx = ctx) },
            installed = installed,
        )
        val entry = ExtensionVersionPlan.state(inv)
        val complete = ExtensionVersionPlan.installed(inv)
        val partial = ExtensionVersionPlan.partial(inv)
        val target = if (entry == EntryState.PARTIAL) partial else complete
        val missing = if (entry == EntryState.PARTIAL && partial != null) {
            ExtensionVersionPlan.missingPackages(partial.packages, installed)
        } else emptyList()
        LinuxHealth(
            ext = ext,
            entry = entry,
            installedVersionId = complete?.versionId,
            repairVersionId = target?.versionId,
            missingPackages = missing,
            missingBins = missingBins[ext.id].orEmpty(),
        )
    }

    fun probeMissingBins(
        ctx: Context,
        catalog: List<ExtensionManager.Extension>,
        family: LinuxRootfsCatalog.Family,
        installed: Map<String, String>,
        option: LinuxRootfsCatalog.Option? = null,
    ): Map<String, List<String>> {
        val wanted = LinkedHashMap<String, MutableList<String>>()
        for (h in health(catalog, family, installed, ctx = ctx).filter { it.entry == EntryState.COMPLETE }) {
            val bins = recipe(ctx, h.ext)?.bins ?: h.ext.bins
            for (bin in bins) {
                if (bin.matches(Regex("[A-Za-z0-9._+-]+"))) {
                    wanted.getOrPut(bin) { mutableListOf() }.add(h.ext.id)
                }
            }
        }
        if (wanted.isEmpty()) return emptyMap()
        val script = wanted.keys.joinToString(" ") { b ->
            "command -v '$b' >/dev/null 2>&1 || echo '$b'"
        }
        val r = LinuxContainerRunner.get(ctx).run(
            "/bin/sh",
            listOf("-c", script),
            40_000L,
            option = option,
        )
        if (!r.ok) return emptyMap()
        val missingBins = r.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val out = LinkedHashMap<String, MutableList<String>>()
        for (bin in missingBins) {
            wanted[bin]?.forEach { id -> out.getOrPut(id) { mutableListOf() }.add(bin) }
        }
        return out.mapValues { it.value.toList() }
    }

    fun installProgress(
        ext: ExtensionManager.Extension,
        installed: Map<String, String>,
        versionId: String? = null,
        family: LinuxRootfsCatalog.Family,
        ctx: Context? = null,
    ): Pair<Int, Int> {
        val pkgs = resolvePackages(ext, versionId, family, ctx) ?: return 0 to 0
        return pkgs.count { installed.containsKey(it) } to pkgs.size
    }

    fun allPackages(
        catalog: List<ExtensionManager.Extension>,
        family: LinuxRootfsCatalog.Family,
        ctx: Context? = null,
    ): List<String> {
        val out = LinkedHashSet<String>()
        for (e in catalog) {
            if (e.apkUrl.isNotBlank()) continue
            out += packagesOf(e, null, family, ctx)
            for (v in e.versions) out += packagesOf(e, v.id, family, ctx)
        }
        return out.toList()
    }

    fun describeForLog(catalog: List<ExtensionManager.Extension>, ctx: Context? = null): JSONObject =
        JSONObject().apply {
            put(
                "ubuntu",
                JSONObject().apply {
                    put("packages", allPackages(catalog, LinuxRootfsCatalog.Family.UBUNTU, ctx).size)
                    put("unavailableItems", catalog.count { unavailableReason(it, LinuxRootfsCatalog.Family.UBUNTU, null, ctx) != null })
                },
            )
        }
}
