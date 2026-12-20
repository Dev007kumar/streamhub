package com.example.webview

import android.webkit.JavascriptInterface
import android.webkit.WebView

/**
 * Lightweight JS bridge that observes HTML5 video playback inside a WebView tab so
 * SwipeRefreshLayout can disable pull-to-refresh while a video is playing.
 */
class MediaPlaybackDetector(
    private val onVideoPlayingChanged: (Boolean) -> Unit
) {

    @JavascriptInterface
    fun setVideoPlaying(playing: Boolean) {
        onVideoPlayingChanged(playing)
    }

    fun injectInto(webView: WebView) {
        webView.evaluateJavascript(DETECTOR_SCRIPT, null)
    }

    companion object {
        const val JS_INTERFACE_NAME = "SiteHubMediaBridge"

        private val DETECTOR_SCRIPT = """
            (function() {
              if (window.__sitehubMediaHooked) return;
              window.__sitehubMediaHooked = true;
              var lastState = false;
              function checkVideos() {
                var playing = false;
                var videos = document.querySelectorAll('video');
                for (var i = 0; i < videos.length; i++) {
                  var v = videos[i];
                  if (!v.paused && !v.ended && v.readyState >= 2) {
                    playing = true;
                    break;
                  }
                }
                if (playing !== lastState) {
                  lastState = playing;
                  if (window.$JS_INTERFACE_NAME && window.$JS_INTERFACE_NAME.setVideoPlaying) {
                    window.$JS_INTERFACE_NAME.setVideoPlaying(playing);
                  }
                }
              }
              document.addEventListener('play', checkVideos, true);
              document.addEventListener('pause', checkVideos, true);
              document.addEventListener('ended', checkVideos, true);
              setInterval(checkVideos, 1200);
              checkVideos();
            })();
        """.trimIndent()
    }
}
