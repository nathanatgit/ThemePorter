package com.nathanhanapps.nebulathemestudio.ui

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color as AColor
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import dev.nebula.glass.ui.L

/** The author's WeChat Pay receive-money code (the text a 收款码 scans to). */
private const val WECHAT_PAY = "wxp://f2f0IVIfK29GtVN83dcyLhCncgx2ccmDpfqZ9IS3ORWbBMZW9aV0tUuuXmmmPqzrUmpM"
private const val WECHAT = "com.tencent.mm"

/**
 * "Support" from About. WeChat does not let other apps open a payment code (no app handles `wxp://`), so the
 * closest is: show the code, save it to the gallery and open WeChat straight on its scanner, where the payer taps
 * Album and picks it.
 */
@Composable
fun SupportDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val qr = remember { qrBitmap(WECHAT_PAY, 720) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(L("Support with WeChat Pay")) },
        text = {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.clip(RoundedCornerShape(16.dp)).background(Color.White).padding(12.dp)) {
                    Image(qr.asImageBitmap(), contentDescription = null, filterQuality = FilterQuality.None, modifier = Modifier.size(220.dp))
                }
            }
        },
        confirmButton = {
            // Full width so the single button sits centred under the QR (dialog buttons are end-aligned).
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                TextButton(onClick = { if (saveToGallery(ctx, qr, quiet = true)) openWeChatScanner(ctx) }) { Text(L("Save & open Scan")) }
            }
        },
    )
}

/** Black-on-white QR of [text], [size] px square, with a quiet zone. */
private fun qrBitmap(text: String, size: Int): Bitmap {
    val m = QRCodeWriter().encode(
        text, BarcodeFormat.QR_CODE, size, size,
        mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 2),
    )
    val px = IntArray(m.width * m.height) { i -> if (m.get(i % m.width, i / m.width)) AColor.BLACK else AColor.WHITE }
    return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
}

/** Saves once per process (repeat taps reuse the saved file). Returns whether the image is in the gallery. */
private var saved = false

private fun saveToGallery(ctx: Context, bmp: Bitmap, quiet: Boolean = false): Boolean {
    if (saved && quiet) return true
    val ok = try {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "NebulaStudio-WeChatPay.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/NebulaStudio")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("insert failed")
        ctx.contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    } catch (_: Exception) {
        false
    }
    saved = saved || ok
    Toast.makeText(ctx, L(if (ok) "Saved to Pictures/NebulaStudio" else "Could not save the image"), Toast.LENGTH_SHORT).show()
    return ok
}

/** WeChat's exported LauncherUI opens on Scan with this extra; falls back to WeChat's main screen. */
private fun openWeChatScanner(ctx: Context) {
    val scan = android.content.Intent()
        .setComponent(android.content.ComponentName(WECHAT, "$WECHAT.ui.LauncherUI"))
        .putExtra("LauncherUI.From.Scaner.Shortcut", true)
        .setAction(android.content.Intent.ACTION_VIEW)
        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
    try {
        ctx.startActivity(scan)
    } catch (_: Exception) {
        val launch = ctx.packageManager.getLaunchIntentForPackage(WECHAT)
        if (launch == null) Toast.makeText(ctx, L("WeChat is not installed"), Toast.LENGTH_SHORT).show()
        else ctx.startActivity(launch)
    }
}
