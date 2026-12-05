package com.linkecosystem.linkviewer.ads

import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdView
import com.linkecosystem.linkviewer.utils.AppLogger

/**
 * Small helper for wiring AdViews. Keeps the ad code in one place so screens
 * just call [attach] with their banner view.
 */
object Ads {

    /**
     * Ad banners are disabled for now. Flip this to true (and keep the banner
     * containers visible) when ads are reintroduced.
     */
    const val ENABLED = false

    /**
     * Sets the (currently test) unit ID and loads the first ad. The container
     * stays visible because the layout already reserves the fixed-height strip
     * even before the first ad fills.
     *
     * Never throws: a failure (no Google Play Services, no network) just logs
     * and leaves the reserved strip blank.
     */
    fun attach(adView: AdView?) {
        if (!ENABLED) {
            adView?.apply {
                visibility = android.view.View.GONE
                (parent as? android.view.View)?.visibility = android.view.View.GONE
            }
            return
        }
        if (adView == null) {
            AppLogger.w("Ads.attach: banner view is null")
            return
        }
        try {
            // adUnitId is already set in view_ad_banner.xml via ads:adUnitId.
            // Do NOT set it again here — the AdMob SDK throws
            // IllegalStateException("The ad unit ID can only be set once on AdView")
            // if you try to reassign it after an ad has loaded, crashing the app
            // on every launch after the first.
            adView.loadAd(AdRequest.Builder().build())
            AppLogger.i("Ads.attach: banner load requested (${adView.adUnitId})")
        } catch (t: Throwable) {
            AppLogger.e("Ads.attach: failed to load banner — continuing without ads", t)
        }
    }
}
