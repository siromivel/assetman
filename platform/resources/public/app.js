// Progressive enhancement for the assetman UI. Every page works without this file.
"use strict";

// ── new-backtest form: show the selected strategy's params; limit intervals to the source ──
function initForms() {
  const strategy = document.getElementById("f-strategy");
  if (strategy) {
    const sync = () => {
      document.querySelectorAll("fieldset.params").forEach((fs) => {
        const on = fs.dataset.strategy === strategy.value;
        fs.hidden = !on;
        fs.disabled = !on; // don't submit other strategies' fields
      });
    };
    strategy.addEventListener("change", sync);
    sync();
  }
  [["f-source", "f-interval"], ["i-source", "i-interval"]].forEach(([s, i]) => {
    const src = document.getElementById(s), iv = document.getElementById(i);
    if (!src || !iv) return;
    const sync = () => {
      const opt = src.selectedOptions[0];
      const allowed = new Set((opt && opt.dataset.intervals || "").split(" ").filter(Boolean));
      if (!allowed.size) return;
      for (const o of iv.options) o.disabled = !allowed.has(o.value);
      if (iv.selectedOptions[0] && iv.selectedOptions[0].disabled) {
        iv.value = allowed.has("1d") ? "1d" : [...allowed][0];
      }
    };
    src.addEventListener("change", sync);
    sync();
  });
}

// ── equity chart (strategy vs buy & hold), SVG with crosshair tooltip ──
const SVG = "http://www.w3.org/2000/svg";
function el(name, attrs, parent) {
  const e = document.createElementNS(SVG, name);
  for (const k in attrs) e.setAttribute(k, attrs[k]);
  if (parent) parent.appendChild(e);
  return e;
}
const money = new Intl.NumberFormat(undefined, { maximumFractionDigits: 0 });
const fmtMoney = (v) => (v == null ? "–" : money.format(v));
function fmtDate(iso, withTime) {
  const s = iso.replace(/(\.\d+)?(Z|[+-]\d\d:\d\d)?$/, "");
  const [d, t] = s.split("T");
  return withTime && t && !t.startsWith("00:00") ? `${d} ${t.slice(0, 5)}` : d;
}
function niceTicks(min, max, count) {
  const span = max - min || Math.abs(max) || 1;
  const raw = span / count;
  const mag = Math.pow(10, Math.floor(Math.log10(raw)));
  const step = [1, 2, 2.5, 5, 10].map((m) => m * mag).find((s) => s >= raw * 0.75);
  const ticks = [];
  for (let v = Math.ceil(min / step) * step; v <= max + step * 1e-9; v += step) ticks.push(v);
  return ticks;
}

function renderEquity(root, data) {
  const ts = data.index.map((s) => Date.parse(/[Z+]|-\d\d:\d\d$/.test(s) ? s : s + "Z"));
  const series = [
    { key: "Strategy", cls: "s1", color: "var(--series-1)", values: data.values },
    { key: "Buy & hold", cls: "s2", color: "var(--series-2)", values: data.benchmark || [] },
  ].filter((s) => s.values.length === ts.length);
  const intraday = ts.length > 1 && (ts[ts.length - 1] - ts[0]) / ts.length < 86400000 * 0.9;

  // legend (always present for 2 series) + table view
  const legend = document.createElement("div");
  legend.className = "legend";
  for (const s of series) {
    const item = document.createElement("span");
    const key = document.createElement("span");
    key.className = "key";
    key.style.background = s.color;
    item.append(key, document.createTextNode(s.key));
    legend.appendChild(item);
  }
  root.parentNode.insertBefore(legend, root);
  root.parentNode.insertBefore(tableView(ts, series, intraday), root.nextSibling);

  const tip = document.createElement("div");
  tip.className = "tooltip";
  tip.hidden = true;
  root.appendChild(tip);

  function draw() {
    root.querySelector("svg")?.remove();
    const W = root.clientWidth, H = root.clientHeight;
    const m = { top: 8, right: 84, bottom: 26, left: 64 };
    const iw = W - m.left - m.right, ih = H - m.top - m.bottom;
    if (iw < 50) return;
    let lo = Infinity, hi = -Infinity;
    for (const s of series) for (const v of s.values) if (v != null) { lo = Math.min(lo, v); hi = Math.max(hi, v); }
    const yt = niceTicks(lo, hi, 5);
    lo = Math.min(lo, yt[0]); hi = Math.max(hi, yt[yt.length - 1]);
    const t0 = ts[0], t1 = ts[ts.length - 1];
    const x = (t) => m.left + ((t - t0) / (t1 - t0 || 1)) * iw;
    const y = (v) => m.top + ih - ((v - lo) / (hi - lo || 1)) * ih;

    const svg = el("svg", { viewBox: `0 0 ${W} ${H}`, role: "img",
                            "aria-label": "Equity curve: strategy vs buy and hold" });
    const axis = el("g", { class: "axis" }, svg);
    for (const v of yt) {
      el("line", { class: "gridline", x1: m.left, x2: m.left + iw, y1: y(v), y2: y(v) }, axis);
      el("text", { x: m.left - 8, y: y(v) + 4, "text-anchor": "end" }, axis).textContent = fmtMoney(v);
    }
    const nx = Math.max(2, Math.floor(iw / 110));
    for (let i = 0; i <= nx; i++) {
      const t = t0 + ((t1 - t0) * i) / nx;
      const label = new Date(t).toISOString().slice(0, (t1 - t0) < 86400000 * 120 ? 10 : 7);
      el("text", { x: x(t), y: H - 6, "text-anchor": i === 0 ? "start" : i === nx ? "end" : "middle" }, axis)
        .textContent = label;
    }
    // benchmark first so the strategy line sits on top
    for (const s of [...series].reverse()) {
      let d = "";
      s.values.forEach((v, i) => { if (v != null) d += (d && s.values[i - 1] != null ? "L" : "M") + x(ts[i]).toFixed(1) + "," + y(v).toFixed(1); });
      el("path", { class: `line ${s.cls}`, d }, svg);
    }
    // direct labels at the right end, nudged apart
    const ends = series.map((s) => ({ s, v: s.values[s.values.length - 1] })).filter((e) => e.v != null);
    ends.forEach((e) => (e.y = y(e.v)));
    if (ends.length === 2 && Math.abs(ends[0].y - ends[1].y) < 14) {
      const mid = (ends[0].y + ends[1].y) / 2, up = ends[0].y <= ends[1].y ? 0 : 1;
      ends[up].y = mid - 7; ends[1 - up].y = mid + 7;
    }
    for (const e of ends) {
      el("text", { class: "direct", x: m.left + iw + 6, y: e.y + 4 }, svg).textContent = e.s.key;
    }

    const cross = el("line", { class: "crosshair", y1: m.top, y2: m.top + ih, visibility: "hidden" }, svg);
    const dots = series.map((s) => el("circle", { class: "dot", r: 4, fill: s.color, visibility: "hidden" }, svg));
    const hit = el("rect", { x: m.left, y: m.top, width: iw, height: ih, fill: "transparent" }, svg);
    const hide = () => { tip.hidden = true; cross.setAttribute("visibility", "hidden"); dots.forEach((d) => d.setAttribute("visibility", "hidden")); };
    hit.addEventListener("pointerleave", hide);
    hit.addEventListener("pointermove", (ev) => {
      const r = svg.getBoundingClientRect();
      const px = ((ev.clientX - r.left) / r.width) * W;
      const t = t0 + ((px - m.left) / iw) * (t1 - t0);
      let lo2 = 0, hi2 = ts.length - 1;
      while (hi2 - lo2 > 1) { const mid = (lo2 + hi2) >> 1; if (ts[mid] < t) lo2 = mid; else hi2 = mid; }
      const i = Math.abs(ts[lo2] - t) <= Math.abs(ts[hi2] - t) ? lo2 : hi2;
      const cx = x(ts[i]);
      cross.setAttribute("x1", cx); cross.setAttribute("x2", cx); cross.setAttribute("visibility", "visible");
      series.forEach((s, k) => {
        const v = s.values[i];
        dots[k].setAttribute("visibility", v == null ? "hidden" : "visible");
        if (v != null) { dots[k].setAttribute("cx", cx); dots[k].setAttribute("cy", y(v)); }
      });
      tip.replaceChildren();
      const date = document.createElement("div");
      date.className = "t-date";
      date.textContent = fmtDate(data.index[i], intraday);
      tip.appendChild(date);
      for (const s of series) {
        const row = document.createElement("div");
        row.className = "t-row";
        const key = document.createElement("span");
        key.className = "key"; key.style.background = s.color;
        const val = document.createElement("b");
        val.textContent = fmtMoney(s.values[i]);
        row.append(key, document.createTextNode(s.key), val);
        tip.appendChild(row);
      }
      tip.hidden = false;
      const left = (cx / W) * root.clientWidth;
      tip.style.left = (left + 12 + tip.offsetWidth > root.clientWidth ? left - 12 - tip.offsetWidth : left + 12) + "px";
      tip.style.top = "8px";
    });
    root.insertBefore(svg, tip);
  }
  draw();
  new ResizeObserver(() => draw()).observe(root);
}

function tableView(ts, series, intraday) {
  const det = document.createElement("details");
  det.className = "data-table";
  const sum = document.createElement("summary");
  sum.textContent = "Show as table";
  det.appendChild(sum);
  det.addEventListener("toggle", () => {
    if (!det.open || det.querySelector("table")) return;
    const wrap = document.createElement("div");
    wrap.className = "table-wrap";
    const table = document.createElement("table");
    const head = table.createTHead().insertRow();
    for (const h of ["Date", ...series.map((s) => s.key)]) {
      const th = document.createElement("th");
      th.textContent = h;
      if (h !== "Date") th.className = "num";
      head.appendChild(th);
    }
    const body = table.createTBody();
    const step = Math.max(1, Math.ceil(ts.length / 500));
    for (let i = 0; i < ts.length; i += step) {
      const tr = body.insertRow();
      tr.insertCell().textContent = new Date(ts[i]).toISOString().slice(0, intraday ? 16 : 10).replace("T", " ");
      for (const s of series) {
        const td = tr.insertCell();
        td.className = "num";
        td.textContent = fmtMoney(s.values[i]);
      }
    }
    wrap.appendChild(table);
    det.appendChild(wrap);
  });
  return det;
}

// ── confirm before recorded/destructive actions (holdout evaluation, removing the lockbox) ──
function initConfirms() {
  document.querySelectorAll("form[data-confirm]").forEach((f) => {
    f.addEventListener("submit", (ev) => {
      if (!window.confirm(f.dataset.confirm)) ev.preventDefault();
    });
  });
}

// ── heatmap cells: hover/focus tooltip with the cell's params and metrics ──
function initCellTips() {
  const cells = document.querySelectorAll("[data-tip]");
  if (!cells.length) return;
  const tip = document.createElement("div");
  tip.className = "tooltip cell-tip";
  tip.hidden = true;
  document.body.appendChild(tip);
  const show = (a) => {
    tip.textContent = a.dataset.tip;
    tip.hidden = false;
    const r = a.getBoundingClientRect();
    const w = tip.offsetWidth, h = tip.offsetHeight;
    let x = r.left + r.width / 2 - w / 2;
    x = Math.max(8, Math.min(x, window.innerWidth - w - 8));
    const y = r.top - h - 6 < 8 ? r.bottom + 6 : r.top - h - 6;
    tip.style.left = x + "px";
    tip.style.top = y + "px";
  };
  const hide = () => { tip.hidden = true; };
  cells.forEach((a) => {
    a.removeAttribute("title");
    a.addEventListener("pointerenter", () => show(a));
    a.addEventListener("pointerleave", hide);
    a.addEventListener("focus", () => show(a));
    a.addEventListener("blur", hide);
  });
  window.addEventListener("scroll", hide, { passive: true });
}

document.addEventListener("DOMContentLoaded", () => {
  initForms();
  initConfirms();
  initCellTips();
  const root = document.getElementById("equity-chart");
  const data = document.getElementById("equity-data");
  if (root && data) {
    root.querySelector("noscript")?.remove();
    renderEquity(root, JSON.parse(data.textContent));
  }
});
