package com.example.adblock

/**
 * Generates safe, scoped cosmetic filtering CSS + debounced `MutationObserver` JavaScript
 * and a gesture-aware `window.open()` guard.
 *
 * Design rules:
 * - Never hides elements based solely on generic `"ad"` strings/classes to prevent false positives.
 * - Never exposes an unrestricted `JavascriptInterface` to untrusted webpages.
 * - Preserves legitimate dialogs, video players, authentication forms, and payment widgets.
 */
class CosmeticFilter {

    @Volatile
    private var globalSelectors: Set<String> = emptySet()

    @Volatile
    private var domainSelectors: Map<String, Set<String>> = emptyMap()

    @Volatile
    private var domainExceptions: Map<String, Set<String>> = emptyMap()

    fun updateFromBundle(bundle: FilterRuleParser.ParsedFilterSet) {
        globalSelectors = bundle.globalCosmeticSelectors
        domainSelectors = bundle.domainCosmeticSelectors
        domainExceptions = bundle.cosmeticExceptions
    }

    fun selectorCount(): Int = BASE_COSMETIC_SELECTORS.size + globalSelectors.size

    fun resolveSelectorsForHost(pageUrlOrHost: String?): List<String> {
        val host = if (pageUrlOrHost?.contains("://") == true) {
            AdBlockHostUtils.extractHost(pageUrlOrHost)
        } else {
            AdBlockHostUtils.normalizeHost(pageUrlOrHost)
        }

        val combined = LinkedHashSet<String>()
        combined.addAll(BASE_COSMETIC_SELECTORS)
        combined.addAll(globalSelectors.take(MAX_DYNAMIC_GLOBAL_SELECTORS))

        if (host != null) {
            val root = AdBlockHostUtils.registrableDomain(host)
            domainSelectors[host]?.let { combined.addAll(it) }
            if (root != host) {
                domainSelectors[root]?.let { combined.addAll(it) }
            }
            val exceptions = LinkedHashSet<String>()
            domainExceptions[host]?.let { exceptions.addAll(it) }
            if (root != host) {
                domainExceptions[root]?.let { exceptions.addAll(it) }
            }
            if (exceptions.isNotEmpty()) {
                combined.removeAll(exceptions)
            }
        }

        return combined.filter { FilterRuleParser.isSafeCosmeticSelector(it) }
    }

    /**
     * Builds an idempotent JavaScript snippet injected at page finish / SPA navigation.
     */
    fun buildScript(
        pageUrl: String?,
        blockCosmetic: Boolean,
        blockPopups: Boolean
    ): String {
        if (!blockCosmetic && !blockPopups) return ""

        val cssBlock = if (blockCosmetic) {
            val selectors = resolveSelectorsForHost(pageUrl)
            val jsSelectorsArray = selectors.joinToString(",") { escapeJsSingleQuoted(it) }
            """
            if (!document.getElementById('__streamhub_cosmetic_css')) {
              var shStyle = document.createElement('style');
              shStyle.id = '__streamhub_cosmetic_css';
              shStyle.textContent = [$jsSelectorsArray].join(',') + '{display:none!important;visibility:hidden!important;pointer-events:none!important;height:0!important;min-height:0!important;max-height:0!important;overflow:hidden!important;}';
              (document.head || document.documentElement).appendChild(shStyle);
            }
            """.trimIndent()
        } else ""

        // Gesture- & allowlist-aware window.open guard (preserves same-origin, OAuth, payment, and legitimate user-tapped video links while blocking ads & pop-unders)
        val popupBlock = if (blockPopups) {
            """
            if (!window.__streamhubPopupGuard) {
              window.__streamhubPopupGuard = true;
              var __shOrigOpen = window.open;
              var __shTrusted = /(accounts\.google\.com|appleid\.apple\.com|login\.microsoftonline\.com|github\.com|auth0\.com|okta\.com|stripe\.com|paypal\.com|razorpay\.com|adyen\.com|braintreegateway\.com|challenges\.cloudflare\.com)/i;
              var __shBlockedPop = /(popads\.net|popcash\.net|propellerads\.com|propu\.sh|popunder\.net|exoclick\.com|exosrv\.com|juicyads\.com|trafficjunky\.net|trafficstars\.com|clickadu\.com|hilltopads\.net|adsterra\.com|highperformanceformat\.com|profitableratecpm\.com|onclkds\.com|onclickalgo\.com|onclickmax\.com|onclickperformance\.com|tsyndicate\.com|adspyglass\.com|clksite\.com|go2cloud\.org|alwingulla\.com|dolohen\.com|effectivegatecpm\.com|rtmark\.net|shorte\.st|adf\.ly|ouo\.io|bc\.vc|clk\.sh|linkvertise\.com|doubleclick\.net|googleadservices\.com|googlesyndication\.com)/i;
              var __shRawIpRe = /^(\d{1,3}\.){3}\d{1,3}$/;
              var __shLastGestureTs = 0;
              var __shLastCrossOpenTs = 0;
              var __shMarkGesture = function() { __shLastGestureTs = Date.now(); };
              document.addEventListener('click', __shMarkGesture, true);
              document.addEventListener('touchend', __shMarkGesture, true);
              document.addEventListener('keydown', __shMarkGesture, true);
              try {
                window.open = function(url, target, features) {
                  var raw = (typeof url === 'string') ? url.trim() : '';
                  var now = Date.now();
                  var gestureFresh = (now - __shLastGestureTs) < 1200;
                  if (!gestureFresh) return null;
                  if (!raw || raw === 'about:blank') return null;
                  try {
                    var parsed = new URL(raw, window.location.href);
                    var proto = (parsed.protocol || '').toLowerCase();
                    if (proto !== 'http:' && proto !== 'https:') return null;
                    var host = (parsed.hostname || '').toLowerCase();
                    if (!host || __shRawIpRe.test(host) || host.indexOf(':') !== -1) return null;
                    if (__shBlockedPop.test(host)) return null;
                    if (__shTrusted.test(host) || parsed.origin === window.location.origin) {
                      return __shOrigOpen ? __shOrigOpen.call(window, raw, target, features) : null;
                    }
                    if ((now - __shLastCrossOpenTs) < 800) return null;
                    __shLastCrossOpenTs = now;
                    return __shOrigOpen ? __shOrigOpen.call(window, raw, target, features) : null;
                  } catch (e) {
                    return null;
                  }
                };
              } catch (e) {}
            }
            """.trimIndent()
        } else ""

        // Debounced MutationObserver to strip invisible click-jacking traps & newly injected ad iframes
        val observerBlock = if (blockCosmetic) {
            """
            (function() {
              var __shAdIframeRe = /(doubleclick\.net|googlesyndication\.com|exoclick\.com|popads\.net|popcash\.net|adsterra\.com|propellerads\.com|clickadu\.com|trafficjunky\.net|juicyads\.com|hilltopads\.net)/i;
              function __shCleanup() {
                var vw = window.innerWidth || document.documentElement.clientWidth || 360;
                var vh = window.innerHeight || document.documentElement.clientHeight || 640;
                var traps = document.querySelectorAll('a[target="_blank"], div[style*="z-index"], div[style*="position: fixed"], div[style*="position:fixed"]');
                for (var i = 0; i < traps.length; i++) {
                  var el = traps[i];
                  if (el.querySelector('video, iframe, button, input, select, textarea, [role="dialog"], [role="alertdialog"]')) continue;
                  var cs = window.getComputedStyle(el);
                  var z = parseInt(cs.zIndex, 10);
                  if (isNaN(z) || z < 999) continue;
                  var rect = el.getBoundingClientRect();
                  var covers = rect.width >= vw * 0.7 && rect.height >= vh * 0.7;
                  var transparent = cs.opacity === '0' || cs.backgroundColor === 'rgba(0, 0, 0, 0)' || cs.backgroundColor === 'transparent';
                  var empty = (el.innerText || '').trim().length === 0 && el.children.length === 0;
                  if (covers && transparent && empty) {
                    el.style.pointerEvents = 'none';
                    el.style.display = 'none';
                  }
                }
                var frames = document.querySelectorAll('iframe[src]');
                for (var j = 0; j < frames.length; j++) {
                  var src = frames[j].getAttribute('src') || '';
                  if (__shAdIframeRe.test(src)) {
                    frames[j].style.display = 'none';
                    frames[j].style.visibility = 'hidden';
                    frames[j].setAttribute('data-sh-blocked', '1');
                  }
                }
              }
              __shCleanup();
              if (!window.__streamhubTrapObs && typeof MutationObserver !== 'undefined') {
                window.__streamhubTrapObs = true;
                var __shTimer = null;
                var __shObs = new MutationObserver(function() {
                  if (__shTimer) return;
                  __shTimer = setTimeout(function() {
                    __shTimer = null;
                    __shCleanup();
                  }, 250);
                });
                __shObs.observe(document.documentElement || document.body, { childList: true, subtree: true });
                setTimeout(function() { __shObs.disconnect(); }, 25000);
              }
            })();
            """.trimIndent()
        } else ""

        return """
            (function() {
              if (!document.documentElement) return;
              $cssBlock
              $popupBlock
              $observerBlock
            })();
        """.trimIndent()
    }

    private fun escapeJsSingleQuoted(input: String): String {
        val escaped = input
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "")
            .replace("\r", "")
        return "'$escaped'"
    }

    companion object {
        private const val MAX_DYNAMIC_GLOBAL_SELECTORS = 220

        // Carefully scoped ad-slot selectors — zero generic ".ad" / "#ad" rules to avoid breaking sites
        internal val BASE_COSMETIC_SELECTORS: List<String> = listOf(
            "ins.adsbygoogle",
            ".adsbygoogle",
            "[id^=\"div-gpt-ad\"]",
            "[id^=\"google_ads_iframe\"]",
            "[data-ad-slot]",
            "[data-ad-client]",
            "[data-google-query-id]",
            ".ad-banner",
            ".ad-container",
            ".ad-wrapper",
            ".ad-slot",
            ".ad-unit",
            ".ads-container",
            ".advertisement",
            ".sponsored-ad",
            ".native-ad-container",
            ".sticky-ad-banner",
            ".floating-ad-widget",
            ".popunder",
            ".popup-overlay[data-ad]",
            ".taboola-widget",
            "#taboola-below-article-thumbnails",
            ".OUTBRAIN",
            "[id^=\"outbrain_widget_\"]",
            "iframe[src*=\"doubleclick.net\"]",
            "iframe[src*=\"googlesyndication.com\"]",
            "iframe[src*=\"exoclick.com\"]",
            "iframe[src*=\"popads.net\"]",
            "iframe[src*=\"popcash.net\"]",
            "iframe[src*=\"adsterra.com\"]",
            "iframe[src*=\"propellerads.com\"]",
            "iframe[src*=\"clickadu.com\"]",
            "iframe[src*=\"trafficjunky.net\"]"
        )
    }
}
