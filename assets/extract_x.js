// X / Twitter Stage 3 WebView fallback extractor for Grab
(function () {
  try {
    const variants = [];
    const seen = new Set();
    const vid = document.querySelector('video');
    if (vid) {
      const srcs = [];
      if (vid.currentSrc) srcs.push(vid.currentSrc);
      if (vid.src) srcs.push(vid.src);
      vid.querySelectorAll('source').forEach(s => { if (s.src) srcs.push(s.src); });
      for (const u of srcs) {
        if (u && u.startsWith('https://') && !seen.has(u)) {
          seen.add(u);
          const isHls = u.includes('.m3u8');
          variants.push({ label: isHls ? 'HD Stream' : 'MP4', url: u, kind: isHls ? 'hls' : 'progressive', height: 720 });
        }
      }
    }
    if (!variants.length) {
      return GrabBridge.done('', 'No public video found in this X post.');
    }
    const cover = (vid && vid.poster) || (document.querySelector('meta[property="og:image"]') || {}).content || '';
    const title = (document.querySelector('meta[property="og:description"]') || {}).content || document.title || '';
    GrabBridge.done(JSON.stringify({
      platform: 'x',
      author: 'x',
      title: title,
      grab_slides: [{ cover: cover, variants: variants }]
    }), '');
  } catch (e) {
    GrabBridge.done('', 'Could not read X video (' + e.name + ').');
  }
})
