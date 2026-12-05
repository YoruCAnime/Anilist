// ==UserScript==
// @name         AniList Send Queue
// @namespace    exos.anilist.sendqueue
// @author       YoruC
// @version      1.0.3
// @description  When AniList says "slow down" (Too Many Requests), your reply / status / message / forum comment is not lost: it waits in a small queue, you see it with a countdown, and it is posted by itself the moment AniList allows it.
// @homepageURL  https://github.com/YoruCAnime/Anilist/tree/main/send-queue
// @updateURL    https://raw.githubusercontent.com/YoruCAnime/Anilist/refs/heads/main/send-queue/anilist-send-queue.user.js
// @downloadURL  https://raw.githubusercontent.com/YoruCAnime/Anilist/refs/heads/main/send-queue/anilist-send-queue.user.js
// @match        https://anilist.co/*
// @grant        none
// @inject-into  page
// @run-at       document-start
// ==/UserScript==

// How it works: AniList's own page sends every request from a small helper ("web worker") that it starts for that one
// request. This script watches those helpers. When AniList refuses a post with 429 "Too Many Requests", the page is
// not told: the post is kept and handed to the same helper again when the wait is over, so the page gets AniList's
// real answer in the end and shows the reply like normal.
// It does not touch window.fetch, and it does not touch what other scripts send (DMs, Chat View, the App, ...):
// those have their own waiting and retrying. Nothing is sent anywhere but anilist.co.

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
  const KIND_RE = new RegExp('\\b(' + Object.keys(KIND).join('|') + ')\\s*\\(');

  // ---- small helpers ----------------------------------------------------------
  const store = {
    get(k, d) { try { const v = localStorage.getItem(k); return v == null ? d : JSON.parse(v); } catch (e) { return d; } },
    set(k, v) { try { localStorage.setItem(k, JSON.stringify(v)); } catch (e) {} },
  };
  const KEY = 'asq:jobs', PKEY = 'asq:pause', UKEY = 'asq:ui';
  const TAB = Math.random().toString(36).slice(2, 10);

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
  const gqlHeaders = extra => {
    const h = Object.assign({ 'content-type': 'application/json', accept: 'application/json' }, extra || {});
    const tk = token();
    if (tk) h['x-csrf-token'] = tk;
    return h;
  };
  // The page is not told how long AniList wants us to wait, so ask once: one tiny request per slow down, nothing else.
  async function learnWait() {
    try {
      const r = await fetch('/graphql', { method: 'POST', credentials: 'same-origin', headers: gqlHeaders(), body: '{"query":"{Viewer{id}}"}' });
      if (r.status === 429) setPause(r);
      else pauseUntil = Math.max(pauseUntil, Date.now() + 3000); // already allowed again: go in a moment
    } catch (e) { pauseUntil = Math.max(pauseUntil, Date.now() + 15000); }
  }

  // A post we look after? msg = what the page hands its helper: { type:'RPC', id, method:'fetch', params:[url, query, variables, headers, options] }
  function parseCall(msg) {
    if (!msg || msg.type !== 'RPC' || msg.method !== 'fetch' || !Array.isArray(msg.params)) return null;
    const query = msg.params[1], vars = msg.params[2];
    if (typeof query !== 'string' || !/\bmutation\b/.test(query) || !vars || typeof vars !== 'object') return null;
    const m = query.match(KIND_RE);
    if (!m || typeof (vars.text != null ? vars.text : vars.comment) !== 'string') return null;
    const headers = {};
    const h = msg.params[3];
    if (h && typeof h === 'object') for (const k in h) if (typeof h[k] === 'string') headers[k.toLowerCase()] = h[k];
    return { kind: m[1], query, vars, headers, same: query + '\n' + JSON.stringify(vars) };
  }
  const varsOf = job => job.vars || {};
  const textOf = v => String(v.text != null ? v.text : v.message != null ? v.message : v.comment != null ? v.comment : '');
  const nameOf = job => KIND[job.kind].name + (varsOf(job).id ? ' edit' : '');

  let lastClick = null;
  document.addEventListener('click', e => { lastClick = { el: e.target, t: Date.now() }; }, true);
  // The comment box the post came from (so the waiting message can be shown right there).
  function originBox() {
    const from = lastClick && Date.now() - lastClick.t < 3000 && lastClick.el.isConnected ? lastClick.el : document.activeElement;
    return from && from.closest ? from.closest('.activity-edit') : null;
  }

  const TOO_MANY = id => ({ type: 'RPC', id, error: { message: { response: { errors: [{ message: 'Too Many Requests.', status: 429 }], data: null, status: 429 } } } });

  // One helper of the page = one request. w.send() hands the post to it (again), w.emit() tells the page an answer.
  function watch(worker) {
    const post = worker.postMessage.bind(worker), add = worker.addEventListener.bind(worker), remove = worker.removeEventListener.bind(worker);
    const fns = [], wrapped = new Map();
    let job = null, rpcId = null;
    const emit = data => { for (const fn of fns.slice()) { try { fn.call(worker, { data, type: 'message', target: worker, currentTarget: worker }); } catch (e) { setTimeout(() => { throw e; }); } } };
    worker.postMessage = function (msg) {
      let info = null;
      try { info = job ? null : parseCall(msg); } catch (e) {}
      if (!info) return post.apply(null, arguments);
      // Publish pressed twice on the same text while it waits: one post, both get the answer
      const twin = jobs.find(j => j.live && j.same === info.same && (j.state === 'new' || j.state === 'waiting' || j.state === 'sending'));
      if (twin) { twin.w.followers.push({ emit, id: msg.id }); return; }
      rpcId = msg.id;
      job = Object.assign(info, { id: TAB + Date.now().toString(36) + Math.random().toString(36).slice(2, 6), state: 'new', t0: Date.now(), live: true, shown: false, box: null,
                                  w: { send: () => post(msg), emit, id: msg.id, followers: [] } });
      try { job.box = originBox(); } catch (e) {}
      if (Date.now() < pauseUntil) { job.state = 'waiting'; job.shown = true; }
      jobs.push(job);
      save(); render(); pump();
    };
    worker.addEventListener = function (type, fn, o) {
      if (type !== 'message' || typeof fn !== 'function') return add(type, fn, o);
      if (wrapped.has(fn)) return;
      const wf = function (e) {
        const d = e && e.data;
        if (job && job.waiter && d && d.type === 'RPC' && d.id === rpcId) {
          const done = job.waiter; job.waiter = null;
          const r = d.error && d.error.message && d.error.message.response;
          if (r && r.status === 429) { done({ slow: true }); return; } // the page is not told: we try again later
          done({ data: d });
        }
        return fn.apply(this, arguments);
      };
      fns.push(fn); wrapped.set(fn, wf);
      return add(type, wf, o);
    };
    worker.removeEventListener = function (type, fn, o) {
      const wf = type === 'message' && wrapped.get(fn);
      if (!wf) return remove(type, fn, o);
      wrapped.delete(fn); fns.splice(fns.indexOf(fn), 1);
      return remove(type, wf, o);
    };
  }
  const OrigWorker = window.Worker;
  if (typeof OrigWorker === 'function') {
    const W = function Worker(url, opts) {
      const w = arguments.length > 1 ? new OrigWorker(url, opts) : new OrigWorker(url);
      try { if (/\.worker\.js(?:[?#]|$)/.test(String(url))) watch(w); } catch (e) {}
      return w;
    };
    W.prototype = OrigWorker.prototype;
    try { Object.setPrototypeOf(W, OrigWorker); } catch (e) {}
    W.toString = () => OrigWorker.toString();
    window.Worker = W;
  }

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

  function slowed(job) {
    if (Date.now() - job.t0 > GIVE_UP_MS && !job.forced) { job.state = 'failed'; job.err = 'AniList kept saying slow down.'; job.shown = true; }
    else { job.state = 'waiting'; job.shown = true; }
    job.forced = false;
    save(); render();
  }
  async function attempt(job) {
    job.state = 'sending'; job.err = '';
    save(); render();
    if (job.live) {
      // through the page's own helper, so the page shows the reply itself
      const res = await new Promise(r => {
        const t = setTimeout(() => { if (job.waiter) { job.waiter = null; r({ lost: true }); } }, 60000);
        job.waiter = x => { clearTimeout(t); r(x); };
        try { job.w.send(); } catch (e) { clearTimeout(t); job.waiter = null; r({ lost: true }); }
      });
      if (leaving) return;
      if (res.slow) { await learnWait(); slowed(job); return; }
      if (res.data) for (const f of job.w.followers) f.emit(Object.assign({}, res.data, { id: f.id }));
      job.live = false;
      drop(job); // answered (posted, or AniList's own error which the page shows), or the helper is gone
      return;
    }
    // left over from a closed page: sent directly
    let r, text;
    try {
      r = await fetch('/graphql', { method: 'POST', credentials: 'same-origin', headers: gqlHeaders(job.headers), body: JSON.stringify({ query: job.query, variables: job.vars }) });
      text = await r.text();
    } catch (e) {
      if (leaving) return; // the page is closing: it stays "sending", and the next page asks before sending it again
      job.state = 'failed'; job.err = 'No connection. Your text is safe here.';
      save(); render();
      return;
    }
    if (r.status === 429) { setPause(r); slowed(job); return; }
    let err = '';
    try {
      const j = JSON.parse(text);
      if (!(j.data && j.data[job.kind])) err = (j.errors && j.errors[0] && j.errors[0].message) || 'AniList error ' + r.status;
    } catch (e) { err = 'AniList error ' + r.status; }
    if (err) { job.state = 'failed'; job.err = 'AniList said: ' + short(err, 120); save(); render(); return; }
    drop(job); // posted: it is on AniList now
  }

  // ---- buttons --------------------------------------------------------------------
  function cancel(job) {
    if (job.state === 'sending') return;
    const live = job.live;
    job.live = false;
    drop(job);
    // the page hears what it would have heard without this plugin, and keeps your text in the box
    if (live) { job.w.emit(TOO_MANY(job.w.id)); for (const f of job.w.followers) f.emit(TOO_MANY(f.id)); }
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
      return { id: j.id, kind: j.kind, query: j.query, vars: j.vars, headers: h, state: j.state, t0: j.t0, err: j.err || '', why: j.why || '', tab: TAB, beat: beat === 0 || leaving ? 0 : Date.now() };
    });
    const others = store.get(KEY, []).filter(x => x && x.tab !== TAB && !mine.some(m => m.id === x.id));
    store.set(KEY, others.concat(mine));
  }
  function adoptNow() {
    const all = store.get(KEY, []), now = Date.now();
    let got = false;
    for (const x of all) {
      if (!x || x.tab === TAB || now - (x.beat || 0) < STALE_MS || !KIND[x.kind] || typeof x.query !== 'string' || jobs.some(j => j.id === x.id)) continue;
      const job = { id: x.id, kind: x.kind, query: x.query, vars: x.vars || {}, headers: x.headers || {}, state: x.state, t0: x.t0 || now, err: x.err || '', why: x.why || '',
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
