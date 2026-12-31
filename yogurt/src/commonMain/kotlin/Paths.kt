package org.ntqqrev.yogurt

import kotlinx.io.files.Path
import org.ntqqrev.ktfs.div
import org.ntqqrev.ktfs.withFs

/**
 * 一个账号实例的数据目录。生成 config / session / 二维码等文件路径。
 *
 * 单号旧行为由 [DefaultPaths]（进程工作目录）保持。
 */
class Paths(val dir: Path = Path(".")) {
    val config: Path = dir / "config.json"
    val qrCode: Path = dir / "qrcode.png"
    val pcSessionStore: Path = dir / "session-store.json"
    val androidSessionStore: Path = dir / "session-store-android.json"
    val customAppInfo: Path = dir / "app-info.json"

    fun ensureDirectory() = withFs { dir.createDirectories() }
}

/** 进程级默认目录（CWD），用于 gateway.json 与单号兼容。 */
val DefaultPaths: Paths = Paths(Path("."))
