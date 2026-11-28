// Ant cam (#ants). The phone is the server: MJPEG at PHONE/video, and POST PHONE/focus with {x, y}
// as fractions of the frame (0,0 = top left) to refocus there. The stream only runs while #ants is
// open and the tab is visible, so visitors elsewhere on the site cost the phone nothing.
// With PHONE unset: localhost draws a stand-in colony (demo.js); anywhere else it says offline.
(() => {
  const LOCAL = /^(localhost|127\.0\.0\.1)$/.test(location.hostname);
  // The A12 over Tailscale, used only when the page runs on Aaroh's own machine: visitors' browsers must never be sent
  // at a private address. The public site needs the phone's https tunnel address here instead.
  const PHONE = LOCAL ? 'http://100.117.160.66:8080' : '';
  const sec = document.getElementById('ants'); if (!sec) return;
  const feed = sec.querySelector('.feed'), state = sec.querySelector('.state'), pic = feed.querySelector('img');
  let demo = null, retry = 0, poll = 0, lastAim = -1e9;
  if (!PHONE && LOCAL && window.antsDemo) {
    const c = document.createElement('canvas'); c.setAttribute('role', 'img'); c.setAttribute('aria-label', pic.alt);
    pic.replaceWith(c); demo = antsDemo(c);
  }
  if (matchMedia('(pointer: coarse)').matches) sec.querySelector('.hint').textContent = 'tap to focus';

  const set = s => { feed.dataset.state = s; state.textContent = s === 'idle' ? '' : s; };
  const want = () => location.hash === '#ants' && !document.hidden;
  const start = () => {
    if (demo) { demo.play(); return set('live'); }
    if (!PHONE) return set('offline');
    if (pic.getAttribute('src')) return;
    set('connecting'); pic.src = `${PHONE}/video?t=${Date.now()}`;
    // MJPEG's load event isn't reliable across browsers; the first decoded frame is.
    poll = setInterval(() => { if (pic.naturalWidth) { clearInterval(poll); set('live'); } }, 300);
  };
  const stop = () => { demo?.pause(); clearTimeout(retry); clearInterval(poll); pic.removeAttribute('src'); set('idle'); };
  // ponytail: a phone that hangs mid-stream without closing the connection shows a frozen "live" frame; add a stall check if that happens
  pic.addEventListener('error', () => {
    if (demo || !want()) return;
    clearInterval(poll); pic.removeAttribute('src'); set('offline'); retry = setTimeout(start, 10000);
  });

  feed.addEventListener('click', e => {
    // ponytail: per-viewer cooldown only; the phone has to rate-limit everyone together
    if (feed.dataset.state !== 'live' || e.timeStamp - lastAim < 1500) return;
    lastAim = e.timeStamp;
    const r = feed.getBoundingClientRect(), x = (e.clientX - r.left) / r.width, y = (e.clientY - r.top) / r.height;
    const aim = document.createElement('i'); aim.className = 'aim';
    aim.style.left = x * 100 + '%'; aim.style.top = y * 100 + '%'; feed.append(aim); setTimeout(() => aim.remove(), 1200);
    if (demo) return demo.focus();
    fetch(`${PHONE}/focus`, { method: 'POST', mode: 'no-cors', body: JSON.stringify({ x: +x.toFixed(3), y: +y.toFixed(3) }) })
      .catch(err => console.warn('ant cam: focus request failed', err));
  });

  const sync = () => want() ? start() : stop();
  addEventListener('hashchange', sync); document.addEventListener('visibilitychange', sync); sync();
})();
