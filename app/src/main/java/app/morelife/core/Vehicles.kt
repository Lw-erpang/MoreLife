package app.morelife.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 一辆车。画面尺寸、码率策略、音频路由、诊断报告都挂在这里——
 * 换车就是换一整套参数，不用每次重新填。
 */
data class Vehicle(
    val id: String,
    val name: String = "",
    val ssid: String = "",
    val password: String = "",
    val host: String = "",
    val width: Int = 1024,
    val height: Int = 515,
    val fps: Int = 25,
    /**
     * 上次仪表在 cmd16 里下发的画布（宽高分开存，0 表示还没学到）。
     * 只用来让下次启动的第一个编码请求就按正确尺寸走，不参与“兜底画布”。
     */
    val canvasW: Int = 0,
    val canvasH: Int = 0,
    val videoMode: String = "auto",
    val bottomInset: Int = 0,
    val audioEnabled: Boolean = true,
    val audioForceSpeaker: Boolean = false,
    val bindToBike: Boolean = true,
    /**
     * 车把按键：靠蓝牙 AVRCP 收键，再转成 CarLife 硬键。
     *
     * 从 1.1.13 起默认关。实测冲突不可调和：要收到键就必须抢媒体焦点、把媒体音量
     * 钉在中位，结果是骑行中听歌/听导航播报会被掐断、车把也调不了音量；而车机固件
     * 只发 press+release（间隔 1ms），长按拿不到——上/下长按连续移动、SET 长按返回
     * 在这台仪表上都触发不了，只剩短按可用。
     * 骑行以导航画面和音频为主，所以这条链路默认不启用；想试可在设置里手动打开。
     */
    val keysEnabled: Boolean = false,
    /**
     * 导航播报时压低音乐。
     *
     * 车机把导航 TTS 单独走 :9241，我们用它申请
     * AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK，系统就会把音乐自动 duck 下去，
     * 播完自己恢复。不依赖发送端有没有做 duck。
     */
    val duckMusic: Boolean = true,
    val model: String = "",
    val mac: String = "",
    val createdAt: Long = 0L,
) {
    /** 界面上显示的名字：没起名就退到热点名，再退到占位。 */
    val displayName: String
        get() = name.trim().ifBlank { ssid.trim().ifBlank { "我的车辆" } }

    /** 列表里的第二行：热点名 + 尺寸，一眼能分清是哪台。 */
    val summary: String
        get() = buildString {
            append(ssid.trim().ifBlank { "未填热点" })
            if (width > 0 && height > 0) append(" · ${width}×$height")
        }

    fun withName(value: String): Vehicle = copy(name = value.trim())

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("ssid", ssid)
        put("pwd", password)
        put("host", host)
        put("w", width)
        put("h", height)
        put("fps", fps)
        put("cw", canvasW)
        put("ch", canvasH)
        put("mode", videoMode)
        put("inset", bottomInset)
        put("audio", audioEnabled)
        put("speaker", audioForceSpeaker)
        put("bind", bindToBike)
        put("keys", keysEnabled)
        put("duck", duckMusic)
        put("model", model)
        put("mac", mac)
        put("created", createdAt)
    }

    companion object {
        fun from(json: JSONObject): Vehicle = Vehicle(
            id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
            name = json.optString("name"),
            ssid = json.optString("ssid"),
            password = json.optString("pwd"),
            host = json.optString("host"),
            width = json.optInt("w", 1024).coerceIn(160, 4096),
            height = json.optInt("h", 515).coerceIn(120, 4096),
            fps = json.optInt("fps", 25).coerceIn(15, 60),
            canvasW = json.optInt("cw", 0).coerceIn(0, 4096),
            canvasH = json.optInt("ch", 0).coerceIn(0, 4096),
            videoMode = json.optString("mode").takeIf { it in setOf("auto", "direct", "transcode") } ?: "auto",
            bottomInset = json.optInt("inset", 0).coerceIn(0, 240),
            audioEnabled = json.optBoolean("audio", true),
            audioForceSpeaker = json.optBoolean("speaker", false),
            bindToBike = json.optBoolean("bind", true),
            keysEnabled = json.optBoolean("keys", false),
            duckMusic = json.optBoolean("duck", true),
            model = json.optString("model"),
            mac = json.optString("mac"),
            createdAt = json.optLong("created", 0L),
        )
    }
}

/**
 * 车辆车库。所有车一份 JSON 存在 SharedPreferences 里，另记一个 active id。
 *
 * 旧版本只有一组扁平配置（bike_ssid / fallback_w …），首次启动时搬成第一辆车，
 * 之后 Config 的所有字段都代理到当前车辆，底层模块（服务、编码器、音频）不用改。
 */
object Garage {
    private const val KEY_LIST = "vehicles_v1"
    private const val KEY_ACTIVE = "active_vehicle_v1"
    private const val KEY_DIAG = "diag_"

    /** 1.1.13 把车把按键统一关掉的一次性标记。 */
    private const val KEY_KEYS_OFF_DONE = "keys_off_v1113"

    private const val DIAG_MAX_CHARS = 24_000

    private lateinit var sp: SharedPreferences
    private val lock = Any()

    @Volatile
    private var cache: List<Vehicle> = emptyList()

    @Volatile
    private var activeId: String = ""

    fun init(context: Context) {
        if (::sp.isInitialized) return
        synchronized(lock) {
            if (::sp.isInitialized) return
            sp = context.applicationContext.getSharedPreferences(Config.FILE, Context.MODE_PRIVATE)
            val stored = readList()
            val vehicles = if (stored.isEmpty()) migrateLegacy() else stored
            MLog.i(
                "[CAR] 载入车辆 ${vehicles.size} 辆 · 列表键=${sp.contains(KEY_LIST)}" +
                    " · 旧热点=${sp.getString("bike_ssid", "").orEmpty().ifBlank { "（空）" }}",
            )
            // 1.1.13：车把按键默认关闭。旧配置里可能还留着 true，
            // 这里一次性改掉，免得升级后用户莫名其妙还是被抢焦点、音量被钉住。
            val effective = applyKeysOffOnce(vehicles)
            cache = effective
            activeId = sp.getString(KEY_ACTIVE, "").orEmpty()
                .takeIf { id -> effective.any { it.id == id } }
                ?: effective.first().id
            // 首次迁移的结果必须落盘：只放内存的话下次启动又读到空列表，
            // 会把刚搬过来的那辆车换成一辆空车。
            commit(effective)
            sp.edit().putString(KEY_ACTIVE, activeId).apply()
        }
    }

    /**
     * 1.1.13 起车把按键默认关（冲突不可调和，见 [Vehicle.keysEnabled]）。
     *
     * 只做一次：把已存配置里的 true 改掉；之后用户在设置里重新打开就不再生效，
     * 否则每次启动都会把它关回去，等于开关白给。
     */
    private fun applyKeysOffOnce(vehicles: List<Vehicle>): List<Vehicle> {
        if (sp.getBoolean(KEY_KEYS_OFF_DONE, false)) return vehicles
        sp.edit().putBoolean(KEY_KEYS_OFF_DONE, true).apply()
        if (vehicles.none { it.keysEnabled }) return vehicles
        MLog.i("[CAR] 车把按键改为默认关闭（${vehicles.count { it.keysEnabled }} 辆车受影响）")
        return vehicles.map { it.copy(keysEnabled = false) }
    }

    fun all(): List<Vehicle> = cache

    fun active(): Vehicle = cache.firstOrNull { it.id == activeId } ?: cache.first()

    fun activeId(): String = active().id

    fun select(id: String): Boolean {
        if (cache.none { it.id == id }) return false
        synchronized(lock) {
            if (cache.none { it.id == id }) return false
            activeId = id
            sp.edit().putString(KEY_ACTIVE, id).apply()
        }
        return true
    }

    /** 按 id 覆盖或追加。返回落盘后的对象。 */
    fun save(vehicle: Vehicle): Vehicle {
        val normalized = vehicle.copy(
            name = vehicle.name.trim(),
            ssid = vehicle.ssid.trim(),
            host = vehicle.host.trim(),
            width = vehicle.width.coerceIn(160, 4096),
            height = vehicle.height.coerceIn(120, 4096),
            fps = vehicle.fps.coerceIn(15, 60),
            canvasW = vehicle.canvasW.coerceIn(0, 4096),
            canvasH = vehicle.canvasH.coerceIn(0, 4096),
            bottomInset = vehicle.bottomInset.coerceIn(0, 240),
            videoMode = vehicle.videoMode.takeIf { it in setOf("auto", "direct", "transcode") } ?: "auto",
            createdAt = vehicle.createdAt.takeIf { it > 0 } ?: System.currentTimeMillis(),
        )
        synchronized(lock) {
            val next = cache.toMutableList()
            val at = next.indexOfFirst { it.id == normalized.id }
            if (at >= 0) next[at] = normalized else next += normalized
            commit(next)
            if (activeId.isBlank() || cache.none { it.id == activeId }) {
                activeId = normalized.id
                sp.edit().putString(KEY_ACTIVE, activeId).apply()
            }
        }
        return normalized
    }

    fun add(name: String = "", ssid: String = ""): Vehicle {
        val index = cache.size + 1
        val vehicle = Vehicle(
            id = UUID.randomUUID().toString(),
            name = name.ifBlank { "车辆 $index" },
            ssid = ssid,
            createdAt = System.currentTimeMillis(),
        )
        save(vehicle)
        select(vehicle.id)
        return vehicle
    }

    fun remove(id: String): Boolean {
        synchronized(lock) {
            if (cache.size <= 1) return false
            val next = cache.filterNot { it.id == id }
            if (next.size == cache.size) return false
            commit(next)
            sp.edit().remove(KEY_DIAG + id).apply()
            if (activeId == id) {
                activeId = next.first().id
                sp.edit().putString(KEY_ACTIVE, activeId).apply()
            }
        }
        return true
    }

    /** 改当前车辆的某个字段。 */
    fun updateActive(block: (Vehicle) -> Vehicle) {
        val current = active()
        val updated = block(current)
        if (updated == current) return
        save(updated)
    }

    fun rename(id: String, name: String) {
        val target = cache.firstOrNull { it.id == id } ?: return
        save(target.copy(name = name.trim()))
    }

    // ---------------- 诊断报告（按车保存上一次的结果） ----------------

    fun lastDiag(id: String): String = runCatching { sp.getString(KEY_DIAG + id, "").orEmpty() }.getOrDefault("")

    fun saveDiag(id: String, text: String) {
        if (text.isBlank()) return
        runCatching {
            val clipped = if (text.length > DIAG_MAX_CHARS) text.take(DIAG_MAX_CHARS) else text
            sp.edit().putString(KEY_DIAG + id, clipped).apply()
        }
    }

    // ---------------- 内部 ----------------

    private fun commit(list: List<Vehicle>) {
        cache = list
        val array = JSONArray()
        list.forEach { array.put(it.toJson()) }
        sp.edit().putString(KEY_LIST, array.toString()).apply()
    }

    private fun readList(): List<Vehicle> = runCatching {
        val raw = sp.getString(KEY_LIST, null) ?: return emptyList()
        val array = JSONArray(raw)
        buildList {
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { add(Vehicle.from(it)) }
            }
        }
    }.getOrDefault(emptyList())

    /**
     * 旧版扁平配置 → 第一辆车。
     * 尺寸这里再兜一次：v1.0.7 之前的默认值是猜的 800×480，v1.0.8 起改成实测的
     * 1024×515，迁移标记没写过的一律按实测值来。
     * 判断依据只看「旧配置里有没有热点」，不看迁移标记——标记写过但列表丢了的情况
     * 也能自动恢复，不至于把车主的配置变成一辆空车。
     */
    private fun migrateLegacy(): List<Vehicle> {
        val vehicle = LegacyMigration.from(
            ssid = sp.getString("bike_ssid", "").orEmpty(),
            password = sp.getString("bike_password", "").orEmpty(),
            name = sp.getString("vehicle_name", "").orEmpty(),
            host = sp.getString("dash_host", "").orEmpty(),
            width = sp.getInt("fallback_w", 1024),
            height = sp.getInt("fallback_h", 515),
            calibrated = sp.getBoolean("migrated_res_1024", false),
            fps = sp.getInt("fps", 25),
            mode = sp.getString("video_mode", "auto") ?: "auto",
            inset = sp.getInt("bottom_inset", 0),
            audio = sp.getBoolean("audio_enabled", true),
            speaker = sp.getBoolean("audio_speaker", false),
            bind = sp.getBoolean("bind_bike", true),
            id = UUID.randomUUID().toString(),
            createdAt = System.currentTimeMillis(),
        )
        if (vehicle == null) {
            return listOf(
                Vehicle(
                    id = UUID.randomUUID().toString(),
                    name = "我的车辆",
                    createdAt = System.currentTimeMillis(),
                ),
            )
        }
        sp.edit().putBoolean("migrated_vehicles", true).apply()
        return listOf(vehicle)
    }
}

/**
 * 旧版扁平配置 → 车辆。抽成纯函数是为了能在 JVM 单测里跑：
 * 升级迁移一旦写错，车主手上就是“配置全丢、还得重连一次”，不能只靠眼睛看。
 */
internal object LegacyMigration {

    fun from(
        ssid: String,
        password: String,
        name: String,
        host: String,
        width: Int,
        height: Int,
        calibrated: Boolean,
        fps: Int,
        mode: String,
        inset: Int,
        audio: Boolean,
        speaker: Boolean,
        bind: Boolean,
        id: String,
        createdAt: Long,
    ): Vehicle? {
        val cleanSsid = ssid.trim()
        if (cleanSsid.isEmpty()) return null
        return Vehicle(
            id = id,
            name = name.trim(),
            ssid = cleanSsid,
            password = password,
            host = host.trim(),
            // 没打过 v1.0.8 的尺寸迁移标记，说明存的是旧的猜测值 800×480 / 1280×480，
            // 一律换成实测的 1024×515
            width = (if (calibrated) width else 1024).coerceIn(160, 4096),
            height = (if (calibrated) height else 515).coerceIn(120, 4096),
            fps = fps.coerceIn(15, 60),
            videoMode = mode.takeIf { it in setOf("auto", "direct", "transcode") } ?: "auto",
            bottomInset = inset.coerceIn(0, 240),
            audioEnabled = audio,
            audioForceSpeaker = speaker,
            bindToBike = bind,
            createdAt = createdAt,
        )
    }
}
