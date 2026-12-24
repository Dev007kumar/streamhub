package com.example.webview

import android.webkit.WebView

/**
 * Injects lightweight uBlock-style cosmetic filtering (hiding ad slots & popunder banners),
 * neutralizing `window.open` popunders, and removing invisible click-jacking overlays that
 * streaming sites place over Play buttons.
 */
object CosmeticShieldScript {

    fun injectInto(webView: WebView, blockAds: Boolean, blockPopups: Boolean) {
        if (!blockAds && !blockPopups) return
        val script = buildScript(blockAds = blockAds, blockPopups = blockPopups)
        webView.evaluateJavascript(script, null)
    }

    internal fun buildScript(blockAds: Boolean, blockPopups: Boolean): String {
        val cssBlock = if (blockAds) {
            """
            if (!document.getElementById('__sitehub_cosmetic_css')) {
              var style = document.createElement('style');
              style.id = '__sitehub_cosmetic_css';
              style.textContent = [
                'ins.adsbygoogle',
                '[id^="div-gpt-ad"]',
                '[id^="google_ads_iframe"]',
                '[data-ad-slot]',
                '[data-ad-client]',
                '.adsbygoogle',
                '.ad-banner',
                '.ad-container',
                '.ad-wrapper',
                '.ad-slot',
                '.ad-box',
                '.ad-unit',
                '.ads-container',
                '.advertisement',
                '.sponsored-ad',
                '.popunder',
                '.popup-overlay[data-ad]',
                'iframe[src*="doubleclick.net"]',
                'iframe[src*="googlesyndication.com"]',
                'iframe[src*="exoclick.com"]',
                'iframe[src*="popads.net"]',
                'iframe[src*="adsterra.com"]',
                'iframe[src*="propellerads.com"]'
              ].join(',') + '{display:none!important;visibility:hidden!important;pointer-events:none!important;height:0!important;min-height:0!important;overflow:hidden!important;}';
              (document.head || document.documentElement).appendChild(style);
            }
            """.trimIndent()
        } else ""

        val popupBlock = if (blockPopups) {
            """
            if (!window.__sitehubPopupGuard) {
              window.__sitehubPopupGuard = true;
              var __sitehubOrigOpen = window.open;
              var __sitehubBlockedPop = /(popads\.net|popcash\.net|propellerads\.com|propu\.sh|popunder\.net|exoclick\.com|exosrv\.com|juicyads\.com|trafficjunky\.net|trafficstars\.com|clickadu\.com|hilltopads\.net|adsterra\.com|highperformanceformat\.com|profitableratecpm\.com|onclkds\.com|onclickalgo\.com|onclickmax\.com|onclickperformance\.com|tsyndicate\.com|adspyglass\.com|clksite\.com|go2cloud\.org|alwingulla\.com|dolohen\.com|effectivegatecpm\.com|rtmark\.net|shorte\.st|adf\.ly|ouo\.io|bc\.vc|clk\.sh|linkvertise\.com|doubleclick\.net|googleadservices\.com|googlesyndication\.com)/i;
              var __sitehubRawIpRe = /^(\d{1,3}\.){3}\d{1,3}$/;
              var __sitehubLastGesture = 0;
              var __sitehubLastOpen = 0;
              var __sitehubMark = function() { __sitehubLastGesture = Date.now(); };
              document.addEventListener('click', __sitehubMark, true);
              document.addEventListener('touchend', __sitehubMark, true);
              document.addEventListener('keydown', __sitehubMark, true);
              try {
                window.open = function(url, target, features) {
                  var raw = (typeof url === 'string') ? url.trim() : '';
                  var now = Date.now();
                  if ((now - __sitehubLastGesture) >= 1200) return null;
                  if (!raw || raw === 'about:blank') return null;
                  try {
                    var parsed = new URL(raw, window.location.href);
                    var proto = (parsed.protocol || '').toLowerCase();
                    if (proto !== 'http:' && proto !== 'https:') return null;
                    var host = (parsed.hostname || '').toLowerCase();
                    if (!host || __sitehubRawIpRe.test(host) || host.indexOf(':') !== -1) return null;
                    if (__sitehubBlockedPop.test(host)) return null;
                    if (parsed.origin !== window.location.origin) {
                      if ((now - __sitehubLastOpen) < 800) return null;
                      __sitehubLastOpen = now;
                    }
                    return __sitehubOrigOpen ? __sitehubOrigOpen.call(window, raw, target, features) : null;
                  } catch (e) { return null; }
                };
              } catch (e) {}
            }
            """.trimIndent()
        } else ""

        val overlayGuard = if (blockAds) {
            """
            (function() {
              function stripInvisibleTraps() {
                var vw = window.innerWidth || document.documentElement.clientWidth || 360;
                var vh = window.innerHeight || document.documentElement.clientHeight || 640;
                var nodes = document.querySelectorAll('a[target="_blank"], div[style*="z-index"], div[style*="fixed"]');
                for (var i = 0; i < nodes.length; i++) {
                  var el = nodes[i];
                  if (el.querySelector('video, iframe, button, input, [role="dialog"]')) continue;
                  var cs = window.getComputedStyle(el);
                  var z = parseInt(cs.zIndex, 10);
                  if (isNaN(z) || z < 999) continue;
                  var rect = el.getBoundingClientRect();
                  var coversScreen = rect.width >= vw * 0.7 && rect.height >= vh * 0.7;
                  var transparent = cs.opacity === '0' ||
                    cs.backgroundColor === 'rgba(0, 0, 0, 0)' ||
                    cs.backgroundColor === 'transparent';
                  var hasNoContent = (el.innerText || '').trim().length === 0 && el.children.length === 0;
                  if (coversScreen && transparent && hasNoContent) {
                    el.style.pointerEvents = 'none';
                    el.style.display = 'none';
                  }
                }
              }
              stripInvisibleTraps();
              if (!window.__sitehubTrapObserver && typeof MutationObserver !== 'undefined') {
                window.__sitehubTrapObserver = true;
                var obs = new MutationObserver(function() { stripInvisibleTraps(); });
                obs.observe(document.documentElement || document.body, { childList: true, subtree: true });
                setTimeout(function() { obs.disconnect(); }, 15000);
              }
            })();
            """.trimIndent()
        } else ""

        return """
            (function() {
              if (!document.documentElement) return;
              $cssBlock
              $popupBlock
              $overlayGuard
            })();
        """.trimIndent()
    }
}
