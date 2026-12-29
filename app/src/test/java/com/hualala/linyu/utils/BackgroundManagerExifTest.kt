package com.hualala.linyu.utils

import android.media.ExifInterface
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 自定义背景的 EXIF 方向映射。
 *
 * 竖拍相机照片通常横向存储 + `Orientation=6/8`，`BitmapFactory` 不会自动转正；
 * 存图时若不按 EXIF 旋转，重编码后的 JPEG 又不带 EXIF，背景就永久横过来。
 * 这里锁死与扫码相册解码（QrScanActivity）一致的 90/180/270 映射。
 * 真正的 Bitmap 旋转依赖 Android 运行时，单测只覆盖纯映射部分。
 */
class BackgroundManagerExifTest {

    @Test
    fun rotateOrientationsMapToClockwiseDegrees() {
        assertEquals(90, BackgroundManager.rotationDegreesForOrientation(ExifInterface.ORIENTATION_ROTATE_90))
        assertEquals(180, BackgroundManager.rotationDegreesForOrientation(ExifInterface.ORIENTATION_ROTATE_180))
        assertEquals(270, BackgroundManager.rotationDegreesForOrientation(ExifInterface.ORIENTATION_ROTATE_270))
    }

    @Test
    fun normalAndUnknownOrientationsNeedNoRotation() {
        assertEquals(0, BackgroundManager.rotationDegreesForOrientation(ExifInterface.ORIENTATION_NORMAL))
        assertEquals(0, BackgroundManager.rotationDegreesForOrientation(ExifInterface.ORIENTATION_UNDEFINED))
        assertEquals(0, BackgroundManager.rotationDegreesForOrientation(-1))
    }
}
