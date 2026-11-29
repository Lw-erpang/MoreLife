package app.morelife.dash

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher

/**
 * 仪表握手用的身份材料。
 *
 * 与上一代实现的关键差异：RSA 密钥对持久化在本地，进程重启后保持不变。
 * 车机若缓存过公钥，临时密钥会导致校验失败、必须重新配对。
 */
object DashIdentity {
    private const val FILE = "morelife_identity"

    private lateinit var sp: SharedPreferences
    private var privateKey: PrivateKey? = null

    var phoneUuid: String = ""
        private set

    var publicKeyBase64: String = ""
        private set

    var ready: Boolean = false
        private set

    fun init(context: Context) {
        if (::sp.isInitialized) return
        sp = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        phoneUuid = sp.getString("uuid", null)
            ?: UUID.randomUUID().toString().also { sp.edit().putString("uuid", it).apply() }
        ready = loadKeys()
        if (!ready) {
            ready = generateKeys()
        }
    }

    private fun loadKeys(): Boolean = try {
        val privateBase64 = sp.getString("private_key", null) ?: return false
        val publicBase64 = sp.getString("public_key", null) ?: return false
        val factory = KeyFactory.getInstance("RSA")
        privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(Base64.decode(privateBase64, Base64.NO_WRAP)))
        val publicKey = factory.generatePublic(X509EncodedKeySpec(Base64.decode(publicBase64, Base64.NO_WRAP)))
        publicKeyBase64 = Base64.encodeToString(publicKey.encoded, Base64.NO_WRAP)
        true
    } catch (_: Exception) {
        false
    }

    private fun generateKeys(): Boolean = try {
        val generator = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }
        val pair = generator.genKeyPair()
        privateKey = pair.private
        publicKeyBase64 = Base64.encodeToString(pair.public.encoded, Base64.NO_WRAP)
        sp.edit()
            .putString("private_key", Base64.encodeToString(pair.private.encoded, Base64.NO_WRAP))
            .putString("public_key", publicKeyBase64)
            .apply()
        true
    } catch (_: Exception) {
        false
    }

    /**
     * 车机下发的 HUID 需要用手机私钥处理，随 pubkey 一起上报，
     * 车机用同一对公钥验回来。
     */
    fun encryptHuid(huid: String): String {
        if (huid.isBlank()) return ""
        val key = privateKey ?: return ""
        return try {
            val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            Base64.encodeToString(cipher.doFinal(huid.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        } catch (_: Exception) {
            ""
        }
    }
}

/** 车机偶尔会做时间同步，回空包会让仪表显示 1970 年。 */
object TimeSync {
    private val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    fun now(): ByteArray {
        val text = synchronized(formatter) { formatter.format(Date()) } + "000000"
        return text.toByteArray(Charsets.US_ASCII)
    }
}
