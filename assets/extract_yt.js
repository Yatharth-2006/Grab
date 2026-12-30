// YouTube Stage 3 WebView fallback extractor for Grab (public non-DRM streams)
(function (videoId) {
  try {
    const player = document.getElementById('movie_player');
    const pr = [player && player.getPlayerResponse && player.getPlayerResponse(), window.ytInitialPlayerResponse]
      .find(p => p && p.streamingData && (!videoId || !p.videoDetails || p.videoDetails.videoId === videoId));
    if (pr && pr.streamingData) {
      const sd = pr.streamingData;
      const vd = pr.videoDetails || {};
      const adaptive = (sd.adaptiveFormats || []).filter(f => f.url && f.url.startsWith('https://') && !f.drmFamilies);
      const prog = (sd.formats || []).filter(f => f.url && f.url.startsWith('https://') && !f.drmFamilies);
      const m4a = adaptive.filter(f => (f.mimeType || '').startsWith('audio/mp4')).sort((a, b) => (b.bitrate || 0) - (a.bitrate || 0))[0];
      const audioUrl = m4a ? m4a.url : '';
      const variants = [];
      const seen = new Set();
      if (audioUrl) {
        adaptive
          .filter(f => (f.mimeType || '').startsWith('video/mp4') && ((f.mimeType || '').includes('avc1') || (f.mimeType || '').includes('hvc1')))
          .sort((a, b) => (b.height || 0) - (a.height || 0))
          .forEach(f => {
            const h = f.height || 0;
            if (h > 0 && !seen.has(h)) {
              seen.add(h);
              variants.push({ label: h + 'p', url: f.url, audio_url: audioUrl, kind: 'dash', height: h, bytes: Number(f.contentLength || 0) + Number((m4a && m4a.contentLength) || 0) });
            }
          });
      }
      prog.filter(f => (f.mimeType || '').startsWith('video/mp4')).forEach(f => {
        const h = f.height || 360;
        if (!seen.has(h)) {
          seen.add(h);
          variants.push({ label: h + 'p', url: f.url, kind: 'progressive', height: h, bytes: Number(f.contentLength || 0) });
        }
      });
      if (variants.length || audioUrl) {
        const thumbs = (vd.thumbnail && vd.thumbnail.thumbnails) || [];
        const cover = (thumbs.length ? thumbs[thumbs.length - 1].url : '') || ('https://i.ytimg.com/vi/' + videoId + '/hqdefault.jpg');
        return GrabBridge.done(JSON.stringify({
          platform: 'yt',
          author: vd.author || 'youtube',
          title: vd.title || '',
          duration_sec: Number(vd.lengthSeconds || 0),
          is_short: location.pathname.includes('/shorts/'),
          audio_url: audioUrl,
          grab_slides: [{ cover: cover, variants: variants }]
        }), '');
      }
    }
    GrabBridge.done('', 'This YouTube video may be private, age-restricted, or DRM-protected.');
  } catch (e) {
    GrabBridge.done('', 'Could not read YouTube video (' + e.name + ').');
  }
})
