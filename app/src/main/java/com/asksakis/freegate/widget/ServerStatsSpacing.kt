package com.asksakis.freegate.widget

import android.appwidget.AppWidgetManager
import android.content.Context
import android.os.Bundle
import android.widget.RemoteViews
import com.asksakis.freegate.R

/** Fits the paddings of [ServerStatsWidget] to the height the launcher gives it. */
internal object ServerStatsSpacing {

    /**
     * Reduce the paddings when the widget is too short for them, so that the labels under
     * the values are not cut. Both cases set every padding, because the launcher applies
     * an update to the views it already shows.
     */
    fun apply(context: Context, views: RemoteViews, options: Bundle) {
        val metrics = context.resources.displayMetrics
        val heightDp = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT)
        val compact = isCompact(heightDp, context.resources.configuration.fontScale)
        fun px(dp: Int) = (dp * metrics.density).toInt()
        val side = px(ROOT_PADDING_DP)
        val edge = px(if (compact) COMPACT_ROOT_PADDING_DP else ROOT_PADDING_DP)
        val tile = px(if (compact) COMPACT_TILE_PADDING_DP else TILE_PADDING_DP)
        views.setViewPadding(R.id.widget_root, side, edge, side, edge)
        views.setViewPadding(R.id.widget_tiles, 0, px(if (compact) COMPACT_GAP_DP else GAP_DP), 0, 0)
        TILES.forEach { views.setViewPadding(it, 0, tile, 0, tile) }
    }

    /** True when the full paddings and the text, which grows with [fontScale], need more height. */
    fun isCompact(heightDp: Int, fontScale: Float): Boolean =
        heightDp > 0 && heightDp < FULL_SPACING_DP + TEXT_HEIGHT_DP * fontScale

    private val TILES = intArrayOf(
        R.id.widget_tile_cpu,
        R.id.widget_tile_gpu,
        R.id.widget_tile_mem,
        R.id.widget_tile_inference,
    )

    // The full values match widget_server_stats.xml.
    private const val ROOT_PADDING_DP = 12
    private const val COMPACT_ROOT_PADDING_DP = 7
    private const val TILE_PADDING_DP = 8
    private const val COMPACT_TILE_PADDING_DP = 2
    private const val GAP_DP = 8
    private const val COMPACT_GAP_DP = 3

    /** The full paddings, the gap and the tile margins, from top to bottom. */
    private const val FULL_SPACING_DP = 52

    /** The three lines of text at font scale 1, with a small reserve. */
    private const val TEXT_HEIGHT_DP = 58
}
