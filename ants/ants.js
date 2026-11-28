// Ant cam. The phone is the server: MJPEG at PHONE/video, and POST PHONE/focus with {x, y} as fractions of the frame
// (0,0 = top left) to refocus there. The stream runs only while the page is visible.
(() => {
  // The A12's public address: TailSocks on the phone runs a Tailscale Funnel from here to the Ant cam app on port 8080.
  // Aaroh's own tailnet devices reach the same name privately; everyone else through Tailscale's public relay.
  const PHONE = 'https://samsung-sm-a125u.tailc8f934.ts.net';
  const UPSIDE_DOWN = true; // the phone is mounted upside down: show the picture turned 180 degrees (set false if remounted)
  const feed = document.querySelector('.feed'), state = document.querySelector('.state'), pic = feed.querySelector('img');
  const msg = feed.querySelector('.msg');
  if (UPSIDE_DOWN) feed.classList.add('flip');
  const text = new TextDecoder();
  let live = null, retry = 0, shown = '', lastAim = -1e9;
  if (matchMedia('(pointer: coarse)').matches) document.querySelector('.hint').textContent = 'tap to focus';

  const set = s => {
    feed.dataset.state = s;
    state.textContent = s === 'idle' ? '' : s;
    msg.textContent = s === 'full' ? 'capacity reached, trying again soon' : 'offline right now';
  };

  // The page reads the MJPEG stream itself instead of handing it to <img src>: browsers don't say when an image
  // stream drops or stalls, and the page has to notice to reconnect (the phone restarting, a Wi-Fi blip).
  const start = () => {
    if (live || document.hidden) return;
    if (!PHONE) return set('offline');
    const ctl = new AbortController();
    live = ctl;
    set('connecting');
    let heard = performance.now();
    const watchdog = setInterval(() => { if (performance.now() - heard > 6000) ctl.abort(new Error('no frames for 6 s')); }, 1000);
    read(ctl.signal, () => { heard = performance.now(); })
      .catch(err => {
        if (live !== ctl) return; // stopped on purpose, or a newer connection replaced this one
        console.warn('ant cam: stream lost:', err?.message ?? err);
        live = null;
        const full = err?.full === true; // the phone already has as many viewers as it serves
        set(full ? 'full' : 'offline');
        retry = setTimeout(start, full ? 20000 : 3000);
      })
      .finally(() => clearInterval(watchdog));
  };
  const stop = () => { clearTimeout(retry); const c = live; live = null; c?.abort(); set('idle'); };

  async function read(signal, heardSomething) {
    const res = await fetch(`${PHONE}/video`, { signal, cache: 'no-store' });
    if (res.status === 503) throw Object.assign(new Error('capacity reached'), { full: true });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const r = res.body.getReader();
    let buf = new Uint8Array(0);
    for (;;) {
      const { done, value } = await r.read();
      if (done) throw new Error('stream ended');
      heardSomething();
      const b = new Uint8Array(buf.length + value.length);
      b.set(buf); b.set(value, buf.length); buf = b;
      for (let f; (f = part(buf)); buf = buf.subarray(f.end)) show(f.jpeg);
    }
  }

  // One part of the stream ("--frame", headers with Content-Length: n, a blank line, n bytes of JPEG) from the front
  // of b, or null while it's still arriving.
  function part(b) {
    let h = -1;
    for (let i = 0; i + 3 < b.length; i++) if (b[i] === 13 && b[i + 1] === 10 && b[i + 2] === 13 && b[i + 3] === 10) { h = i; break; }
    if (h < 0) return null;
    const n = /content-length:\s*(\d+)/i.exec(text.decode(b.subarray(0, h)));
    if (!n) throw new Error('a frame without a length');
    if (Number(n[1]) > 12e6) throw new Error('a frame over 12 MB'); // video ~100 KB, snapshots a few MB; don't buffer a broken one
    const end = h + 4 + Number(n[1]);
    return end <= b.length ? { jpeg: b.slice(h + 4, end), end } : null;
  }

  function show(jpeg) {
    if (!jpeg.length) return; // an empty part: the phone saying it's alive while nothing has moved
    const url = URL.createObjectURL(new Blob([jpeg], { type: 'image/jpeg' }));
    pic.src = url;
    if (shown) URL.revokeObjectURL(shown);
    shown = url;
    if (feed.dataset.state !== 'live') set('live');
  }

  feed.addEventListener('click', e => {
    // ponytail: per-viewer cooldown only; the phone rate-limits everyone together
    if (feed.dataset.state !== 'live' || e.timeStamp - lastAim < 1500) return;
    lastAim = e.timeStamp;
    const r = feed.getBoundingClientRect(), x = (e.clientX - r.left) / r.width, y = (e.clientY - r.top) / r.height;
    const aim = document.createElement('i'); aim.className = 'aim';
    aim.style.left = x * 100 + '%'; aim.style.top = y * 100 + '%'; feed.append(aim); setTimeout(() => aim.remove(), 1200);
    const [fx, fy] = UPSIDE_DOWN ? [1 - x, 1 - y] : [x, y]; // the camera's own frame is the other way up
    fetch(`${PHONE}/focus`, { method: 'POST', mode: 'no-cors', body: JSON.stringify({ x: +fx.toFixed(3), y: +fy.toFixed(3) }) })
      .catch(err => console.warn('ant cam: focus request failed', err));
  });

  // Manual focus for when autofocus can't decide (fog on the glass): the slider moves the lens directly, near to far.
  // While it's dragged, at most one request is in flight, then the latest position goes.
  const slider = document.querySelector('.lens input');
  let lensBusy = false, lensWant = null;
  const sendLens = () => {
    if (lensBusy || lensWant === null) return;
    const d = lensWant; lensWant = null; lensBusy = true;
    fetch(`${PHONE}/lens`, { method: 'POST', mode: 'no-cors', body: JSON.stringify({ d }) })
      .catch(err => console.warn('ant cam: manual focus failed', err))
      .finally(() => setTimeout(() => { lensBusy = false; sendLens(); }, 200));
  };
  slider.addEventListener('input', () => { lensWant = +(1 - slider.value / 1000).toFixed(3); sendLens(); }); // 1 = nearest
  fetch(`${PHONE}/status`, { cache: 'no-store' }) // start the slider where the lens is, if someone set it by hand
    .then(r => r.json()).then(s => { if (s.lens >= 0) slider.value = Math.round((1 - s.lens) * 1000); })
    .catch(err => console.warn('ant cam: no status', err));

  document.addEventListener('visibilitychange', () => document.hidden ? stop() : start());
  start();
})();
