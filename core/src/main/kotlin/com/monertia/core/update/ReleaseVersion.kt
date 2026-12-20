package com.monertia.core.update

/**
 * 轻量语义化版本号解析与比较（纯 Kotlin，无 Android 依赖）。
 *
 * 规则：
 * - 自动忽略前缀 `v`/`V` 及构建元数据 `+...`；
 * - 主/次/修订号按整数比较；
 * - 无后缀正式版 > 带预发布/阶段后缀版本（如 `0.13.7` > `0.13.7-m13-fix`）；
 * - 同一主/次/修订号下按 `.` / `-` 分段逐段比较（纯数字按数值比，文本按字典序比，更长者更新）。
 */
data class ReleaseVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: List<String> = emptyList()
) : Comparable<ReleaseVersion> {

    override fun compareTo(other: ReleaseVersion): Int {
        major.compareTo(other.major).let { if (it != 0) return it }
        minor.compareTo(other.minor).let { if (it != 0) return it }
        patch.compareTo(other.patch).let { if (it != 0) return it }

        if (preRelease.isEmpty() && other.preRelease.isEmpty()) return 0
        if (preRelease.isEmpty()) return 1
        if (other.preRelease.isEmpty()) return -1

        val n = minOf(preRelease.size, other.preRelease.size)
        for (i in 0 until n) {
            val a = preRelease[i]
            val b = other.preRelease[i]
            if (a == b) continue
            val an = a.toIntOrNull()
            val bn = b.toIntOrNull()
            return when {
                an != null && bn != null -> an.compareTo(bn)
                an != null -> -1
                bn != null -> 1
                else -> a.compareTo(b)
            }
        }
        return preRelease.size.compareTo(other.preRelease.size)
    }

    companion object {
        private val SEMVER_PATTERN = Regex(
            """^[vV]?(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$"""
        )

        fun parse(raw: String?): ReleaseVersion? {
            val trimmed = raw?.trim().orEmpty()
            val match = SEMVER_PATTERN.matchEntire(trimmed) ?: return null
            val major = match.groupValues[1].toIntOrNull() ?: return null
            val minor = match.groupValues[2].toIntOrNull() ?: return null
            val patch = match.groupValues[3].toIntOrNull() ?: return null
            val pre = match.groupValues[4]
                .takeIf { it.isNotEmpty() }
                ?.split('.', '-')
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            return ReleaseVersion(major, minor, patch, pre)
        }

        /**
         * 判断候选 GitHub Release 是否为可提示的“正式新版”。
         * draft 与 prerelease 默认跳过，符合“仅跟进正式版”的产品策略。
         */
        fun isNewerFormalRelease(
            currentVersion: String,
            candidateTag: String,
            isDraft: Boolean = false,
            isPreRelease: Boolean = false
        ): Boolean {
            if (isDraft || isPreRelease) return false
            val current = parse(currentVersion) ?: return false
            val candidate = parse(candidateTag) ?: return false
            return candidate > current
        }
    }
}
