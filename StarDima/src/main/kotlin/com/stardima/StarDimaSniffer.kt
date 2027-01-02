package com.stardima

/** What the hidden browser saw while the watch page was running. */
internal class SniffResult(
    val html: String?,
    val urls: List<String>
)

// Runs in the page: presses play (and later the other servers), then reports
// every stream address the page knows about.
internal val SNIFF_SCRIPT = """
(function(phase) {
    try {
        var out = [];
        function add(u) {
            if (!u || typeof u !== 'string') return;
            u = u.trim();
            if (out.indexOf(u) < 0) out.push(u);
        }
        function clickAll(sel) {
            try {
                Array.prototype.forEach.call(document.querySelectorAll(sel), function(e) {
                    try { e.click(); } catch (_) {}
                });
            } catch (_) {}
        }
        function clickByText(re) {
            try {
                Array.prototype.forEach.call(document.querySelectorAll('button,a,[role=button],li,div,span'), function(e) {
                    try {
                        if (e.children.length > 2) return;
                        var t = (e.textContent || '').trim();
                        if (t && t.length <= 28 && re.test(t)) { e.click(); }
                    } catch (_) {}
                });
            } catch (_) {}
        }
        // Always try the play button; the page may still be loading early on.
        clickAll('.vjs-big-play-button,.jw-icon-display,.play-button,.btn-play,.pd-play,[class*=play-button],[class*=big-play],button[aria-label*=Play],button[aria-label*=play],[data-play],[data-url]');
        clickByText(/^(اضغط للتشغيل|تشغيل|شاهد الآن|Play|Play now|Watch|Watch now)$/i);
        if (phase > 0) {
            var servers = [];
            try {
                servers = Array.prototype.filter.call(
                    document.querySelectorAll('button,[role=button],a,li,div,span'),
                    function(e) {
                        return e.children.length === 0 && /^(Server|سيرفر|سيرفرات|سيرفر رقم)\s*\d+$/i.test((e.textContent || '').trim());
                    }
                );
            } catch (_) {}
            if (servers.length >= phase) {
                try { servers[phase - 1].click(); } catch (_) {}
            }
        }
        try {
            Array.prototype.forEach.call(document.querySelectorAll('video'), function(v) {
                add(v.currentSrc || v.src || '');
                try {
                    Array.prototype.forEach.call(v.querySelectorAll('source'), function(s) {
                        add(s.src || s.getAttribute('src') || '');
                    });
                } catch (_) {}
                try { v.muted = true; if (v.paused) v.play(); } catch (_) {}
            });
        } catch (_) {}
        try {
            Array.prototype.forEach.call(document.querySelectorAll('iframe'), function(f) {
                add(f.src || f.getAttribute('data-src') || '');
            });
        } catch (_) {}
        try {
            Array.prototype.forEach.call(document.querySelectorAll('[data-url],[data-file],[data-video],[data-source],[data-stream],[data-embed],[data-player],[data-link]'), function(e) {
                ['data-url','data-file','data-video','data-source','data-stream','data-embed','data-player','data-link'].forEach(function(a) {
                    try { add(e.getAttribute(a) || ''); } catch (_) {}
                });
            });
        } catch (_) {}
        try {
            performance.getEntriesByType('resource').forEach(function(e) { add(e.name); });
        } catch (_) {}
        var h = (document.documentElement && document.documentElement.outerHTML) || '';
        h = h.split('\\/').join('/').split('&amp;').join('&');
        var re = /https?:\/\/[^"'\s<>\\)]+?\.(?:m3u8|mp4|mkv|webm|mov|m4v)(?:\?[^"'\s<>\\)]*)?/g;
        var m;
        while ((m = re.exec(h)) !== null) { add(m[0]); }
        return JSON.stringify(out);
    } catch (e) {
        return JSON.stringify([]);
    }
})(__PHASE__)
""".trimIndent()
