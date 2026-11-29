package app.morelife

import android.graphics.Bitmap
import app.morelife.carlife.CarLifeClient
import app.morelife.video.VideoEngine

/**
 * 界面与服务之间的窄接口。避免为了一次预览绑定和一次触控去写 AIDL / 绑定服务。
 */
object Bridge {
    @Volatile
    var engine: VideoEngine? = null

    @Volatile
    var carLife: CarLifeClient? = null

    @Volatile
    var snapshotSink: ((Bitmap) -> Unit)? = null

    /**
     * 最近一帧的缩略图（480 宽），跟谁在前台无关。
     *
     * 全屏页刚起来时自己的 GL 表面还没出画，先拿这张垫住，
     * 否则从主界面切过去会先黑一下再出图。
     */
    @Volatile
    var lastFrame: Bitmap? = null

    @Volatile
    var running: Boolean = false

    /**
     * 当前占用预览的界面（主界面或全屏页）。
     *
     * Activity 切换顺序是「新页面 onResume 之后，旧页面才 onStop」，
     * 旧页面 onStop 里那句 detachPreview 会把新页面刚绑好的预览拆掉。
     * 用 owner 判定后，只有真正持有预览的界面才有权解绑。
     */
    @Volatile
    var previewOwner: Any? = null
}
