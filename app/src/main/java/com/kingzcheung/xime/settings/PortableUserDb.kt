package com.kingzcheung.xime.settings

import android.content.Context
import com.kingzcheung.xime.rime.RimeEngine
import kotlinx.serialization.Serializable
import java.io.File

/** Rime sync snapshots only. Never accept an archive path, LevelDB files or an arbitrary target name. */
@Serializable
internal data class PortableUserDb(val name: String, val snapshot: String) {
    companion object {
        // Same code systems as the desktop Android ZIP importer. Multiple pinyin layouts share one DB.
        private val phoneNames = mapOf(
            "cyime" to "rime_ice", "wubi86" to "wubi86",
            "cyime_cangjie" to "cyime_cangjie", "cyime_quick" to "cyime_quick",
        )
        private val validName = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
        private val value = Regex("""c=(-?[0-9]+)(?: d=([0-9.eE+\-]+) t=([0-9]+)(?: l=([0-9.eE+\-]+))?)?""")
        private fun target(name: String) = if (name == "rime_ice") name else phoneNames[name]
        private const val INVALID = "选词记录无效，词库名称不符、重复或内容损坏"
        private const val NAME = "#@/db_name\t"
        private const val TYPE = "#@/db_type\t"
        private const val TICK = "#@/tick\t"

        fun validate(records: List<PortableUserDb>): List<PortableUserDb> {
            require(records.size <= 64) { INVALID }
            val seen = hashSetOf<String>()
            return records.filter { (name, snapshot) ->
                require(validName.matches(name) && ".userdb" !in name && seen.add(name.lowercase()) &&
                    snapshot.startsWith("# Rime user dictionary") && '\u0000' !in snapshot && '\u001a' !in snapshot) { INVALID }
                val supported = target(name) != null
                if (name == "rime_ice") require(seen.add("cyime")) { INVALID }
                var named = false
                var typed = false
                var tick = false
                var data = false
                for (raw in snapshot.splitToSequence('\n')) {
                    val line = raw.removeSuffix("\r")
                    require('\r' !in line) { INVALID }
                    when {
                        line.startsWith(NAME) -> {
                            val db = line.removePrefix(NAME)
                            require(!named && !data && (db == name || db == "$name.userdb" || db == "$name.userdb.txt")) { INVALID }
                            named = true
                        }
                        line.startsWith("# no comment") -> require(named && !supported) { INVALID }
                        !supported || line.isEmpty() -> Unit
                        line.startsWith(TYPE) -> {
                            require(!typed && !data && line == TYPE + "userdb") { INVALID }
                            typed = true
                        }
                        line.startsWith(TICK) -> {
                            require(!tick && !data && line.removePrefix(TICK).toLongOrNull()?.let { it >= 0 } == true) { INVALID }
                            tick = true
                        }
                        line.startsWith('#') -> Unit
                        else -> {
                            data = true
                            val fields = line.split('\t', limit = 4)
                            require(fields.size == 3 && fields[0].isNotBlank() && fields[1].isNotEmpty() &&
                                fields[0].none { it.isISOControl() }) { INVALID }
                            val match = requireNotNull(value.matchEntire(fields[2])) { INVALID }
                            val (count, weight, time, longEvidence) = match.destructured
                            require(count.toIntOrNull()?.let { it != Int.MIN_VALUE } == true &&
                                (weight.isEmpty() || weight.toDoubleOrNull()?.let { it.isFinite() && it >= 0 } == true &&
                                    time.toLongOrNull() != null &&
                                    (longEvidence.isEmpty() || longEvidence.toDoubleOrNull()?.let { it.isFinite() && it >= 0 } == true))) { INVALID }
                        }
                    }
                }
                require(named) { INVALID }
                supported
            }
        }

        fun export(context: Context): List<PortableUserDb> {
            val root = SchemaManager.getRimeDir(context)
            val existing = phoneNames.filterValues { File(root, "$it.userdb").isDirectory }
            if (existing.isEmpty()) return emptyList()
            val result = mutableListOf<PortableUserDb>()
            var remaining = PortableBackup.MAX_BYTES
            RimeEngine.getInstance().withClosedUserData("正在导出选词记录…") {
                runCatching {
                    for ((wire, local) in existing) {
                        val bytes = checkNotNull(PortableUserDbBridge.read(root.path, local, wire, remaining)) {
                            "选词记录导出失败，请检查词库是否被占用或超过 32 MB"
                        }
                        remaining -= bytes.size
                        result += PortableUserDb(wire, bytes.decodeToString(throwOnInvalidSequence = true))
                    }
                }
            }.getOrThrow()
            return validate(result)
        }

        fun merge(context: Context, records: List<PortableUserDb>) {
            val incoming = validate(records)
            if (incoming.isEmpty()) return
            val root = SchemaManager.getRimeDir(context)
            RimeEngine.getInstance().withClosedUserData("正在合并选词记录…") {
                runCatching {
                    check(root.isDirectory || root.mkdirs()) { "无法创建词库目录" }
                    for ((wire, snapshot) in incoming) {
                        check(PortableUserDbBridge.merge(root.path, checkNotNull(target(wire)), snapshot)) {
                            "选词记录合并失败，请检查词库或剩余空间后重试"
                        }
                    }
                }
            }.getOrThrow()
        }
    }
}

// RimeEngine loads the library before granting exclusive access to the closed databases.
@androidx.annotation.Keep
private object PortableUserDbBridge {
    external fun read(root: String, local: String, wire: String, limit: Int): ByteArray?
    external fun merge(root: String, local: String, snapshot: String): Boolean
}
