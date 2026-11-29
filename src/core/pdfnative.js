// Android'de yerel PDF ve kalem ekranı (android/.../PdfPlugin.kt). Eklenti yoksa (web, Windows,
// eski APK) hiçbir şey yapmaz; görüntüleyici kendi kalemini kullanır. Belge web tarafında kalır.
import { isNative } from './platform.js';
import * as pencal from './pencal.js';

const CHUNK = 768 * 1024; // büyük dosya tek parça metne çevrilmez (bellek)
let plugin = null;
let loading = null;

async function load() {
  if (!isNative()) return false;
  try {
    const { Capacitor, registerPlugin } = await import('@capacitor/core');
    if (!Capacitor.isPluginAvailable('OffiseaPdf')) return false;
    // Eklenti nesnesi "then" özelliğine de karşılık verdiği için doğrudan döndürülmez
    plugin = registerPlugin('OffiseaPdf');
    return true;
  } catch { return false; }
}
export const ready = () => (loading ||= load());

export function toBase64(u8) {
  let s = '';
  for (let i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000));
  return btoa(s);
}

/**
 * PDF'in geçici kopyasını önbelleğe yazıp yerel ekranı açar. Açılamazsa hata fırlatır.
 * onChange({ added, removed, restored }), onClosed({ page }). Döner: { page, pageWidth, pageHeight, pageCount }.
 */
export async function open({ bytes, page, items, overlays, onChange, onClosed }) {
  const { Filesystem, Directory } = await import('@capacitor/filesystem');
  const path = `kalem-${Date.now().toString(36)}.pdf`;
  const directory = Directory.Cache;
  const all = bytes instanceof ArrayBuffer ? new Uint8Array(bytes) : bytes;
  const listeners = [];
  const unlisten = () => { for (const l of listeners.splice(0)) l.remove(); };
  try {
    await Filesystem.writeFile({ path, directory, data: toBase64(all.subarray(0, CHUNK)) });
    for (let i = CHUNK; i < all.length; i += CHUNK) {
      await Filesystem.appendFile({ path, directory, data: toBase64(all.subarray(i, i + CHUNK)) });
    }
    listeners.push(await plugin.addListener('change', onChange));
    listeners.push(await plugin.addListener('closed', (e) => { unlisten(); onClosed(e); }));
    return await plugin.open({ name: path, page, items, overlays, grids: pencal.grids(), viewWidth: window.innerWidth });
  } catch (err) {
    unlisten();
    await Filesystem.deleteFile({ path, directory }).catch(() => {});
    throw err;
  }
}

export function close() {
  if (plugin) plugin.close().catch(() => {});
}
