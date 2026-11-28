// Mock only, never ships: a drawn stand-in for the phone's feed so the #ants page can be judged before
// the phone exists. A close-up of a test-tube nest: dry end on the left, brood against the cotton, water behind it.
window.antsDemo = cv => {
  const g = cv.getContext('2d'), VW = 1600, VH = 900, still = matchMedia('(prefers-reduced-motion: reduce)').matches;
  const TOP = 110, BOT = 790, CY = 450, R = 340, COT = 980, COT2 = 1080, END = 1260; // walls, cotton plug, centre of the round end
  const BX = 830, BY = 630;                                                          // the brood pile
  let rs, k = 1, back, front, grain, raf = 0, last = 0;
  const rnd = () => (rs = rs * 16807 % 2147483647) / 2147483647; // seeded, so the nest looks the same at every size
  const tube = x => { x.beginPath(); x.moveTo(-50, TOP); x.lineTo(END, TOP); x.arc(END, CY, R, -Math.PI / 2, Math.PI / 2); x.lineTo(-50, BOT); x.closePath(); };
  const layer = paint => { const c = document.createElement('canvas'); c.width = cv.width; c.height = cv.height;
    const x = c.getContext('2d'); x.setTransform(k, 0, 0, k, 0, 0); paint(x); return c; };

  const bake = (w, h) => {
    cv.width = w; cv.height = h; k = w / VW; rs = 7;
    back = layer(x => {
      x.fillStyle = '#0d0d0d'; x.fillRect(0, 0, VW, VH);
      const gl = x.createLinearGradient(0, TOP, 0, BOT); // a cylinder: brighter through the middle
      [[0, '#181818'], [.42, '#343434'], [.8, '#2a2a2a'], [1, '#141414']].forEach(([o, c]) => gl.addColorStop(o, c));
      tube(x); x.fillStyle = gl; x.fill();
      x.save(); tube(x); x.clip();
      x.fillStyle = 'rgba(255,255,255,.05)'; x.fillRect(COT2, TOP, VW, BOT - TOP);                  // water
      x.fillStyle = 'rgba(255,255,255,.1)'; x.beginPath(); x.ellipse(1330, 250, 30, 18, 0, 0, 7); x.fill(); // air bubble
      x.fillStyle = '#5e5e5e'; x.fillRect(COT, TOP, COT2 - COT, BOT - TOP);                          // cotton
      x.lineWidth = 1.3;
      for (let i = 0; i < 1100; i++) {
        const fx = COT - 6 + rnd() * (COT2 - COT + 12), fy = TOP + rnd() * (BOT - TOP), a = rnd() * Math.PI, l = 6 + rnd() * 20;
        x.strokeStyle = `hsl(0 0% ${48 + rnd() * 36}% / .55)`;
        x.beginPath(); x.moveTo(fx, fy); x.lineTo(fx + Math.cos(a) * l, fy + Math.sin(a) * l); x.stroke();
      }
      for (let i = 0; i < 70; i++) {                                                                  // debris
        x.fillStyle = rnd() < .6 ? 'rgba(0,0,0,.45)' : 'rgba(255,255,255,.12)';
        x.beginPath(); x.arc(rnd() * COT, TOP + 20 + rnd() * (BOT - TOP - 40), .8 + rnd() * 2.2, 0, 7); x.fill();
      }
      for (let i = 0; i < 30; i++) {                                                                  // eggs and larvae
        const bx = BX + (rnd() + rnd() - 1) * 170, by = BY + (rnd() + rnd() - 1) * 95, big = rnd() < .45, a = rnd() * Math.PI;
        x.fillStyle = `hsl(0 0% ${60 + rnd() * 20}%)`;
        x.beginPath(); x.ellipse(bx, by, big ? 20 + rnd() * 8 : 9, big ? 13 : 6.5, a, 0, 7); x.fill();
        x.fillStyle = 'rgba(255,255,255,.35)'; x.beginPath(); x.ellipse(bx - 3, by - 3, big ? 8 : 3.5, 2.5, a, 0, 7); x.fill();
      }
      x.restore();
      tube(x); x.strokeStyle = 'rgba(255,255,255,.14)'; x.lineWidth = 3; x.stroke();
    });
    front = layer(x => {
      const hl = x.createLinearGradient(0, TOP + 14, 0, TOP + 54);                                    // reflection on the glass
      [[0, 'rgba(255,255,255,0)'], [.5, 'rgba(255,255,255,.09)'], [1, 'rgba(255,255,255,0)']].forEach(([o, c]) => hl.addColorStop(o, c));
      x.fillStyle = hl; x.fillRect(-50, TOP + 14, END + 60, 40);
      const v = x.createRadialGradient(VW / 2, VH / 2, VH * .35, VW / 2, VH / 2, VW * .62);             // lens vignette
      v.addColorStop(0, 'rgba(0,0,0,0)'); v.addColorStop(1, 'rgba(0,0,0,.55)'); x.fillStyle = v; x.fillRect(0, 0, VW, VH);
    });
    const n = document.createElement('canvas'); n.width = n.height = 128; const nx = n.getContext('2d'), id = nx.createImageData(128, 128);
    for (let i = 0; i < id.data.length; i += 4) { id.data[i] = id.data[i + 1] = id.data[i + 2] = Math.random() * 255; id.data[i + 3] = 255; }
    nx.putImageData(id, 0, 0); grain = g.createPattern(n, 'repeat');
  };

  // 16 ants, about the size of the real colony: a queen by the brood, nurses near it, foragers roaming the dry end
  const mk = (i, queen) => ({ queen, nurse: i < 6, s: queen ? 2.9 : 2.1, sp: queen ? 22 : 110 + Math.random() * 70, a: Math.random() * 7, turn: 0, step: 0,
    rest: Math.random() * 3, x: queen ? BX + 20 : i < 6 ? BX + (Math.random() - .5) * 300 : 60 + Math.random() * 700, y: queen ? BY - 40 : TOP + 90 + Math.random() * 500 });
  const ants = [mk(0, true), ...Array.from({ length: 15 }, (_, i) => mk(i, false))];
  const move = (m, dt) => {
    if (m.rest > 0) { m.rest -= dt; return; }
    if (Math.random() < dt * (m.queen ? .4 : .15)) { m.rest = m.queen ? 3 + Math.random() * 6 : .5 + Math.random() * 3; return; }
    m.turn += (Math.random() - .5) * 16 * dt; m.turn *= 1 - Math.min(1, 2.5 * dt);
    const [hx, hy, hr] = m.queen ? [BX + 20, BY - 40, 50] : m.nurse ? [BX, BY, 220] : [450, CY, 480];
    const out = m.x > COT - 60 || m.x < -90 || m.y < TOP + 60 || m.y > BOT - 60;
    if (out || Math.hypot(hx - m.x, hy - m.y) > hr) {
      const d = Math.atan2(hy - m.y, hx - m.x) - m.a;
      m.turn += Math.atan2(Math.sin(d), Math.cos(d)) * dt * (out ? 10 : 1.5);
    }
    m.turn = Math.max(-3, Math.min(3, m.turn)); m.a += m.turn * dt;
    m.x += Math.cos(m.a) * m.sp * dt; m.y += Math.sin(m.a) * m.sp * dt; m.step += m.sp * dt;
  };
  const LEGS = [[5, 15], [1.5, 3], [-2, -13]]; // [hip x, foot x]: front, middle, hind
  const draw = m => {
    g.save(); g.translate(m.x, m.y); g.rotate(m.a); g.scale(m.s, m.s);
    g.strokeStyle = g.fillStyle = '#090909'; g.lineWidth = 1.7; g.lineCap = g.lineJoin = 'round';
    const sw = Math.sin(m.step * .3) * 4; // tripod gait: front and hind legs on one side move with the middle leg on the other
    g.beginPath();
    LEGS.forEach(([h, f], i) => [-1, 1].forEach(side => {
      const fx = f + (i % 2 ? -side : side) * sw;
      g.moveTo(h, side * 2.5); g.lineTo((h + fx) / 2, side * 9.5); g.lineTo(fx, side * 15);
    }));
    [-1, 1].forEach(side => { g.moveTo(16, side * 1.5); g.lineTo(20, side * 7); g.lineTo(27, side * 6); }); // antennae
    g.stroke();
    const q = m.queen ? 1.3 : 1;
    [[-12 - (q - 1) * 10, 0, 9.5 * q, 7 * q], [-3, 0, 2.2, 2], [3.5, 0, 6.5, 3.4 * q], [13, 0, 4.8, 4.3]]
      .forEach(([x, y, rx, ry]) => { g.beginPath(); g.ellipse(x, y, rx, ry, 0, 0, 7); g.fill(); }); // gaster, waist, thorax, head
    g.fillStyle = 'rgba(255,255,255,.16)'; g.beginPath(); g.ellipse(-13 - (q - 1) * 10, -2.6 * q, 4 * q, 1.6, -.15, 0, 7); g.fill();
    g.restore();
  };

  // Sizes itself from the frame on every tick: the frame has no size until #ants is on screen, and it changes on resize.
  const paint = dt => {
    const dpr = Math.min(devicePixelRatio || 1, 2), w = Math.round(cv.clientWidth * dpr);
    if (!w) return;
    const fresh = !back || w !== cv.width; if (fresh) bake(w, Math.round(cv.clientHeight * dpr));
    if (still && !fresh) return;
    if (!still) ants.forEach(m => move(m, dt));
    g.setTransform(1, 0, 0, 1, 0, 0); g.drawImage(back, 0, 0);
    g.setTransform(k, 0, 0, k, 0, 0); ants.forEach(draw);
    g.setTransform(1, 0, 0, 1, 0, 0); g.drawImage(front, 0, 0);
    const ox = Math.random() * 128 | 0, oy = Math.random() * 128 | 0;                                 // sensor grain
    g.globalAlpha = .05; g.translate(ox, oy); g.fillStyle = grain; g.fillRect(-ox, -oy, cv.width, cv.height); g.globalAlpha = 1;
  };
  const loop = now => { raf = requestAnimationFrame(loop); if (now - last < 40) return; paint(Math.min((now - last) / 1000, .1)); last = now; };
  const play = () => { if (!raf) { last = performance.now() - 40; raf = requestAnimationFrame(loop); } };
  const pause = () => { cancelAnimationFrame(raf); raf = 0; };
  return { play, pause, focus: () => { cv.classList.remove('hunt'); void cv.offsetWidth; cv.classList.add('hunt'); } };
};
