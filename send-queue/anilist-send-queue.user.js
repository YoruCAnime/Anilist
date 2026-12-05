// ==UserScript==
// @name         AniList Send Queue
// @namespace    exos.anilist.sendqueue
// @author       YoruC
// @version      1.0.2
// @description  When AniList says "slow down" (Too Many Requests), your reply / status / message / forum comment is not lost: it waits in a small queue, you see it with a countdown, and it is posted by itself the moment AniList allows it.
// @homepageURL  https://github.com/YoruCAnime/Anilist/tree/main/send-queue
// @updateURL    https://raw.githubusercontent.com/YoruCAnime/Anilist/refs/heads/main/send-queue/anilist-send-queue.user.js
// @downloadURL  https://raw.githubusercontent.com/YoruCAnime/Anilist/refs/heads/main/send-queue/anilist-send-queue.user.js
// @match        https://anilist.co/*
// @grant        none
// @inject-into  page
// @run-at       document-start
// ==/UserScript==

// How it works: AniList's own page (and the other AniList plugins) post with fetch('/graphql'). This script sits in
// front of that. A post that AniList refuses with 429 "Too Many Requests" is kept, and sent again when the wait
// AniList asked for is over. The page gets AniList's real answer in the end, so the reply appears like normal.
// Nothing is sent anywhere but anilist.co.

(function () {
  'use strict';
  if (window.__asqLoaded) return;
  window.__asqLoaded = true;

  // ---- settings ---------------------------------------------------------------
  const DEFAULT_WAIT = 60;        // seconds to wait when AniList doesn't say how long
  const GAP_MS = 1500;            // pause between two queued posts
  const GIVE_UP_MS = 20 * 60e3;   // a post that AniList keeps refusing this long stops trying by itself
  const OLD_MS = 30 * 60e3;       // a post left over from a closed tab older than this asks before it is sent
  const STALE_MS = 15000;         // a tab that hasn't been heard from this long is gone: its posts are taken over

  const KIND = {
    SaveActivityReply: { name: 'Reply', link: (v, d) => v.activityId ? '/activity/' + v.activityId : '' },
    SaveTextActivity: { name: 'Status', link: (v, d) => d && d.id ? '/activity/' + d.id : '' },
    SaveMessageActivity: { name: 'Message', link: (v, d) => d && d.id ? '/activity/' + d.id : '' },
    SaveThreadComment: { name: 'Forum comment', link: (v, d) => v.threadId ? '/forum/thread/' + v.threadId + (d && d.id ? '/comment/' + d.id : '') : '' },
  };
  // 1.0.2: only posts written in AniList's own comment boxes are looked after (they carry AniList's own request
  // wording). Posts sent by other scripts (DMs, Chat View, the App, ...) pass through untouched, exactly as before:
  // those scripts have their own waiting and retrying, and two of us doing it could post something twice.
  const SITE_RE = /\$(asMod|isLocked|parentCommentId)\b/;
  const KIND_RE = new RegExp('\\b(' + Object.keys(KIND).join('|') + ')\\s*\\(');

  // ---- small helpers ----------------------------------------------------------
  const store = {
    get(k, d) { try { const v = localStorage.getItem(k); return v == null ? d : JSON.parse(v); } catch (e) { return d; } },
    set(k, v) { try { localStorage.setItem(k, JSON.stringify(v)); } catch (e) {} },
  };
  const KEY = 'asq:jobs', PKEY = 'asq:pause', UKEY = 'asq:ui';
  const TAB = Math.random().toString(36).slice(2, 10);
  const origFetch = window.fetch;

  function el(tag, attrs, ...kids) {
    const n = document.createElement(tag);
    for (const k in attrs || {}) {
      const v = attrs[k];
      if (v == null || v === false) continue;
      if (k.startsWith('on')) n.addEventListener(k.slice(2), v);
      else if (k === 'class') n.className = v;
      else n.setAttribute(k, v === true ? '' : v);
    }
    for (const c of kids.flat()) if (c != null && c !== false) n.append(c);
    return n;
  }
  const mmss = ms => { const s = Math.max(0, Math.ceil(ms / 1000)); return Math.floor(s / 60) + ':' + String(s % 60).padStart(2, '0'); };
  const short = (s, n) => { s = String(s || '').replace(/\s+/g, ' ').trim(); return s.length > n ? s.slice(0, n - 1) + '…' : s; };

  function token() {
    if (window.al_token) return window.al_token;
    for (const s of document.scripts) {
      const m = !s.src && s.textContent.match(/al_token\s*=\s*"([^"]+)"/);
      if (m) return m[1];
    }
    return '';
  }

  // ---- the queue ----------------------------------------------------------------
  // state: new (not tried yet) · sending · waiting (AniList said slow down) · sent · failed · ask (needs a click)
  let jobs = [];
  let pauseUntil = +store.get(PKEY, 0) || 0;
  let busy = false, forceOnce = false, wakeFn = null, leaving = false;

  function nap(ms) {
    return new Promise(r => {
      const t = setTimeout(done, Math.max(0, ms));
      function done() { clearTimeout(t); if (wakeFn === done) wakeFn = null; r(); }
      wakeFn = done;
    });
  }
  function kick() { if (wakeFn) wakeFn(); else pump(); }

  function setPause(r) {
    const now = Date.now();
    const ra = +r.headers.get('Retry-After'), reset = +r.headers.get('X-RateLimit-Reset') * 1000;
    let secs = ra > 0 ? ra : reset > now ? (reset - now) / 1000 : DEFAULT_WAIT;
    secs = Math.min(600, Math.max(2, secs));
    pauseUntil = Math.max(pauseUntil, now + secs * 1000);
    store.set(PKEY, pauseUntil); // the other AniList tabs wait too
  }

  function isGql(input) {
    try {
      const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input && input.url;
      const u = new URL(url, location.href);
      return u.origin === location.origin && u.pathname === '/graphql';
    } catch (e) { return false; }
  }

  // A post we look after? Returns what is needed to send it again, or null.
  function parse(input, init) {
    if (!init || typeof init.body !== 'string' || !KIND_RE.test(init.body) || !SITE_RE.test(init.body)) return null; // one quick look, nothing else
    if (String(init.method || '').toUpperCase() !== 'POST' || !isGql(input)) return null;
    const j = JSON.parse(init.body);
    const m = typeof j.query === 'string' && /\bmutation\b/.test(j.query) && j.query.match(KIND_RE);
    if (!m || !j.variables || typeof (j.variables.text != null ? j.variables.text : j.variables.comment) !== 'string') return null;
    const headers = {};
    new Headers(init.headers || {}).forEach((v, k) => { headers[k] = v; });
    return { kind: m[1], body: init.body, headers };
  }
  const varsOf = job => { try { return JSON.parse(job.body).variables || {}; } catch (e) { return {}; } };
  const textOf = v => String(v.text != null ? v.text : v.message != null ? v.message : v.comment != null ? v.comment : '');
  const nameOf = job => KIND[job.kind].name + (varsOf(job).id ? ' edit' : '');

  let lastClick = null;
  document.addEventListener('click', e => { lastClick = { el: e.target, t: Date.now() }; }, true);
  // The comment box the post came from (so the waiting message can be shown right there).
  function originBox() {
    const from = lastClick && Date.now() - lastClick.t < 3000 && lastClick.el.isConnected ? lastClick.el : document.activeElement;
    return from && from.closest ? from.closest('.activity-edit') : null;
  }

  function hookedFetch(input, init) {
    let info = null;
    try { info = parse(input, init); } catch (e) {}
    if (!info) {
      const p = origFetch.apply(this, arguments);
      if (isGql(input)) p.then(r => { if (r.status === 429) { setPause(r); kick(); } }, () => {});
      return p;
    }
    // Publish pressed twice on the same text while it waits: one post, both get the answer
    let job = jobs.find(j => j.live && j.body === info.body && (j.state === 'new' || j.state === 'waiting' || j.state === 'sending'));
    if (!job) {
      job = { id: TAB + Date.now().toString(36) + Math.random().toString(36).slice(2, 6), kind: info.kind, body: info.body, headers: info.headers,
              state: 'new', t0: Date.now(), live: true, shown: false, box: null };
      try { job.box = originBox(); } catch (e) {}
      job.promise = new Promise((res, rej) => { job.res = res; job.rej = rej; });
      if (Date.now() < pauseUntil) { job.state = 'waiting'; job.shown = true; }
      jobs.push(job);
      save(); render(); pump();
    }
    return job.promise.then(o => new Response([101, 204, 205, 304].includes(o.status) ? null : o.text,
      { status: o.status, statusText: o.statusText, headers: o.headers }));
  }
  hookedFetch.toString = () => origFetch.toString();
  window.fetch = hookedFetch;

  function drop(job) {
    jobs = jobs.filter(j => j !== job);
    if (job.ghost) job.ghost.remove();
    save(); render();
  }

  async function pump() {
    if (busy) return;
    busy = true;
    try {
      for (;;) {
        const job = jobs.find(j => j.state === 'new' || j.state === 'waiting');
        if (!job) break;
        const wait = pauseUntil - Date.now();
        if (wait > 0 && !forceOnce) {
          for (const j of jobs) if (j.state === 'new' || j.state === 'waiting') { j.state = 'waiting'; j.shown = true; }
          save(); render();
          await nap(wait + 250);
          continue;
        }
        forceOnce = false;
        await attempt(job);
        if (Date.now() >= pauseUntil && jobs.some(j => j.state === 'new' || j.state === 'waiting')) await nap(GAP_MS);
      }
    } finally { busy = false; render(); }
  }

  async function attempt(job) {
    job.state = 'sending'; job.err = '';
    save(); render();
    let r, text;
    try {
      const headers = Object.assign({ 'content-type': 'application/json', accept: 'application/json' }, job.headers);
      const tk = token();
      if (tk) headers['x-csrf-token'] = tk;
      r = await origFetch.call(window, '/graphql', { method: 'POST', credentials: 'same-origin', headers, body: job.body });
      text = await r.text();
    } catch (e) {
      if (leaving) return; // the page is closing: it stays "sending", and the next page asks before sending it again
      if (job.live && !job.shown) { drop(job); job.rej(e); return; } // exactly what happens without this plugin
      job.state = 'failed'; job.err = 'No connection. Your text is safe here.';
      save(); render();
      return;
    }
    if (r.status === 429) {
      setPause(r);
      if (Date.now() - job.t0 > GIVE_UP_MS && !job.forced) { job.state = 'failed'; job.err = 'AniList kept saying slow down.'; }
      else { job.state = 'waiting'; job.shown = true; }
      job.forced = false;
      save(); render();
      return;
    }
    let err = '', data = null;
    try {
      const j = JSON.parse(text);
      data = j.data && j.data[job.kind];
      if (!data) err = (j.errors && j.errors[0] && j.errors[0].message) || 'AniList error ' + r.status;
    } catch (e) { err = 'AniList error ' + r.status; }
    if (job.live) {
      job.live = false;
      job.res({ status: r.status, statusText: r.statusText, headers: r.headers, text }); // the page shows the reply (or its own error)
      if (err || !job.shown) { drop(job); return; }
    }
    if (err) { job.state = 'failed'; job.err = 'AniList said: ' + short(err, 120); save(); render(); return; }
    drop(job); // posted (a post left over from a closed page: it is on AniList now)
  }

  // ---- buttons --------------------------------------------------------------------
  function cancel(job) {
    if (job.state === 'sending') return;
    const live = job.live;
    job.live = false;
    drop(job);
    // the page hears what it would have heard without this plugin, and keeps your text in the box
    if (live) job.res({ status: 429, statusText: 'Too Many Requests', headers: { 'content-type': 'application/json' },
                        text: JSON.stringify({ data: null, errors: [{ message: 'Not sent (cancelled in Send Queue).', status: 429 }] }) });
    kick();
  }
  function again(job) { job.state = 'waiting'; job.err = ''; job.forced = true; job.t0 = Date.now(); forceOnce = true; save(); render(); kick(); }
  function tryNow() { forceOnce = true; kick(); }
  async function copy(job, btn) {
    const text = textOf(varsOf(job));
    try { await navigator.clipboard.writeText(text); }
    catch (e) {
      const ta = el('textarea', { style: 'position:fixed;opacity:0' }); ta.value = text; document.body.append(ta); ta.select();
      try { document.execCommand('copy'); } catch (e2) {}
      ta.remove();
    }
    btn.textContent = 'Copied';
  }

  // ---- kept across reloads, shared between tabs ---------------------------------------
  // Every tab keeps its own posts in one shared list and says "still here" every few seconds. Posts of a tab that
  // went away (closed, reloaded) are taken over by another AniList tab, one tab only.
  const KEEP = ['new', 'waiting', 'sending', 'failed', 'ask'];
  function save(beat) {
    const mine = jobs.filter(j => KEEP.includes(j.state)).map(j => {
      const h = Object.assign({}, j.headers); delete h['x-csrf-token'];
      return { id: j.id, kind: j.kind, body: j.body, headers: h, state: j.state, t0: j.t0, err: j.err || '', why: j.why || '', tab: TAB, beat: beat === 0 || leaving ? 0 : Date.now() };
    });
    const others = store.get(KEY, []).filter(x => x && x.tab !== TAB && !mine.some(m => m.id === x.id));
    store.set(KEY, others.concat(mine));
  }
  function adoptNow() {
    const all = store.get(KEY, []), now = Date.now();
    let got = false;
    for (const x of all) {
      if (!x || x.tab === TAB || now - (x.beat || 0) < STALE_MS || !KIND[x.kind] || jobs.some(j => j.id === x.id)) continue;
      const job = { id: x.id, kind: x.kind, body: x.body, headers: x.headers || {}, state: x.state, t0: x.t0 || now, err: x.err || '', why: x.why || '',
                    live: false, shown: true, box: null };
      if (x.state === 'sending') { job.state = 'ask'; job.why = 'The page closed while this was being sent. Check if it is there before sending it again.'; }
      else if ((x.state === 'waiting' || x.state === 'new') && now - job.t0 > OLD_MS) { job.state = 'ask'; job.why = 'Left over from ' + new Date(job.t0).toLocaleString([], { dateStyle: 'medium', timeStyle: 'short' }) + '. Still send it?'; }
      else if (x.state === 'new') job.state = 'waiting';
      x.tab = TAB; x.beat = now;
      jobs.push(job); got = true;
    }
    if (got) { store.set(KEY, all); save(); render(); pump(); }
  }
  function adopt() {
    if (navigator.locks && navigator.locks.request) navigator.locks.request('asq-adopt', adoptNow).catch(() => {});
    else adoptNow();
  }
  // every 5 s while this tab has posts of its own; otherwise one small look every 20 s, and only in the tab you are looking at
  let beatN = 0;
  setInterval(() => {
    beatN++;
    if (jobs.length) { save(); adopt(); }
    else if (beatN % 4 === 0 && !document.hidden && localStorage.getItem(KEY) !== '[]' && localStorage.getItem(KEY) != null) adopt();
  }, 5000);
  window.addEventListener('pagehide', () => { leaving = true; save(0); }); // gone: another tab (or this page after a reload) may take them at once
  window.addEventListener('pageshow', e => {
    leaving = false;
    if (!e.persisted) return;
    const all = store.get(KEY, []); // back from the browser's page cache: posts another tab took meanwhile are theirs
    jobs.filter(j => all.some(x => x.id === j.id && x.tab !== TAB) || (KEEP.includes(j.state) && !all.some(x => x.id === j.id)))
      .forEach(j => { j.live = false; drop(j); });
    save();
  });
  window.addEventListener('storage', e => {
    if (e.key !== PKEY) return;
    pauseUntil = Math.max(pauseUntil, +store.get(PKEY, 0) || 0);
    render();
  });

  // ---- what you see ---------------------------------------------------------------
  const CSS = `
#asq { position: fixed; left: 16px; bottom: 16px; z-index: 9990; width: 320px; max-width: calc(100vw - 32px); font: 13px/1.4 Overpass, -apple-system, "Segoe UI", sans-serif;
  color: rgb(var(--color-text, 92,114,138)); background: rgb(var(--color-foreground, 250,250,250)); border-radius: 10px;
  box-shadow: 0 6px 28px rgba(0,0,0,.35), 0 0 0 1px rgba(var(--color-blue, 61,180,242), .45); overflow: hidden; }
@media (max-width: 760px) { #asq { bottom: 76px; left: 10px; } }
#asq[hidden] { display: none; }
.asq-head { display: flex; align-items: center; gap: 8px; padding: 8px 10px; cursor: pointer; font-weight: 700; user-select: none;
  background: rgba(var(--color-blue, 61,180,242), .14); }
.asq-head b { flex: 1; min-width: 0; }
.asq-list { max-height: 46vh; overflow: auto; }
#asq.asq-min .asq-list { display: none; }
.asq-row { padding: 8px 10px; border-top: 1px solid rgba(128,128,128,.18); }
.asq-top { display: flex; gap: 8px; align-items: baseline; font-weight: 700; }
.asq-top span { margin-left: auto; font-weight: 600; white-space: nowrap; color: rgb(var(--color-blue, 61,180,242)); }
.asq-row.asq-failed .asq-top span, .asq-row.asq-ask .asq-top span { color: rgb(var(--color-red, 232,93,117)); }
.asq-row.asq-sent .asq-top span { color: rgb(var(--color-green, 76,202,81)); }
.asq-text { margin: 3px 0 0; opacity: .85; overflow-wrap: anywhere; display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
.asq-note { margin-top: 3px; font-size: 12px; opacity: .8; }
.asq-btns { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 6px; }
.asq-btn { font: inherit; font-size: 12px; font-weight: 700; padding: 3px 9px; border-radius: 6px; border: 0; cursor: pointer; text-decoration: none;
  color: rgb(var(--color-text, 92,114,138)); background: rgba(128,128,128,.2); }
.asq-btn:hover { background: rgba(128,128,128,.32); }
.asq-btn.asq-pri { color: #fff; background: rgb(var(--color-blue, 61,180,242)); }
.asq-ghost { margin: 0 0 12px; padding: 10px 12px; border-radius: 4px; font-size: 13px; line-height: 1.45; color: rgb(var(--color-text, 92,114,138));
  background: rgb(var(--color-foreground, 250,250,250)); border: 1px dashed rgba(var(--color-blue, 61,180,242), .7); }
.asq-ghost .asq-top span { color: rgb(var(--color-blue, 61,180,242)); }
.asq-ghost .asq-text { -webkit-line-clamp: 6; white-space: pre-wrap; }
`;
  let root = null, list = null, headText = null;
  const ui = store.get(UKEY, { min: false });

  const leftOf = () => pauseUntil - Date.now();
  const statusOf = job =>
    job.state === 'sending' ? 'sending…' : job.state === 'sent' ? 'sent ✓' : job.state === 'failed' ? 'not sent' : job.state === 'ask' ? 'needs you'
      : leftOf() > 0 ? 'sends in ' + mmss(leftOf()) : 'next…';

  function row(job) {
    const btn = (text, fn, pri) => el('button', { class: 'asq-btn' + (pri ? ' asq-pri' : ''), type: 'button', onclick: e => { e.stopPropagation(); fn(e.currentTarget); } }, text);
    const b = [];
    if (job.state === 'failed') b.push(btn('Try again', () => again(job), true));
    if (job.state === 'ask') b.push(btn('Send it', () => again(job), true));
    if (job.state === 'failed' || job.state === 'ask') b.push(btn('Copy text', x => copy(job, x)), btn('Discard', () => cancel(job)));
    return el('div', { class: 'asq-row asq-' + job.state },
      el('div', { class: 'asq-top' }, nameOf(job), el('span', { 'data-asq': job.id }, statusOf(job))),
      el('div', { class: 'asq-text' }, short(textOf(varsOf(job)), 300) || '(no text)'),
      job.err || job.why ? el('div', { class: 'asq-note' }, job.err || job.why) : null,
      b.length ? el('div', { class: 'asq-btns' }, b) : null);
  }

  // The waiting reply, shown where it will appear: right above the box it was written in.
  function ghosts() {
    for (const job of jobs) {
      const want = job.box && job.box.isConnected && job.live && (job.state === 'waiting' || (job.state === 'sending' && job.shown));
      if (!want) { if (job.ghost) { job.ghost.remove(); job.ghost = null; } continue; }
      if (!job.ghost) {
        job.ghost = el('div', { class: 'asq-ghost' },
          el('div', { class: 'asq-top' }, '⚡ Waiting to be posted', el('span', { 'data-asq': job.id }, statusOf(job))),
          el('div', { class: 'asq-text' }, short(textOf(varsOf(job)), 600)),
          el('div', { class: 'asq-note' }, 'AniList asked to slow down. This is posted by itself, you can keep browsing.'),
          el('div', { class: 'asq-btns' }, el('button', { class: 'asq-btn', type: 'button', onclick: () => cancel(job) }, 'Cancel'),
            el('button', { class: 'asq-btn', type: 'button', title: 'Ask AniList again right now', onclick: tryNow }, 'Try now')));
      }
      if (job.ghost.nextSibling !== job.box || !job.ghost.isConnected) { try { job.box.parentNode.insertBefore(job.ghost, job.box); } catch (e) {} }
    }
  }

  // 1.0.1: no box for posts that simply wait (the message above the comment box is enough). The small box bottom
  // left only comes up when a post needs you: it could not be sent, or it is left over from a closed page.
  const needsYou = j => j.state === 'failed' || j.state === 'ask';
  function render() {
    if (!document.body) return;
    if (jobs.length && !ticker) ticker = setInterval(tick, 1000);
    if (!jobs.length && !root) return;
    if (!document.getElementById('asq-css')) document.head.append(el('style', { id: 'asq-css' }, CSS));
    try { ghosts(); } catch (e) {}
    const shown = jobs.filter(needsYou);
    if (!root) {
      if (!shown.length) return;
      headText = el('b', {});
      list = el('div', { class: 'asq-list' });
      root = el('div', { id: 'asq', class: ui.min ? 'asq-min' : '' },
        el('div', { class: 'asq-head', title: 'Send Queue: posts that were not sent. Click to fold.',
          onclick: () => { ui.min = !ui.min; store.set(UKEY, ui); root.classList.toggle('asq-min', ui.min); } }, headText),
        list);
      document.body.append(root);
    }
    root.hidden = !shown.length;
    list.replaceChildren(...shown.map(row));
    headText.textContent = '⚡ ' + shown.length + ' not sent';
  }

  // the countdown: once a second, and only while a post waits (no timer runs otherwise)
  let ticker = 0;
  function tick() {
    if (!jobs.length) { clearInterval(ticker); ticker = 0; return; }
    for (const job of jobs) if (job.ghost) for (const n of job.ghost.querySelectorAll('[data-asq]')) n.textContent = statusOf(job);
    try { ghosts(); } catch (e) {}
  }

  function start() { render(); adopt(); }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', start);
  else start();
})();
