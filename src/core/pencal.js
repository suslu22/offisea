// Kapasitif kalem kayması düzeltmesi.
// Bu kalemler dokunmatik ekrana parmak gibi görünür ve dokunduğu yerden biraz kaymış algılanabilir;
// kayma ekranın her yerinde aynı değildir. 3x3 noktada ölçülür, aradaki yerler ara değerle bulunur.
// Düzeltme ekran koordinatındadır (sayfa değil), yatay ve dikey tutuş ayrı saklanır.
import { h } from './ui.js';

const KEY = 'offisea-pencal-v1';
const G = [0.1, 0.5, 0.9];
const TARGETS = G.flatMap((v) => G.map((u) => [u, v])); // satır satır, soldan sağa

function load() {
  const out = { on: true, yatay: null, dikey: null };
  try {
    const d = JSON.parse(localStorage.getItem(KEY)) || {};
    out.on = d.on !== false;
    for (const m of ['yatay', 'dikey']) {
      if (Array.isArray(d[m]) && d[m].length === 9 && d[m].every((p) => p && Number.isFinite(p.x) && Number.isFinite(p.y))) out[m] = d[m];
    }
  } catch { /* depolama kapalı ya da bozuk veri */ }
  return out;
}
let data = load();
const save = () => { try { localStorage.setItem(KEY, JSON.stringify(data)); } catch { /* yok say */ } };
const mode = () => (window.innerWidth > window.innerHeight ? 'yatay' : 'dikey');

export const isCalibrated = () => !!data[mode()];
export const isEnabled = () => data.on;
export function setEnabled(on) { data.on = !!on; save(); }

/** Bu tutuş yönünde uygulanan 9 kayma değeri; düzeltme yoksa null. */
export const grid = () => (data.on ? data[mode()] : null);
/** İki yönün değerleri birden (yerel PDF ekranı döndürülebilir); düzeltme kapalıysa null. */
export const grids = () => (data.on ? { yatay: data.yatay, dikey: data.dikey } : null);

/** İşaretçi olayının düzeltilmiş ekran koordinatı. Fare hiçbir zaman düzeltilmez. */
export function correct(e) {
  const pts = data.on && e.pointerType !== 'mouse' ? data[mode()] : null;
  if (!pts) return { x: e.clientX, y: e.clientY };
  // Kenarlarda en fazla çeyrek hücre dışarı uzatılır
  const cell = (f) => {
    const i = f < 0.5 ? 0 : 1;
    return [i, Math.min(1.25, Math.max(-0.25, (f - G[i]) / 0.4))];
  };
  const [i, s] = cell(e.clientX / window.innerWidth);
  const [j, t] = cell(e.clientY / window.innerHeight);
  const mix = (k) => {
    const q = (c, r) => pts[r * 3 + c][k];
    return (q(i, j) * (1 - s) + q(i + 1, j) * s) * (1 - t) + (q(i, j + 1) * (1 - s) + q(i + 1, j + 1) * s) * t;
  };
  return { x: e.clientX + mix('x'), y: e.clientY + mix('y') };
}

let close = null;
/** Açık kalibrasyon ekranını kapatır (geri tuşu için). */
export function cancelCalibration() {
  if (!close) return false;
  close(false);
  return true;
}

/** Tam ekran 9 noktalı kalibrasyon. Kaydedilirse true döner. */
export function calibrate() {
  cancelCalibration();
  return new Promise((resolve) => {
    const startMode = mode();
    const hits = [];
    const msg = h('p', { class: 'pencal-msg', role: 'status' });
    const target = h('div', { class: 'pencal-target', 'aria-hidden': 'true' });
    const cancel = h('button', { class: 'tbtn tb-wide', type: 'button' }, h('span', { class: 'tbtn-text' }, 'Vazgeç'));
    const box = h('div', { class: 'pencal-box' }, msg, cancel);
    const root = h('div', { class: 'pencal', role: 'dialog', 'aria-modal': 'true', 'aria-label': 'Kalem kalibrasyonu' }, target, box);

    const show = (warn) => {
      const [u, v] = TARGETS[hits.length];
      target.style.left = u * 100 + '%';
      target.style.top = v * 100 + '%';
      // Açıklama kutusu hedefin üstünü örtmesin
      box.style.top = v < 0.4 || v > 0.6 ? '50%' : '28%';
      msg.textContent = warn || `Kalemi yazarken tuttuğunuz gibi tutup artının ortasına dokunun. ${hits.length + 1} / ${TARGETS.length}`;
    };
    const onResize = () => { if (mode() !== startMode) close(false); };
    close = (ok) => {
      close = null;
      window.removeEventListener('resize', onResize);
      root.remove();
      resolve(ok);
    };

    let pid = null;
    root.addEventListener('pointerdown', (e) => {
      if (e.target.closest('.pencal-box')) return;
      e.preventDefault();
      if (pid === null) pid = e.pointerId;
    });
    root.addEventListener('pointercancel', (e) => { if (e.pointerId === pid) pid = null; });
    root.addEventListener('pointerup', (e) => {
      if (e.pointerId !== pid) return;
      pid = null;
      const [u, v] = TARGETS[hits.length];
      const x = u * window.innerWidth - e.clientX;
      const y = v * window.innerHeight - e.clientY;
      if (Math.hypot(x, y) > 120) { show('Dokunuş artıdan çok uzakta kaldı. Aynı artıya tekrar dokunun.'); return; }
      hits.push({ x, y });
      if (hits.length < TARGETS.length) { show(); return; }
      data[startMode] = hits;
      data.on = true;
      save();
      close(true);
    });
    cancel.addEventListener('click', () => close(false));
    window.addEventListener('resize', onResize);
    document.body.append(root);
    show();
  });
}
