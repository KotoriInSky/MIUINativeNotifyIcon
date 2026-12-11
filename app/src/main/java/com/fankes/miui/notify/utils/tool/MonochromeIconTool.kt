/*
 * MIUINativeNotifyIcon - Fix the native notification bar icon function abandoned by the MIUI development team.
 * Copyright (C) 2017 Fankes Studio(qzmmcn@163.com)
 * https://github.com/fankes/MIUINativeNotifyIcon
 *
 * This software is non-free but opensource software: you can redistribute it
 * and/or modify it under the terms of the GNU Affero General Public License
 * as published by the Free Software Foundation; either
 * version 3 of the License, or any later version.
 * <p>
 *
 * This software is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * and eula along with this software.  If not, see
 * <https://www.gnu.org/licenses/>
 */
package com.fankes.miui.notify.utils.tool

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.DisplayMetrics
import androidx.core.graphics.createBitmap
import com.fankes.miui.notify.utils.factory.safeOfNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 为未收录的彩色通知图标生成单色通知小图标
 *
 * 按顺序尝试：
 * 1. 应用主题图标的单色图层 (Android 13 monochrome)
 * 2. 桌面图标的前景：前景本身是图形时直接取轮廓，前景带底板时从底板中分割出与底色不同的图形
 * 3. 桌面图标整体：从底色中分割出图形
 *
 * 生成的位图为白色 + 透明度，后续会按单色图标处理，跟随状态栏深浅色着色和通知栏的单色样式
 */
object MonochromeIconTool {

    /** 渲染图层时使用的画布边长，自适应图标对应完整的 108dp */
    private const val LAYER_SIZE = 216

    /** 输出位图边长 */
    private const val OUTPUT_SIZE = 96

    /** 内容四周留白比例，接近 24dp 通知图标的 2dp 边距 */
    private const val PADDING_RATIO = 1f / 12f

    /** 视为图形内容的最低透明度 */
    private const val ALPHA_THRESHOLD = 24

    /** 内容区域的不透明像素超过此比例时视为实心色块，不可直接使用 */
    private const val SOLID_FILL_RATIO = 0.85f

    /** 轮廓填充率达到此比例时视为底板 (圆形约为 0.785)，需要从底板中分割图形 */
    private const val PLATE_FILL_RATIO = 0.6f

    /** 内容边长小于画布的此比例时视为过小，不可用 */
    private const val MIN_CONTENT_RATIO = 0.12f

    /** 采样底色时使用的边缘带宽度，占内容边界的比例 */
    private const val BAND_RATIO = 0.08f

    /** 采样底色时只使用透明度不低于此值的像素，避开抗锯齿边缘 */
    private const val BAND_ALPHA = 200

    /** 底色最多取几种颜色，用于兼容渐变和双色底板 */
    private const val MAX_PALETTE = 4

    /** 一种颜色在边缘带中的占比不低于此值才算作底色 */
    private const val MIN_PALETTE_SHARE = 0.1f

    /** 图形与底色的最小色差 (0~255)，低于此值视为底板上没有可区分的图形 */
    private const val MIN_COLOR_DISTANCE = 28

    /** 色差的软边宽度，用于保留抗锯齿边缘 */
    private const val EDGE_SOFTNESS = 10

    /** 分割出的图形占底板面积的合理范围 */
    private const val MIN_COVERAGE = 0.03f
    private const val MAX_COVERAGE = 0.7f

    /** 面积小于底板此比例的孤立连通块视为噪点 */
    private const val MIN_COMPONENT_RATIO = 0.004f

    /** 包名 → 生成结果，无法生成的包名记录为 [NONE] */
    private val cache = ConcurrentHashMap<String, Any>()

    private val NONE = Any()

    /**
     * 获取应用的单色通知图标
     * @param context 实例
     * @param packageName 应用包名
     * @return [Bitmap] or null - 应用没有可用图标或无法从图标中得到清晰图形时为空
     */
    fun bitmapOf(context: Context, packageName: String): Bitmap? {
        val cached = cache.getOrPut(packageName) { safeOfNull { create(context, packageName) } ?: NONE }
        return cached as? Bitmap
    }

    /**
     * 移除指定应用的缓存，应用更新后重新生成
     * @param packageName 应用包名
     */
    fun invalidate(packageName: String) {
        cache.remove(packageName)
    }

    /** 清除全部缓存 */
    fun clear() = cache.clear()

    private fun create(context: Context, packageName: String): Bitmap? {
        val icon = loadIcon(context, packageName) ?: return null
        val alpha = if (icon is AdaptiveIconDrawable) {
            val monochrome = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) icon.monochrome else null
            monochrome?.let { maskOfMonochrome(renderAdaptive(it)) }
                ?: icon.foreground?.let { maskOfLayer(renderAdaptive(it)) }
                ?: maskOfPlate(renderAdaptive(icon.background, icon.foreground))
        } else maskOfLayer(render(icon))
        return alpha?.let { toOutput(it) }
    }

    /**
     * 读取应用的原始桌面图标
     *
     * 直接从应用资源读取，绕过系统主题对 loadIcon 的替换，拿到原始的自适应图标
     */
    private fun loadIcon(context: Context, packageName: String): Drawable? {
        val pm = context.packageManager
        val info = pm.getApplicationInfo(packageName, 0)
        // 应用本身没有图标时使用启动 Activity 的图标，都没有时不使用系统默认图标
        val iconRes = info.icon.takeIf { it != 0 }
            ?: pm.getLaunchIntentForPackage(packageName)?.component?.let { safeOfNull { pm.getActivityInfo(it, 0).iconResource } }
            ?: return null
        if (iconRes == 0) return null
        return pm.getResourcesForApplication(info).getDrawableForDensity(iconRes, DisplayMetrics.DENSITY_XXXHIGH, null)
    }

    /** 绘制普通图标，返回像素 */
    private fun render(drawable: Drawable): IntArray {
        val bitmap = createBitmap(LAYER_SIZE, LAYER_SIZE)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, LAYER_SIZE, LAYER_SIZE)
        drawable.draw(canvas)
        return bitmap.pixels().also { bitmap.recycle() }
    }

    /**
     * 按完整 108dp 绘制自适应图标的图层，返回像素
     *
     * 只保留桌面上可见的中间 72dp，四周出血区域清空
     */
    private fun renderAdaptive(vararg layers: Drawable?): IntArray {
        val bitmap = createBitmap(LAYER_SIZE, LAYER_SIZE)
        val canvas = Canvas(bitmap)
        layers.forEach {
            it?.setBounds(0, 0, LAYER_SIZE, LAYER_SIZE)
            it?.draw(canvas)
        }
        val pixels = bitmap.pixels().also { bitmap.recycle() }
        val inset = LAYER_SIZE / 6
        for (y in 0 until LAYER_SIZE) for (x in 0 until LAYER_SIZE)
            if (x < inset || y < inset || x >= LAYER_SIZE - inset || y >= LAYER_SIZE - inset) pixels[y * LAYER_SIZE + x] = 0
        return pixels
    }

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    /** 单色图层：直接使用透明度，整块底色的单色图层不可用 */
    private fun maskOfMonochrome(pixels: IntArray): IntArray? {
        val alpha = IntArray(pixels.size) { Color.alpha(pixels[it]) }
        val shape = shapeOf(alpha) ?: return null
        return alpha.takeIf { shape.fill < SOLID_FILL_RATIO }
    }

    /** 前景图层或普通图标：本身是图形时直接使用轮廓，带底板时从底板中分割图形 */
    private fun maskOfLayer(pixels: IntArray): IntArray? {
        val alpha = IntArray(pixels.size) { Color.alpha(pixels[it]) }
        val shape = shapeOf(alpha) ?: return null
        return if (shape.fill < PLATE_FILL_RATIO) alpha else maskOfPlate(pixels)
    }

    /**
     * 从底板中分割出与底色不同的图形
     *
     * 从内容边缘采样底色，计算每个像素与底色的色差，用 Otsu 阈值分出图形并去掉噪点
     */
    private fun maskOfPlate(pixels: IntArray): IntArray? {
        val alpha = IntArray(pixels.size) { Color.alpha(pixels[it]) }
        val shape = shapeOf(alpha) ?: return null
        val bounds = shape.bounds
        val palette = paletteOf(pixels, alpha, bounds).takeIf { it.isNotEmpty() } ?: return null

        val distances = IntArray(pixels.size)
        val histogram = IntArray(256)
        for (i in pixels.indices) {
            if (alpha[i] < ALPHA_THRESHOLD) continue
            val distance = palette.minOf { colorDistance(pixels[i], it) }
            distances[i] = distance
            histogram[distance]++
        }
        val threshold = max(otsuThreshold(histogram), MIN_COLOR_DISTANCE)

        val mask = IntArray(pixels.size)
        for (i in pixels.indices) {
            if (alpha[i] < ALPHA_THRESHOLD) continue
            val weight = ((distances[i] - threshold + EDGE_SOFTNESS).toFloat() / (EDGE_SOFTNESS * 2)).coerceIn(0f, 1f)
            mask[i] = (alpha[i] * weight).roundToInt()
        }
        removeSmallComponents(mask, (shape.opaque * MIN_COMPONENT_RATIO).roundToInt())

        val coverage = mask.count { it >= 128 }.toFloat() / shape.opaque
        if (coverage < MIN_COVERAGE || coverage > MAX_COVERAGE) return null
        val result = shapeOf(mask) ?: return null
        return mask.takeIf { result.fill < SOLID_FILL_RATIO }
    }

    /** 从内容边缘带采样底色，最多返回 [MAX_PALETTE] 种颜色 */
    private fun paletteOf(pixels: IntArray, alpha: IntArray, bounds: Rect): List<Int> {
        val bandX = max(1, (bounds.width() * BAND_RATIO).roundToInt())
        val bandY = max(1, (bounds.height() * BAND_RATIO).roundToInt())
        // 按 RGB 各 4 位量化分桶，每桶记录数量和颜色总和
        val counts = IntArray(4096)
        val sums = LongArray(4096 * 3)
        var total = 0
        for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
            val inBand = x < bounds.left + bandX || x >= bounds.right - bandX || y < bounds.top + bandY || y >= bounds.bottom - bandY
            val i = y * LAYER_SIZE + x
            if (inBand.not() || alpha[i] < BAND_ALPHA) continue
            val color = pixels[i]
            val r = Color.red(color)
            val g = Color.green(color)
            val b = Color.blue(color)
            val key = (r shr 4 shl 8) or (g shr 4 shl 4) or (b shr 4)
            counts[key]++
            sums[key * 3] += r.toLong()
            sums[key * 3 + 1] += g.toLong()
            sums[key * 3 + 2] += b.toLong()
            total++
        }
        if (total == 0) return emptyList()
        return counts.indices.filter { counts[it] >= total * MIN_PALETTE_SHARE }
            .sortedByDescending { counts[it] }
            .take(MAX_PALETTE)
            .map {
                val count = counts[it]
                Color.rgb((sums[it * 3] / count).toInt(), (sums[it * 3 + 1] / count).toInt(), (sums[it * 3 + 2] / count).toInt())
            }
    }

    /** 加权 RGB 色差 (redmean)，缩放到 0~255 */
    private fun colorDistance(first: Int, second: Int): Int {
        val rMean = (Color.red(first) + Color.red(second)) / 2
        val r = Color.red(first) - Color.red(second)
        val g = Color.green(first) - Color.green(second)
        val b = Color.blue(first) - Color.blue(second)
        val squared = ((512 + rMean) * r * r shr 8) + 4 * g * g + ((767 - rMean) * b * b shr 8)
        return (sqrt(squared.toDouble()) / 3).toInt().coerceIn(0, 255)
    }

    /** Otsu 法计算直方图的最佳分割阈值，大于阈值的为图形 */
    private fun otsuThreshold(histogram: IntArray): Int {
        val total = histogram.sum()
        if (total == 0) return 255
        var sum = 0.0
        for (i in histogram.indices) sum += i.toDouble() * histogram[i]
        var sumBackground = 0.0
        var weightBackground = 0
        var bestVariance = 0.0
        var threshold = 0
        for (i in histogram.indices) {
            weightBackground += histogram[i]
            if (weightBackground == 0) continue
            val weightForeground = total - weightBackground
            if (weightForeground == 0) break
            sumBackground += i.toDouble() * histogram[i]
            val meanBackground = sumBackground / weightBackground
            val meanForeground = (sum - sumBackground) / weightForeground
            val diff = meanBackground - meanForeground
            val variance = weightBackground.toDouble() * weightForeground * diff * diff
            if (variance > bestVariance) {
                bestVariance = variance
                threshold = i
            }
        }
        return threshold
    }

    /** 清除面积小于 [minArea] 的孤立连通块 (四邻域) */
    private fun removeSmallComponents(mask: IntArray, minArea: Int) {
        if (minArea <= 1) return
        val visited = BooleanArray(mask.size)
        val queue = IntArray(mask.size)
        for (start in mask.indices) {
            if (visited[start] || mask[start] < 128) continue
            var head = 0
            var tail = 0
            queue[tail++] = start
            visited[start] = true
            while (head < tail) {
                val i = queue[head++]
                val x = i % LAYER_SIZE
                val y = i / LAYER_SIZE
                fun visit(next: Int) {
                    if (visited[next] || mask[next] < 128) return
                    visited[next] = true
                    queue[tail++] = next
                }
                if (x > 0) visit(i - 1)
                if (x < LAYER_SIZE - 1) visit(i + 1)
                if (y > 0) visit(i - LAYER_SIZE)
                if (y < LAYER_SIZE - 1) visit(i + LAYER_SIZE)
            }
            if (tail < minArea) for (k in 0 until tail) mask[queue[k]] = 0
        }
    }

    /**
     * 图形内容的边界和不透明像素数量
     * @param bounds 内容边界
     * @param opaque 不透明像素数量
     */
    private class Shape(val bounds: Rect, val opaque: Int) {
        /** 内容边界内不透明像素的比例 */
        val fill get() = opaque.toFloat() / (bounds.width() * bounds.height())
    }

    /**
     * 计算图形内容
     * @return [Shape] or null - 没有内容或内容过小时为空
     */
    private fun shapeOf(alpha: IntArray): Shape? {
        var left = LAYER_SIZE
        var top = LAYER_SIZE
        var right = -1
        var bottom = -1
        var opaque = 0
        for (y in 0 until LAYER_SIZE) for (x in 0 until LAYER_SIZE) {
            if (alpha[y * LAYER_SIZE + x] < ALPHA_THRESHOLD) continue
            opaque++
            if (x < left) left = x
            if (x > right) right = x
            if (y < top) top = y
            if (y > bottom) bottom = y
        }
        if (right < left || bottom < top) return null
        val bounds = Rect(left, top, right + 1, bottom + 1)
        if (max(bounds.width(), bounds.height()) < LAYER_SIZE * MIN_CONTENT_RATIO) return null
        return Shape(bounds, opaque)
    }

    /** 按内容裁切后居中放到正方形画布，输出白色 + 透明度的位图 */
    private fun toOutput(alpha: IntArray): Bitmap? {
        val bounds = shapeOf(alpha)?.bounds ?: return null
        val layer = createBitmap(LAYER_SIZE, LAYER_SIZE)
        layer.setPixels(IntArray(alpha.size) { Color.argb(alpha[it], 255, 255, 255) }, 0, LAYER_SIZE, 0, 0, LAYER_SIZE, LAYER_SIZE)
        val side = max(bounds.width(), bounds.height())
        val padding = (side * PADDING_RATIO).roundToInt()
        val canvasSide = side + padding * 2
        val left = bounds.left - (canvasSide - bounds.width()) / 2
        val top = bounds.top - (canvasSide - bounds.height()) / 2
        val source = Rect(left, top, left + canvasSide, top + canvasSide)
        val output = createBitmap(OUTPUT_SIZE, OUTPUT_SIZE)
        Canvas(output).drawBitmap(layer, source, Rect(0, 0, OUTPUT_SIZE, OUTPUT_SIZE), Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        layer.recycle()
        return output
    }
}
