// Android'de düşük gecikmeli kalem izi (android/.../InkPlugin.kt). Eklenti yoksa (web, Windows,
// eski APK, Android 9 ve öncesi) hiçbir şey yapmaz; görüntüleyici kendi tuvaline çizer.
import * as pencal from './pencal.js';
import { isNative } from './platform.js';

const KEY = 'offisea-ink-v1';
let plugin = null;
let attached = false;
let wanted = false;
let nextId = 0;
// Deneniyor: bazı tabletlerde çizginin bir kısmı görünmüyor, bu yüzden varsayılan kapalı
let on = false;
try { on = localStorage.getItem(KEY) === 'on'; } catch { /* depolama kapalı */ }

async function load() {
  if (!isNative()) return false;
  try {
    const { Capacitor, registerPlugin } = await import('@capacitor/core');
    if (!Capacitor.isPluginAvailable('OffiseaInk')) return false;
    const p = registerPlugin('OffiseaInk');
    if (!(await p.status()).supported) return false;
    // Eklenti nesnesi "then" özelliğine de karşılık verdiği için doğrudan döndürülmez, değişkende tutulur
    plugin = p;
    return true;
  } catch { return false; }
}
let loading = null;
/** Cihaz destekliyor mu (bir kez sorulur). */
export const ready = () => (loading ||= load());
export const isSupported = () => !!plugin;
export const isEnabled = () => on;

async function sync() {
  if (!(await ready())) return;
  const want = wanted && on;
  if (want === attached) return;
  attached = want;
  try { await plugin[want ? 'attach' : 'detach'](); } catch { attached = false; }
}

export function setEnabled(v) {
  on = !!v;
  try { localStorage.setItem(KEY, on ? 'on' : 'off'); } catch { /* yok say */ }
  sync();
}

/** Kalem aracı açıkken katman hazır tutulur. */
export function use(active) {
  wanted = !!active;
  sync();
}

/**
 * Parmak/kalem değdiği anda çağrılır. Çizgiyi yerel katman çizecekse kimliğini, yoksa 0 döndürür.
 * clip ve width CSS pikselidir.
 */
export function begin({ clip, color, width }) {
  if (!attached) return 0;
  const id = ++nextId;
  plugin.begin({
    id, color, width,
    left: clip.left, top: clip.top, right: clip.right, bottom: clip.bottom,
    viewWidth: window.innerWidth, viewHeight: window.innerHeight,
    grid: pencal.grid(),
  }).catch(() => {});
  return id;
}

export function end(id) {
  if (id && plugin) plugin.end({ id }).catch(() => {});
}
