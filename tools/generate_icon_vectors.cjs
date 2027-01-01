#!/usr/bin/env node
// Dependency-free, deterministic conversion of selected Chunks library icons
// (docs/design/svg/icons/**, 64-unit grid, stroke/fill paths, rects, circles)
// into Android VectorDrawables. The SVGs stay the only editable artwork.
//   node tools/generate_icon_vectors.cjs          regenerate
//   node tools/generate_icon_vectors.cjs --check  fail if any output is stale
const fs = require("node:fs");
const path = require("node:path");
const crypto = require("node:crypto");

const root = path.resolve(__dirname, "..");
// drawable name -> library source (or {source, onDark}). onDark swaps the
// near-black outline for off-white so the icon reads on dark surfaces; fills
// are unchanged. mono keeps only the drawn lines (and near-black or unstroked
// solids) in one ink, so the theme can tint one glyph for any surface.
// Add entries here, then regenerate.
const mono = source => ({ source: "docs/design/svg/" + source, mono: true });
// solid turns a library icon into a bold one-ink silhouette, as on the iconography board: every
// filled shape becomes a solid body, and lines or light shapes drawn inside a body are cut out of it.
// Options: line (weight of free lines), body (outline weight around bodies), cut (weight of cut-outs),
// bodies (indexes of unfilled subpaths that are bodies), heads (fill open three-point arrowheads),
// outline (bodies left unfilled behind a solid one), drop (subpath indexes to leave out), shift (move a cut down), crop [x, y, size] (optical size within the 64 grid).
const solid = (source, options = {}) => ({ source: "docs/design/svg/" + source, solid: options });
const ICONS = {
  // Friendly character art for Welcome and genuinely empty lists only.
  chunks_art_folder: { source: "docs/design/svg/characters/blue-folder/dimensional.svg", size: 200 },
  chunks_art_download: { source: "docs/design/svg/characters/green-download/dimensional.svg", size: 200 },
  chunks_art_storage: { source: "docs/design/svg/characters/purple-storage/dimensional.svg", size: 200 },
  chunks_glyph_remove: solid("icons/transfers/remove-transfer.svg", { line: 6 }),
  chunks_glyph_archive: solid("icons/files/archive-zip.svg"),
  chunks_glyph_transfers: solid("icons/navigation/transfers.svg", { line: 8, heads: true, crop: [3, 3, 58] }),
  chunks_glyph_add: solid("icons/system/add.svg", { line: 10, crop: [3, 3, 58] }),
  chunks_glyph_connections: solid("icons/connectivity/server.svg", { body: 1, cut: 7, crop: [4, 4, 56] }),
  chunks_glyph_settings: solid("icons/navigation/settings.svg"),
  chunks_glyph_filter: solid("new-variants/missing-glyph-icons/filter-funnel.svg"),
  chunks_glyph_bulk_select: solid("new-variants/missing-glyph-icons/bulk-select.svg", { cut: 4.5 }),
  chunks_glyph_search: solid("icons/system/search.svg", { line: 7.5 }),
  chunks_glyph_feed: solid("icons/navigation/feed.svg", { line: 8 }),
  chunks_glyph_rate_down: solid("icons/transfers/rate-down.svg", { line: 9, heads: true, drop: [2], crop: [6, 2, 53] }),
  chunks_glyph_rate_up: solid("icons/transfers/rate-up.svg", { line: 9, heads: true, drop: [2], crop: [6, 2, 53] }),
  chunks_glyph_peers: solid("icons/connectivity/peers.svg", { body: 1, bodies: [3], crop: [3, 4, 57] }),
  chunks_glyph_storage: solid("icons/storage/database.svg", { bodies: [1], body: 1, cut: 4, shift: { 2: 5, 3: 4 } }),
  chunks_glyph_speed: solid("icons/transfers/speed-lightning.svg"),
  chunks_glyph_image: solid("icons/files/image.svg"),
  chunks_glyph_video: solid("icons/files/video.svg"),
  chunks_glyph_broadcast: solid("icons/connectivity/broadcast.svg", { line: 8 }),
  chunks_glyph_privacy: solid("new-variants/missing-glyph-icons/shield-with-check.svg", { cut: 7 }),
  chunks_glyph_info: solid("icons/system/info.svg", { cut: 7 }),
  chunks_glyph_chevron: solid("icons/system/chevron-right.svg", { line: 8, autoMirrored: true }),
  chunks_glyph_refresh: solid("icons/transfers/refresh.svg", { line: 7 }),
  chunks_glyph_save: solid("new-variants/missing-glyph-icons/save-snapshot.svg", { outline: [0], line: 5.5 }),
  chunks_glyph_restore: solid("new-variants/missing-glyph-icons/restore-snapshot.svg", { outline: [0], line: 5.5 }),
  chunks_glyph_preview: solid("new-variants/missing-glyph-icons/preview-snapshot.svg"),
  chunks_glyph_collection: solid("new-variants/missing-glyph-icons/library-collection-stack.svg", { outline: [0, 1] }),
  chunks_glyph_paste: solid("icons/transfers/clipboard-paste.svg"),
  chunks_glyph_browse_file: solid("icons/transfers/browse-file.svg"),
  chunks_glyph_document: solid("icons/files/document-text.svg"),
  chunks_glyph_rename: solid("icons/files/rename.svg"),
  chunks_glyph_auto_name: solid("icons/files/auto-name.svg", { body: 3 }),
  chunks_glyph_folder: solid("icons/files/folder.svg"),
  chunks_glyph_scan: mono("icons/storage/scan.svg"),
  chunks_glyph_automation: solid("icons/transfers/sync.svg", { line: 8 }),
  chunks_glyph_play: solid("icons/transfers/play.svg", { crop: [8, 8, 48] }),
  chunks_glyph_stop: solid("icons/transfers/stop.svg", { crop: [8, 8, 48] }),
  chunks_glyph_move: solid("icons/transfers/move.svg", { line: 8, heads: true }),
  chunks_glyph_copy: solid("icons/transfers/copy.svg", { outline: [0] }),
  chunks_glyph_add_torrent: solid("icons/transfers/add-torrent.svg", { cut: 7 }),
  chunks_glyph_magnet: solid("icons/transfers/magnet-link.svg", { line: 7 }),
  chunks_glyph_share: solid("icons/system/share.svg", { line: 6 }),
  chunks_glyph_pin: solid("icons/system/pin.svg", { line: 6 }),
  chunks_glyph_unpin: solid("icons/system/unpin.svg", { line: 6, body: 2 }),
  chunks_glyph_queue: solid("icons/transfers/queue.svg", { line: 7 }),
  chunks_glyph_phone: solid("icons/connectivity/phone.svg"),
  chunks_glyph_file: solid("icons/files/document.svg"),
  chunks_ic_completed: "docs/design/svg/icons/status/completed.svg",
  chunks_ic_folder_yellow: "docs/design/svg/icons/files/folder-yellow.svg",
  chunks_ic_file_video: "docs/design/svg/icons/files/video.svg",
  chunks_ic_file_audio: "docs/design/svg/icons/files/audio.svg",
  chunks_ic_file_image: "docs/design/svg/icons/files/image.svg",
  chunks_ic_archive: "docs/design/svg/icons/files/archive-zip.svg",
  chunks_ic_document: "docs/design/svg/icons/files/document.svg",
  chunks_ic_warning: "docs/design/svg/icons/status/warning.svg",
  chunks_ic_error: "docs/design/svg/icons/status/error.svg",
  chunks_ic_file_video_on_dark: { source: "docs/design/svg/icons/files/video.svg", onDark: true },
  chunks_ic_file_audio_on_dark: { source: "docs/design/svg/icons/files/audio.svg", onDark: true },
  chunks_ic_file_image_on_dark: { source: "docs/design/svg/icons/files/image.svg", onDark: true },
  chunks_ic_file_document_on_dark: { source: "docs/design/svg/icons/files/document.svg", onDark: true },
  chunks_ic_file_archive_on_dark: { source: "docs/design/svg/icons/files/archive-zip.svg", onDark: true },
};

const attrs = s => Object.fromEntries([...s.matchAll(/([:\w-]+)="([^"]*)"/g)].map(m => [m[1], m[2]]));
const num = n => Number(Number(n).toFixed(3)).toString();
const color = c => {
  if (!c || c === "none") return null;
  if (!/^#[0-9a-fA-F]{6}$/.test(c)) throw new Error("Unsupported colour " + c);
  return "#FF" + c.slice(1).toUpperCase();
};
const rectPath = a => {
  const x = +a.x || 0, y = +a.y || 0, w = +a.width, h = +a.height;
  const r = Math.min(+(a.rx || a.ry || 0), w / 2, h / 2);
  if (!r) return `M${num(x)} ${num(y)} H${num(x + w)} V${num(y + h)} H${num(x)} Z`;
  return `M${num(x + r)} ${num(y)} H${num(x + w - r)} A${num(r)} ${num(r)} 0 0 1 ${num(x + w)} ${num(y + r)} ` +
    `V${num(y + h - r)} A${num(r)} ${num(r)} 0 0 1 ${num(x + w - r)} ${num(y + h)} H${num(x + r)} ` +
    `A${num(r)} ${num(r)} 0 0 1 ${num(x)} ${num(y + h - r)} V${num(y + r)} A${num(r)} ${num(r)} 0 0 1 ${num(x + r)} ${num(y)} Z`;
};
const ellipsePath = (cx, cy, rx, ry) =>
  `M${num(cx - rx)} ${num(cy)} A${num(rx)} ${num(ry)} 0 1 1 ${num(cx + rx)} ${num(cy)} ` +
  `A${num(rx)} ${num(ry)} 0 1 1 ${num(cx - rx)} ${num(cy)} Z`;
const circlePath = a => ellipsePath(+a.cx, +a.cy, +a.r, +a.r);

const NEAR_BLACK = "#FF0B0F17", OFF_WHITE = "#FFF8FAFC";
function build(svg, source, onDark, single, size) {
  const view = (svg.match(/viewBox="([^"]+)"/) || [])[1];
  if (view !== `0 0 ${size} ${size}`) throw new Error(`${source}: expected viewBox 0 0 ${size} ${size}`);
  if (/<(linearGradient|radialGradient|filter|use|text|image|mask|clipPath)\b/.test(svg))
    throw new Error(source + ": unsupported element");
  const group = attrs((svg.match(/<g\b([^>]*)>/) || ["", ""])[1]);
  const groupAt = svg.indexOf("<g");
  const shapes = [...svg.matchAll(/<(path|rect|circle|ellipse)\b([^>]*?)\/?>/g)];
  if (!shapes.length) throw new Error(source + ": no shapes");
  const out = shapes.map(({ 1: tag, 2: raw, index }) => {
    const a = { ...(index > groupAt ? group : {}), ...attrs(raw) };
    const d = tag === "path" ? a.d.replace(/\s+/g, " ").trim() : tag === "rect" ? rectPath(a)
      : tag === "ellipse" ? ellipsePath(+a.cx, +a.cy, +a.rx, +a.ry) : circlePath(a);
    let fill = color(a.fill);
    let stroke = color(a.stroke);
    if (single) {
      if (fill && stroke && fill !== NEAR_BLACK) fill = null;
      if (fill) fill = NEAR_BLACK;
      if (stroke) stroke = NEAR_BLACK;
      if (!fill && !stroke) return null;
    }
    if (onDark && stroke === NEAR_BLACK) stroke = OFF_WHITE;
    let p = `  <path android:pathData="${d}"`;
    const alpha = k => { const v = a[k] ?? a.opacity; return v === undefined ? "" : ` android:${k === "fill-opacity" ? "fillAlpha" : "strokeAlpha"}="${num(v)}"`; };
    if (fill) p += ` android:fillColor="${fill}"${alpha("fill-opacity")}`;
    if (stroke) {
      p += ` android:strokeColor="${stroke}" android:strokeWidth="${num(a["stroke-width"] || 1)}"${alpha("stroke-opacity")}`;
      if (a["stroke-linecap"]) p += ` android:strokeLineCap="${a["stroke-linecap"]}"`;
      if (a["stroke-linejoin"]) p += ` android:strokeLineJoin="${a["stroke-linejoin"]}"`;
    }
    return p + "/>";
  }).filter(Boolean);
  const hash = crypto.createHash("sha256").update(svg).digest("hex").slice(0, 16);
  return `<?xml version="1.0" encoding="utf-8"?>\n` +
    `<!-- GENERATED from ${source}${onDark ? " (on-dark outline)" : single ? " (single ink)" : ""} by tools/generate_icon_vectors.cjs (sha256 ${hash}); edit the SVG, then regenerate. -->\n` +
    `<vector xmlns:android="http://schemas.android.com/apk/res/android"\n` +
    `    android:width="24dp" android:height="24dp" android:viewportWidth="${size}" android:viewportHeight="${size}">\n` +
    out.join("\n") + `\n</vector>\n`;
}

// --- solid silhouettes -------------------------------------------------------------------------
const pointsOf = d => {
  const subs = []; let cur = null, x = 0, y = 0, cmd = "";
  const t = d.match(/[A-Za-z]|-?\d*\.?\d+/g); let i = 0;
  const n = () => Number(t[i++]);
  const add = (a, b) => { x = a; y = b; cur.points.push([x, y]); };
  while (i < t.length) {
    if (/[A-Za-z]/.test(t[i])) cmd = t[i++];
    if (cmd === "M") { cur = { points: [], closed: false, d: "" }; subs.push(cur); add(n(), n()); cmd = "L"; }
    else if (cmd === "L") add(n(), n());
    else if (cmd === "H") add(n(), y);
    else if (cmd === "V") add(x, n());
    else if (cmd === "Q" || cmd === "C") {
      const p = [[x, y]]; for (let k = 0; k < (cmd === "Q" ? 2 : 3); k++) p.push([n(), n()]);
      for (let k = 1; k <= 12; k++) {
        let q = p; const u = k / 12;
        while (q.length > 1) q = q.slice(1).map((b, j) => [q[j][0] + (b[0] - q[j][0]) * u, q[j][1] + (b[1] - q[j][1]) * u]);
        add(...q[0]);
      }
    } else if (cmd === "A") {
      const r = n(), f = r / n(); n(); const large = n(), sweep = n(), ex = n(), ey = n() * f; y *= f; // f squares an ellipse
      const dx = (x - ex) / 2, dy = (y - ey) / 2, h = Math.hypot(dx, dy), rr = Math.max(r, h);
      const k = (large === sweep ? -1 : 1) * Math.sqrt(Math.max(0, rr * rr - h * h)) / h;
      const cx = k * dy + (x + ex) / 2, cy = -k * dx + (y + ey) / 2;
      let a = Math.atan2(y - cy, x - cx), b = Math.atan2(ey - cy, ex - cx) - a;
      if (sweep && b < 0) b += 2 * Math.PI; if (!sweep && b > 0) b -= 2 * Math.PI;
      for (let s = 1; s <= 16; s++) add(cx + rr * Math.cos(a + b * s / 16), (cy + rr * Math.sin(a + b * s / 16)) / f);
    } else if (/z/i.test(cmd)) { cur.closed = true; cmd = "L"; }
    else throw new Error("Unsupported path command " + cmd);
  }
  return subs;
};
const poly = (points, close = true) => "M" + points.map(p => p.map(num).join(" ")).join(" L") + (close ? " Z" : "");
// One outline around an open polyline: mitred sides, round ends.
const strokeOutline = (points, width) => {
  const p = points.filter((q, i) => !i || Math.hypot(q[0] - points[i - 1][0], q[1] - points[i - 1][1]) > .01);
  const r = width / 2, dir = p.slice(1).map((b, i) => Math.atan2(b[1] - p[i][1], b[0] - p[i][0]));
  const side = s => p.map(([x, y], i) => {
    const a = dir[Math.max(0, i - 1)], b = dir[Math.min(dir.length - 1, i)], m = (Math.sin(b - a) === 0 && Math.cos(b - a) > 0) ? a
      : Math.atan2(Math.sin(a) + Math.sin(b), Math.cos(a) + Math.cos(b)), l = s * r / Math.max(.4, Math.cos(m - a));
    return [x - Math.sin(m) * l, y + Math.cos(m) * l];
  });
  const cap = (at, from) => [1, 2, 3, 4, 5].map(k => [at[0] + r * Math.cos(from - k * Math.PI / 6), at[1] + r * Math.sin(from - k * Math.PI / 6)]);
  return poly([...side(1), ...cap(p[p.length - 1], dir[dir.length - 1] + Math.PI / 2), ...side(-1).reverse(), ...cap(p[0], dir[0] - Math.PI / 2)]);
};
const box = p => [0, 1].flatMap(k => [Math.min(...p.map(q => q[k])), Math.max(...p.map(q => q[k]))]);
const inside = (a, b) => a[0] >= b[0] && a[1] <= b[1] && a[2] >= b[2] && a[3] <= b[3];
function buildSolid(svg, source, o) {
  if (!/viewBox="0 0 64 64"/.test(svg)) throw new Error(source + ": expected a 64 grid");
  const group = attrs((svg.match(/<g\b([^>]*)>/) || ["", ""])[1]);
  const shapes = [...svg.matchAll(/<(path|rect|circle|ellipse)\b([^>]*?)\/?>/g)].flatMap(([, tag, raw]) => {
    const a = { ...group, ...attrs(raw) };
    const d = tag === "path" ? a.d.replace(/\s+/g, " ").trim() : tag === "rect" ? rectPath(a)
      : tag === "ellipse" ? ellipsePath(+a.cx, +a.cy, +a.rx, +a.ry) : circlePath(a);
    return pointsOf(d).map(s => ({ ...s, filled: !!color(a.fill), stroked: !!color(a.stroke), width: +a["stroke-width"] || 0 }));
  });
  const bodies = [], out = [], crop = o.crop || [0, 0, 64];
  const line = (d, w, fill) => `  <path android:pathData="${d}"${fill ? ' android:fillColor="#FF0B0F17"' : ""} android:strokeColor="#FF0B0F17" ` +
    `android:strokeWidth="${num(w)}" android:strokeLineCap="round" android:strokeLineJoin="round"/>`;
  shapes.forEach((s, i) => {
    if ((o.drop || []).includes(i)) return;
    if (o.shift && o.shift[i]) s.points = s.points.map(([x, y]) => [x, y + o.shift[i]]);
    const b = box(s.points), home = bodies.find(body => inside(b, body.box));
    if ((o.outline || []).includes(i)) out.push(line(poly(s.points), o.line || s.width));
    else if (home) {
      home.cuts.push(s.filled ? poly(s.points) : strokeOutline(s.closed ? [...s.points, s.points[0]] : s.points, o.cut || Math.max(s.width, 5)));
      if (s.filled && !s.stroked && o.cut) home.cuts[home.cuts.length - 1] = circlePath({ cx: (b[0] + b[1]) / 2, cy: (b[2] + b[3]) / 2, r: o.cut / 2 });
    } else if (s.filled || (o.bodies || []).includes(i)) bodies.push({ points: s.points, box: b, cuts: [], width: s.stroked ? o.body || s.width : 0 });
    else out.push(line(poly(s.points, s.closed), o.line || s.width, o.heads && s.points.length === 3));
  });
  bodies.forEach(b => {
    out.push(`  <path android:pathData="${[poly(b.points), ...b.cuts].join(" ")}" android:fillColor="#FF0B0F17" android:fillType="evenOdd"/>`);
    if (b.width) out.push(line(poly(b.points), b.width));
  });
  const hash = crypto.createHash("sha256").update(svg).digest("hex").slice(0, 16);
  return `<?xml version="1.0" encoding="utf-8"?>\n` +
    `<!-- GENERATED from ${source} (solid) by tools/generate_icon_vectors.cjs (sha256 ${hash}); edit the SVG, then regenerate. -->\n` +
    `<vector xmlns:android="http://schemas.android.com/apk/res/android"\n` +
    `    android:width="24dp" android:height="24dp" android:viewportWidth="${crop[2]}" android:viewportHeight="${crop[2]}"` +
    (o.autoMirrored ? ' android:autoMirrored="true"' : "") + `>\n` +
    `<group android:translateX="${-crop[0]}" android:translateY="${-crop[1]}">\n` + out.join("\n") + `\n</group>\n</vector>\n`;
}

const check = process.argv.includes("--check");
let stale = 0;
for (const [name, entry] of Object.entries(ICONS)) {
  const { source, onDark = false, mono: single = false, size = 64 } = typeof entry === "string" ? { source: entry } : entry;
  const svg = fs.readFileSync(path.join(root, source), "utf8");
  const xml = entry.solid ? buildSolid(svg, source, entry.solid) : build(svg, source, onDark, single, size);
  const target = path.join(root, "app/src/main/res/drawable", name + ".xml");
  const current = fs.existsSync(target) ? fs.readFileSync(target, "utf8") : null;
  if (current === xml) continue;
  if (check) { console.error("stale: " + target); stale++; } else fs.writeFileSync(target, xml);
}
if (check && stale) { console.error("Run node tools/generate_icon_vectors.cjs"); process.exit(1); }
console.log(check ? "icon vectors up to date" : "icon vectors generated");
