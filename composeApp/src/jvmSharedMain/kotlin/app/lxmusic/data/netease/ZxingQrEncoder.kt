package app.lxmusic.data.netease

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/**
 * 本地二维码编码（ZXing）：unikey 二维码内容不上传任何第三方服务，仅本地绘制。
 */
class ZxingQrEncoder : QrEncoder {
    override fun encode(text: String): QrMatrix {
        val hints = mapOf(
            EncodeHintType.CHARACTER_SET to "UTF-8",
            EncodeHintType.MARGIN to 2,
        )
        val bitMatrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints)
        val size = bitMatrix.width
        val cells = List(size) { row ->
            BooleanArray(size) { col -> bitMatrix[col, row] }
        }
        return QrMatrix(size = size, cells = cells)
    }
}
