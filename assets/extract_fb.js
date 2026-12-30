// Facebook Stage 3 WebView fallback extractor for Grab
(function () {
  try {
    const html = document.documentElement ? document.documentElement.innerHTML : '';
    const unesc = (s) => s.replace(/\\\//g, '/').replace(/\\u([0-9a-fA-F]{4})/g, (m, c) => String.fromCharCode(parseInt(c, 16))).replace(/&amp;/g, '&');
    const variants = [];
    const seen = new Set();
    const add = (label, u, h) => {
      if (!u) return;
      const clean = unesc(u);
      if (!clean.startsWith('https://') || seen.has(clean)) return;
      seen.add(clean);
      variants.push({ label, url: clean, kind: 'progressive', height: h });
    };

    const hd = html.match(/"(?:browser_native_hd_url|playable_url_quality_hd|hd_src)"\s*:\s*"(https?:[^"]+)"/);
    if (hd) add('HD', hd[1], 720);
    const sd = html.match(/"(?:browser_native_sd_url|playable_url|sd_src)"\s*:\s*"(https?:[^"]+)"/);
    if (sd) add('SD', sd[1], 480);

    const vid = document.querySelector('video');
    if (vid) {
      const src = vid.currentSrc || vid.src || (vid.querySelector('source') && vid.querySelector('source').src);
      if (src && src.startsWith('https://')) add(vid.videoHeight ? (vid.videoHeight + 'p') : 'HD', src, vid.videoHeight || 720);
    }

    if (!variants.length) {
      return GrabBridge.done('', 'This Facebook video may be private or require a login.');
    }
    const cover = (document.querySelector('meta[property="og:image"]') || {}).content || (vid && vid.poster) || '';
    const title = (document.querySelector('meta[property="og:title"]') || {}).content || document.title || '';
    GrabBridge.done(JSON.stringify({
      platform: 'fb',
      author: 'facebook',
      title: title,
      is_short: location.pathname.includes('/reel/'),
      grab_slides: [{ cover: cover, variants: variants }]
    }), '');
  } catch (e) {
    GrabBridge.done('', 'Could not read Facebook video (' + e.name + ').');
  }
})
