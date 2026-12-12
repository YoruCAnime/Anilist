// ==UserScript==
// @name         AniList Like Previews
// @namespace    exos.anilist.likepreviews
// @author       YoruC
// @version      1.7.1
// @description  Notifications tabs (Likes / Messages & mentions / Replies / Other) + what people liked as small cover squares, a grouped strip and a click-to-open popup. Tab numbers = new since you last looked
// @match        https://anilist.co/*
// @grant        none
// @noframes
// @run-at       document-idle
// ==/UserScript==

(function () {
  'use strict';

  const API = 'https://graphql.anilist.co';
  const CACHE_KEY = 'alp-cache-v1';
  const TAB_KEY = 'alp-tab';
  const CACHE_MAX = 1500;
  const cache = new Map();      // activityId -> data | null
  const pending = new Set();    // activityIds being fetched

  const isNotifPage = () => location.pathname.startsWith('/notifications');

  // Persistent cache: liked activities don't change, so revisits are instant.
  // Read only once the notifications page is opened (other AniList pages pay nothing).
  let cacheLoaded = false;
  function loadCache() {
    if (cacheLoaded) return;
    cacheLoaded = true;
    try {
      const saved = JSON.parse(localStorage.getItem(CACHE_KEY) || '[]');
      saved.forEach(([k, v]) => { if (!cache.has(k)) cache.set(k, v); });
    } catch (e) { /* ignore */ }
  }

  let saveTimer = null;
  function saveCache() {
    clearTimeout(saveTimer);
    saveTimer = setTimeout(() => {
      try {
        const entries = [...cache.entries()].filter(([, v]) => v).slice(-CACHE_MAX);
        localStorage.setItem(CACHE_KEY, JSON.stringify(entries));
      } catch (e) { /* storage full or blocked */ }
    }, 500);
  }

  // ---------- tabs ----------
  const TABS = [
    { key: 'all', label: 'All' },
    { key: 'likes', label: 'Likes' },
    { key: 'msgs', label: 'Messages & mentions' },
    { key: 'replies', label: 'Replies' },
    { key: 'other', label: 'Other' }
  ];
  let tab = 'all';
  try { const t = localStorage.getItem(TAB_KEY); if (TABS.some(x => x.key === t)) tab = t; } catch (e) { /* ignore */ }

  // AniList keeps the exact type on each notification's Vue component
  // (ACTIVITY_MESSAGE, ACTIVITY_MENTION, ACTIVITY_LIKE, THREAD_COMMENT_REPLY ...);
  // the visible wording is the fallback when that is not reachable.
  function kindOf(n) {
    let t = '';
    try { t = (n.__vue__ && n.__vue__.notification && n.__vue__.notification.type) || ''; } catch (e) { /* ignore */ }
    if (t) {
      if (/LIKE/.test(t)) return 'likes';
      if (/MESSAGE|MENTION/.test(t)) return 'msgs';
      if (/REPLY|COMMENT|SUBSCRIBED/.test(t)) return 'replies';
      return 'other';
    }
    let c = '';
    n.querySelectorAll('.details .context').forEach(e => { c += ' ' + e.textContent; });
    if (!c) c = n.textContent;
    if (/\bliked\b/i.test(c)) return 'likes';
    if (/sent you a message|mentioned you/i.test(c)) return 'msgs';
    if (/\brepl(ied|y)\b|\bcommented\b/i.test(c)) return 'replies';
    return 'other';
  }

  // ---------- full lists for the tabs ----------
  // AniList's page loads 15 notifications at a time, so after a refresh the tabs could only sort the
  // newest few. They ask AniList for their own list instead (the site's own endpoint and login, like the
  // DMs script). resetNotificationCount:false = it never marks anything as read.
  // AniList's "total" is never used: for notifications it answers 5000 whatever you really have.
  const SERVER_TYPES = {
    likes: ['ACTIVITY_LIKE', 'ACTIVITY_REPLY_LIKE', 'THREAD_LIKE', 'THREAD_COMMENT_LIKE'],
    msgs: ['ACTIVITY_MESSAGE', 'ACTIVITY_MENTION', 'THREAD_COMMENT_MENTION'],
    replies: ['ACTIVITY_REPLY', 'ACTIVITY_REPLY_SUBSCRIBED', 'THREAD_COMMENT_REPLY', 'THREAD_SUBSCRIBED'],
    other: ['FOLLOWING', 'AIRING', 'RELATED_MEDIA_ADDITION', 'MEDIA_DATA_CHANGE', 'MEDIA_MERGE', 'MEDIA_DELETION']
  };
  const SEEN_KEY = 'alp-seen';
  const NU = 'user{name avatar{medium}}';
  const NA = `id type context activityId ${NU} createdAt`;
  const NT = `id type context commentId thread{id title} ${NU} createdAt`;
  const NM = 'media{id type title{userPreferred} coverImage{medium}} createdAt';
  const on = (fields, ...types) => types.map(x => `... on ${x}Notification{${fields}}`).join(' ');
  const NFIELDS = {
    likes: on(NA, 'ActivityLike', 'ActivityReplyLike') + on(NT, 'ThreadCommentLike') +
      on(`id type context thread{id title} ${NU} createdAt`, 'ThreadLike'),
    msgs: on(NA, 'ActivityMessage', 'ActivityMention') + on(NT, 'ThreadCommentMention'),
    replies: on(NA, 'ActivityReply', 'ActivityReplySubscribed') + on(NT, 'ThreadCommentReply', 'ThreadCommentSubscribed'),
    other: on(`id type context ${NU} createdAt`, 'Following') + on(`id type episode contexts ${NM}`, 'Airing') +
      on(`id type context ${NM}`, 'RelatedMediaAddition', 'MediaDataChange', 'MediaMerge') +
      on('id type context deletedMediaTitle createdAt', 'MediaDeletion')
  };
  const listQuery = k => `query($page:Int,$types:[NotificationType]){Page(page:$page,perPage:25){pageInfo{hasNextPage}
    notifications(type_in:$types,resetNotificationCount:false){${NFIELDS[k]}}}}`;
  const lists = {};   // tab -> { items, page, more, at, busy, failed, newSince }

  function siteToken() {
    if (window.al_token) return window.al_token;
    for (const s of document.scripts) {
      const m = !s.src && s.textContent.match(/al_token\s*=\s*"([^"]+)"/);
      if (m) return m[1];
    }
    return '';
  }
  let sitePause = 0;
  async function siteGql(query, variables) {
    if (Date.now() < sitePause) throw new Error('slowed down');
    const r = await fetch('/graphql', {
      method: 'POST', credentials: 'same-origin',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json', 'x-csrf-token': siteToken() },
      body: JSON.stringify({ query, variables })
    });
    if (r.status === 429) { sitePause = Date.now() + 1000 * +(r.headers.get('Retry-After') || 60); throw new Error('HTTP 429'); }
    const j = await r.json();
    if (!j.data || !j.data.Page) throw new Error((j.errors && j.errors[0] && j.errors[0].message) || 'HTTP ' + r.status);
    return j.data;
  }

  let seen = null;   // tab -> createdAt of the newest one you have seen in that tab
  function getSeen() {
    if (!seen) { try { seen = JSON.parse(localStorage.getItem(SEEN_KEY) || '{}') || {}; } catch (e) { seen = {}; } }
    return seen;
  }
  function putSeen(k, t) {
    getSeen()[k] = t;
    try { localStorage.setItem(SEEN_KEY, JSON.stringify(seen)); } catch (e) { /* ignore */ }
  }

  // Page 1 is asked again at most once a minute (the tabs you are not on: every 3 minutes), and only when
  // the page changes, never on a timer; "Show older" asks for the next page
  async function fetchList(k, older) {
    const L = lists[k] || (lists[k] = { items: [], page: 0, more: false, at: 0 });
    if (L.busy || (!older && L.at && Date.now() - L.at < (k === tab ? 60000 : 180000))) return;
    L.busy = true;
    const page = older ? L.page + 1 : 1;
    try {
      const d = await siteGql(listQuery(k), { page, types: SERVER_TYPES[k] });
      const got = (d.Page.notifications || []).filter(n => n && n.id);
      if (older) {
        const have = new Set(L.items.map(n => n.id));
        L.items = L.items.concat(got.filter(n => !have.has(n.id)));
      } else {
        const fresh = new Set(got.map(n => n.id));
        const oldest = got.length ? got[got.length - 1].createdAt : 0;
        // keep the older pages already opened with "Show older"
        L.items = got.concat(L.items.filter(n => !fresh.has(n.id) && n.createdAt < oldest));
        if (L.page < 1) L.page = 1;
        if (getSeen()[k] === undefined && got.length) putSeen(k, got[0].createdAt);  // first run: nothing counts as new
      }
      if (older) L.page = page;
      L.more = older || L.page === 1 ? !!(d.Page.pageInfo && d.Page.pageInfo.hasNextPage) : L.more;
      L.failed = false;
    } catch (e) {
      if (!older) L.failed = true;
      console.warn('[AniList Like Previews] could not load the', k, 'list:', e && e.message);
    } finally {
      L.at = older ? (L.at || Date.now()) : Date.now();
      L.busy = false;
      scheduleScan();
    }
  }
  const listReady = k => !!(lists[k] && lists[k].at && !lists[k].failed);

  function ago(sec) {
    const s = Math.max(0, Date.now() / 1000 - sec);
    const steps = [[60, 'second'], [3600, 'minute', 60], [86400, 'hour', 3600], [604800, 'day', 86400],
      [2629800, 'week', 604800], [31557600, 'month', 2629800], [Infinity, 'year', 31557600]];
    if (s < 45) return 'just now';
    for (const [lim, name, div] of steps) {
      if (s < lim && div) { const n = Math.max(1, Math.floor(s / div)); return `${n} ${name}${n === 1 ? '' : 's'} ago`; }
    }
    return '';
  }

  function linkOf(n) {
    if (n.activityId) return `/activity/${n.activityId}`;
    if (n.thread && n.thread.id) return n.commentId ? `/forum/thread/${n.thread.id}/comment/${n.commentId}` : `/forum/thread/${n.thread.id}`;
    if (n.media && n.media.id) return `/${(n.media.type || 'ANIME').toLowerCase()}/${n.media.id}`;
    if (n.user && n.user.name) return `/user/${encodeURIComponent(n.user.name)}/`;
    return '/notifications';
  }

  // Post text without AniList's codes: pictures, links, spoilers, bold ...
  function cleanText(s) {
    return String(s || '')
      .replace(/~!([\s\S]*?)!~/g, ' [spoiler] ')
      .replace(/\b(img\d*%?|youtube|webm)\s*\([^)]*\)/gi, ' ')
      .replace(/!?\[([^\]]*)\]\([^)]*\)/g, '$1')
      .replace(/<[^>]+>/g, ' ')
      .replace(/~~~|~~|\*\*|__|`/g, '')
      .replace(/\s+/g, ' ').trim();
  }

  // One line saying which post the notification is about ('' until it is known)
  function aboutLine(n) {
    const act = n.activityId && cache.get(n.activityId);
    if (!act) return '';
    if (act.__typename === 'ListActivity' && act.media) {
      const st = (act.status || '').replace(/^\w/, c => c.toUpperCase());
      return [st, act.progress, act.progress ? 'of' : '', act.media.title.userPreferred].filter(Boolean).join(' ');
    }
    const s = cleanText(act.text || act.message) || 'Picture';
    return s.length > 900 ? s.slice(0, 900) + '…' : s;
  }

  // Opens the link inside AniList (no full page reload) when the site's router is reachable
  function openInApp(e) {
    if (e.button !== 0 || e.ctrlKey || e.metaKey || e.shiftKey || e.altKey) return;
    let router = null;
    try { router = document.getElementById('app').__vue__.$router; } catch (err) { /* plain link then */ }
    if (!router) return;
    e.preventDefault();
    router.push(e.currentTarget.getAttribute('href')).catch(() => {});
  }

  function listRow(n, isNew) {
    const a = document.createElement('a');
    a.className = 'alp-row' + (isNew ? ' alp-new' : '');
    a.href = linkOf(n);
    a.addEventListener('click', openInApp);
    const av = document.createElement('span');
    av.className = 'alp-av';
    const pic = (n.user && n.user.avatar && n.user.avatar.medium) || (n.media && n.media.coverImage && n.media.coverImage.medium);
    if (pic) av.style.backgroundImage = `url("${pic}")`;
    const det = document.createElement('span');
    det.className = 'alp-det';
    const who = document.createElement('b');
    who.textContent = (n.user && n.user.name) || (n.media && n.media.title && n.media.title.userPreferred) || n.deletedMediaTitle || 'Someone';
    if (n.type === 'AIRING' && n.contexts) {
      // "Episode " 5 " of " TITLE " aired."
      det.append(`${n.contexts[0] || ''}${n.episode}${n.contexts[1] || ''}`, who, n.contexts[2] || '');
    } else det.append(who, n.context || '');
    const about = (n.thread && n.thread.title) || aboutLine(n);
    if (about) {
      const th = document.createElement('span');
      th.className = 'alp-th';
      th.textContent = about;
      th.title = about;
      det.appendChild(th);
    }
    const t = document.createElement('span');
    t.className = 'alp-time';
    t.textContent = ago(n.createdAt);
    a.append(av, det);
    // the cover of the post it is about; on likes a click opens who liked it
    const act = n.activityId && cache.get(n.activityId);
    const like = /LIKE/.test(n.type);
    if (act && (act.media || like)) {
      const mini = document.createElement('span');
      mini.className = 'alp-mini';
      paintSquare(mini, describe(act));
      if (like) {
        mini.addEventListener('click', e => { e.preventDefault(); e.stopPropagation(); openPopup(n.activityId, currentGroups); });
      }
      a.appendChild(mini);
    }
    a.appendChild(t);
    return a;
  }

  // Our own list for the tabs, placed where AniList's (hidden) rows are
  function renderList(container, after) {
    let box = container.querySelector(':scope > .alp-list');
    const k = tab;
    if (!SERVER_TYPES[k] || !listReady(k)) { box?.remove(); return; }
    const L = lists[k];
    if (L.newSince === undefined) {
      // what counts as new = newer than what you had seen before opening this tab now
      L.newSince = getSeen()[k] !== undefined ? getSeen()[k] : (L.items[0] ? L.items[0].createdAt : 0);
    }
    if (!document.hidden && L.items[0] && L.items[0].createdAt > (getSeen()[k] || 0)) putSeen(k, L.items[0].createdAt);
    if (!box) {
      box = document.createElement('div');
      box.className = 'alp-list';
    }
    if (after.nextSibling !== box) container.insertBefore(box, after.nextSibling);
    const sig = [k, L.newSince, L.more, L.busy, Math.floor(Date.now() / 60000), ...L.items.map(n => n.id + (cache.get(n.activityId) ? '+' : ''))].join('|');
    if (box.dataset.sig === sig) return;
    box.dataset.sig = sig;
    box.textContent = '';
    L.items.forEach(n => box.appendChild(listRow(n, n.createdAt > L.newSince)));
    if (L.more) {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'alp-tab alp-older';
      b.textContent = L.busy ? 'Loading…' : 'Show older';
      b.disabled = !!L.busy;
      b.addEventListener('click', () => { b.textContent = 'Loading…'; b.disabled = true; fetchList(k, true); });
      box.appendChild(b);
    }
  }

  // ---------- styles ----------
  const css = `
  .notification:has(> .alp-thumb){position:relative}
  .notification[data-alp-off]{display:none !important}
  .alp-tabs{display:flex;flex-wrap:wrap;align-items:center;gap:6px;margin-bottom:12px}
  .alp-tab{border:0;cursor:pointer;font:inherit;font-size:1.2rem;font-weight:600;padding:5px 10px;border-radius:4px;
    background:rgb(var(--color-foreground,255,255,255));color:rgb(var(--color-text-light,146,153,161));
    display:inline-flex;align-items:center;gap:5px;transition:color .12s}
  .alp-tab:hover{color:rgb(var(--color-blue,61,180,242))}
  .alp-tab.alp-on{color:rgb(var(--color-blue,61,180,242));box-shadow:inset 0 -2px 0 rgb(var(--color-blue,61,180,242))}
  .alp-tab .alp-n{min-width:18px;height:18px;padding:0 5px;border-radius:9px;background:rgb(var(--color-blue,61,180,242));
    color:#fff;font-size:1.1rem;font-weight:700;line-height:18px;text-align:center;box-sizing:border-box}
  .alp-tab .alp-n:empty{display:none}
  .alp-hint{width:100%;font-size:1.2rem;color:rgb(var(--color-text-light,146,153,161));padding:2px 2px 0}
  .alp-hint[hidden],.alp-strip[hidden]{display:none}
  .alp-list{display:flex;flex-direction:column;gap:10px;margin-bottom:14px;width:0;min-width:100%}
  .alp-row{position:relative;display:flex;align-items:center;gap:14px;min-height:70px;padding-right:14px;border-radius:4px;overflow:hidden;
    background:rgb(var(--color-foreground,255,255,255));color:rgb(var(--color-text,92,114,138));text-decoration:none;font-size:1.3rem}
  .alp-row.alp-new::after{content:'';position:absolute;left:0;top:0;bottom:0;width:4px;background:rgb(var(--color-blue,61,180,242))}
  .alp-av{flex:0 0 70px;align-self:stretch;min-height:70px;max-height:90px;background:rgba(var(--color-text-light,146,153,161),.25) center/cover no-repeat}
  .alp-det{flex:1;min-width:0;padding:10px 0;line-height:1.4}
  .alp-det b{color:rgb(var(--color-blue,61,180,242));font-weight:600}
  .alp-th{display:-webkit-box;-webkit-box-orient:vertical;-webkit-line-clamp:5;line-clamp:5;overflow:hidden;overflow-wrap:anywhere;color:rgb(var(--color-text-light,146,153,161))}
  .alp-time{flex:0 0 auto;min-width:96px;text-align:right;font-size:1.1rem;color:rgb(var(--color-text-light,146,153,161));white-space:nowrap}
  .alp-mini{flex:0 0 46px;height:62px;border-radius:4px;background:rgb(var(--color-background,230,235,240)) center/cover no-repeat;
    display:flex;align-items:center;justify-content:center;font-size:24px;box-shadow:0 2px 8px rgba(0,0,0,.35);cursor:pointer}
  .alp-older{align-self:center}
  @media (max-width:600px){.alp-row{gap:10px;padding-right:10px}.alp-av{flex-basis:56px}.alp-det{padding-bottom:26px}
    .alp-mini{flex-basis:38px;height:52px}.alp-time{position:absolute;right:10px;bottom:6px;min-width:0}}
  .alp-older:disabled{cursor:default;opacity:.7}
  .alp-thumb{position:absolute;right:120px;top:8px;bottom:8px;width:46px;z-index:2;
    border-radius:4px;background:rgb(var(--color-background,230,235,240)) center/cover no-repeat;cursor:pointer;
    display:flex;align-items:center;justify-content:center;font-size:24px;box-shadow:0 2px 8px rgba(0,0,0,.35);
    transition:transform .12s, box-shadow .12s}
  .alp-thumb:hover{transform:scale(1.06);box-shadow:0 4px 14px rgba(0,0,0,.5)}
  .alp-strip{display:flex;flex-wrap:wrap;gap:8px;padding:12px;margin-bottom:14px;border-radius:6px;
    background:rgb(var(--color-foreground,255,255,255))}
  .alp-strip-title{width:100%;font-size:1.2rem;font-weight:600;color:rgb(var(--color-text-light,146,153,161));margin-bottom:2px}
  .alp-item{position:relative;width:42px;height:60px;border-radius:4px;background:rgb(var(--color-background,230,235,240)) center/cover no-repeat;
    cursor:pointer;display:flex;align-items:center;justify-content:center;font-size:18px;box-shadow:0 1px 3px rgba(0,0,0,.25);transition:transform .12s}
  .alp-item:hover{transform:scale(1.08)}
  .alp-badge{position:absolute;right:-5px;top:-5px;min-width:17px;height:17px;padding:0 4px;border-radius:9px;
    background:rgb(var(--color-blue,61,180,242));color:#fff;font-size:11px;font-weight:700;line-height:17px;text-align:center}
  .alp-pop-bg{position:fixed;inset:0;background:rgba(0,0,0,.45);z-index:99999;display:flex;align-items:center;justify-content:center}
  .alp-pop{width:340px;max-width:92vw;max-height:80vh;overflow:auto;border-radius:8px;padding:16px;
    background:rgb(var(--color-foreground,255,255,255));color:rgb(var(--color-text,92,114,138));box-shadow:0 10px 40px rgba(0,0,0,.4)}
  .alp-pop-head{display:flex;gap:12px}
  .alp-pop-cover{width:70px;height:100px;flex:0 0 auto;border-radius:4px;background:#333 center/cover no-repeat;
    display:flex;align-items:center;justify-content:center;font-size:30px}
  .alp-pop-title{font-weight:700;font-size:1.4rem;color:rgb(var(--color-text,92,114,138))}
  .alp-pop-title a{color:rgb(var(--color-blue,61,180,242))}
  .alp-pop-sub{font-size:1.2rem;margin-top:6px;opacity:.85;white-space:pre-wrap;word-break:break-word}
  .alp-pop-likers{margin-top:14px;font-size:1.2rem;font-weight:600}
  .alp-liker{display:flex;align-items:center;gap:8px;margin-top:8px}
  .alp-liker img,.alp-liker span.alp-noav{width:28px;height:28px;border-radius:4px;object-fit:cover;background:#888}
  .alp-liker a{color:rgb(var(--color-blue,61,180,242))}
  `;
  const style = document.createElement('style');
  style.textContent = css;
  document.head.appendChild(style);

  // ---------- API ----------
  const QUERY = `
  query ($ids: [Int]) {
    Page(perPage: 50) {
      activities(id_in: $ids) {
        __typename
        ... on ListActivity {
          id status progress siteUrl
          media { id type siteUrl title { userPreferred } coverImage { medium large } }
        }
        ... on TextActivity { id siteUrl text(asHtml: false) }
        ... on MessageActivity { id siteUrl message(asHtml: false) }
      }
    }
  }`;

  // ---- safety: hard request budget + backoff so failures can never loop ----
  const MAX_PER_MIN = 20;
  let reqTimes = [];
  let backoffUntil = 0;
  let backoffMs = 30000;

  function canRequest() {
    const now = Date.now();
    if (now < backoffUntil) return false;
    reqTimes = reqTimes.filter(t => now - t < 60000);
    return reqTimes.length < MAX_PER_MIN;
  }

  function fail(reason) {
    console.warn('[AniList Like Previews] backing off:', reason);
    backoffUntil = Date.now() + backoffMs;
    backoffMs = Math.min(backoffMs * 2, 10 * 60000); // 30s → 1m → 2m ... max 10m
  }

  async function fetchChunk(chunk) {
    if (!canRequest()) { chunk.forEach(id => pending.delete(id)); scheduleRetry(); return; }
    reqTimes.push(Date.now());
    let ok = false;
    try {
      const res = await fetch(API, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
        body: JSON.stringify({ query: QUERY, variables: { ids: chunk } })
      });
      if (!res.ok) {
        if (res.status === 429) {
          backoffMs = Math.max(backoffMs, (+res.headers.get('Retry-After') || 60) * 1000);
        }
        fail('HTTP ' + res.status);
        return;
      }
      const json = await res.json();
      const acts = json?.data?.Page?.activities || [];
      acts.forEach(a => a && cache.set(a.id, a));
      chunk.forEach(id => { if (!cache.has(id)) cache.set(id, null); });
      saveCache();
      ok = true;
      backoffMs = 30000;
    } catch (e) {
      fail(e && e.message);
    } finally {
      chunk.forEach(id => pending.delete(id));
      if (ok) scheduleScan(); // paint this chunk right away
      else scheduleRetry();
    }
  }

  let retryTimer = null;
  function scheduleRetry() {
    if (retryTimer) return;
    const wait = Math.max(backoffUntil - Date.now(), 5000);
    retryTimer = setTimeout(() => { retryTimer = null; if (isNotifPage()) scheduleScan(); }, wait);
  }

  function fetchActivities(ids) {
    ids = ids.filter(id => !cache.has(id) && !pending.has(id));
    if (!ids.length) return;
    ids.forEach(id => pending.add(id));
    // Small first chunk = the notifications at the top of the page show up fast,
    // the rest load in parallel behind it
    const chunks = [ids.slice(0, 8)];
    for (let i = 8; i < ids.length; i += 25) chunks.push(ids.slice(i, i + 25));
    chunks.forEach(c => fetchChunk(c));
  }

  // ---------- helpers ----------
  function describe(act) {
    if (!act) return { title: 'Activity unavailable', sub: '', img: null, emoji: '❔', url: null };
    if (act.__typename === 'ListActivity' && act.media) {
      const m = act.media;
      const status = (act.status || '').replace(/^\w/, c => c.toUpperCase());
      return {
        title: m.title.userPreferred,
        sub: [status, act.progress].filter(Boolean).join(' '),
        img: m.coverImage.medium || m.coverImage.large,
        bigImg: m.coverImage.large || m.coverImage.medium,
        emoji: null,
        url: m.siteUrl,
        actUrl: act.siteUrl
      };
    }
    const raw = cleanText(act.text || act.message);
    return {
      title: act.__typename === 'MessageActivity' ? 'Message' : 'Status post',
      sub: raw.length > 220 ? raw.slice(0, 220) + '…' : raw,
      img: null,
      emoji: act.__typename === 'MessageActivity' ? '✉️' : '💬',
      url: null,
      actUrl: act.siteUrl
    };
  }

  function getLiker(notif) {
    const userLink = notif.querySelector('a[href*="/user/"]');
    const name = userLink ? decodeURIComponent(userLink.getAttribute('href').split('/user/')[1].split('/')[0]) : 'Someone';
    let avatar = null;
    const img = notif.querySelector('img');
    if (img?.src) avatar = img.src;
    if (!avatar) {
      const bgEl = notif.querySelector('.avatar, [style*="background-image"]');
      const bg = bgEl ? (bgEl.style.backgroundImage || getComputedStyle(bgEl).backgroundImage) : '';
      const m = bg.match(/url\(["']?(.*?)["']?\)/);
      if (m) avatar = m[1];
    }
    return { name, avatar };
  }

  // Writes only when something changed (no needless repaints)
  function paintSquare(el, d) {
    const key = d.img ? 'i' + d.img : 'e' + (d.emoji || '💬');
    if (el.dataset.paint === key) return;
    el.dataset.paint = key;
    if (d.img) { el.style.backgroundImage = `url("${d.img}")`; el.textContent = ''; }
    else { el.style.backgroundImage = ''; el.textContent = d.emoji || '💬'; }
    el.title = d.title + (d.sub ? ' — ' + d.sub : '');
  }

  // ---------- popup ----------
  function openPopup(actId, groups) {
    const d = describe(cache.get(actId));
    const likers = groups.get(actId) || [];
    document.querySelector('.alp-pop-bg')?.remove();

    const bg = document.createElement('div');
    bg.className = 'alp-pop-bg';
    bg.addEventListener('click', e => { if (e.target === bg) bg.remove(); });

    const pop = document.createElement('div');
    pop.className = 'alp-pop';

    const head = document.createElement('div');
    head.className = 'alp-pop-head';
    const cover = document.createElement('div');
    cover.className = 'alp-pop-cover';
    if (d.bigImg || d.img) cover.style.backgroundImage = `url("${d.bigImg || d.img}")`;
    else cover.textContent = d.emoji;

    const info = document.createElement('div');
    const title = document.createElement('div');
    title.className = 'alp-pop-title';
    if (d.url) {
      const a = document.createElement('a');
      a.href = d.url; a.textContent = d.title;
      title.appendChild(a);
    } else title.textContent = d.title;
    const sub = document.createElement('div');
    sub.className = 'alp-pop-sub';
    sub.textContent = d.sub;
    info.append(title, sub);
    if (d.actUrl) {
      const a = document.createElement('a');
      a.href = d.actUrl; a.textContent = 'Open activity →';
      a.style.cssText = 'display:inline-block;margin-top:8px;font-size:1.2rem;color:rgb(var(--color-blue,61,180,242))';
      info.appendChild(a);
    }
    head.append(cover, info);

    const lk = document.createElement('div');
    lk.className = 'alp-pop-likers';
    lk.textContent = `Liked by ${likers.length}`;

    pop.append(head, lk);
    likers.forEach(u => {
      const row = document.createElement('div');
      row.className = 'alp-liker';
      let av;
      if (u.avatar) { av = document.createElement('img'); av.src = u.avatar; }
      else { av = document.createElement('span'); av.className = 'alp-noav'; }
      const a = document.createElement('a');
      a.href = `/user/${encodeURIComponent(u.name)}/`;
      a.textContent = u.name;
      row.append(av, a);
      pop.appendChild(row);
    });

    bg.appendChild(pop);
    document.body.appendChild(bg);
  }

  document.addEventListener('keydown', e => {
    if (e.key === 'Escape') document.querySelector('.alp-pop-bg')?.remove();
  });

  // ---------- tab bar ----------
  function setText(el, s) { if (el.textContent !== s) el.textContent = s; }

  function buildTabs(container) {
    let bar = container.querySelector(':scope > .alp-tabs');
    if (bar) return bar;
    document.querySelectorAll('.alp-tabs').forEach(b => b.remove());
    bar = document.createElement('div');
    bar.className = 'alp-tabs';
    TABS.forEach(t => {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'alp-tab';
      b.dataset.tab = t.key;
      const label = document.createElement('span');
      label.textContent = t.label;
      const n = document.createElement('span');
      n.className = 'alp-n';
      n.title = 'New since you last opened this tab';
      b.append(label, n);
      b.addEventListener('click', () => {
        tab = t.key;
        try { localStorage.setItem(TAB_KEY, tab); } catch (e) { /* ignore */ }
        scan();
      });
      bar.appendChild(b);
    });
    const hint = document.createElement('div');
    hint.className = 'alp-hint';
    hint.hidden = true;
    bar.appendChild(hint);
    container.insertBefore(bar, container.firstChild);
    return bar;
  }

  // fresh: tab -> how many are new since you last opened it (the open tab shows none)
  function paintTabs(bar, fresh, hintText) {
    bar.querySelectorAll('.alp-tab').forEach(b => {
      const k = b.dataset.tab;
      const on = k === tab;
      if (b.classList.contains('alp-on') !== on) b.classList.toggle('alp-on', on);
      setText(b.querySelector('.alp-n'), on || !fresh[k] ? '' : String(fresh[k]));
    });
    const hint = bar.querySelector('.alp-hint');
    const show = !!hintText;
    if (hint.hidden === show) hint.hidden = !show;
    if (show) setText(hint, hintText);
  }

  // ---------- main scan ----------
  let currentGroups = new Map();

  function scan() {
    if (!isNotifPage()) return;
    loadCache();

    const notifs = [...document.querySelectorAll('.notification')];
    if (!notifs.length) return;
    const container = notifs[0].parentElement;

    const groups = new Map(); // actId -> [{name, avatar}]
    const order = [];
    const toFetch = [];
    const fresh = { likes: 0, msgs: 0, replies: 0, other: 0 };   // until the full lists arrive: AniList's unread rows
    let shown = 0;
    // The tabs show AniList's full list (our own rows) once it has arrived
    const fromServer = !!SERVER_TYPES[tab] && listReady(tab);

    notifs.forEach(n => {
      const kind = kindOf(n);
      if (n.classList.contains('unread')) fresh[kind]++;
      const off = tab !== 'all' && (fromServer || kind !== tab);
      if (n.hasAttribute('data-alp-off') !== off) n.toggleAttribute('data-alp-off', off);
      if (!off) shown++;

      let thumb = n.querySelector(':scope > .alp-thumb');
      // AniList reuses notification rows in place: drop a cover left on a row that is no longer a like
      const link = kind === 'likes' && n.querySelector('a[href*="/activity/"]');
      const m = link && link.getAttribute('href').match(/\/activity\/(\d+)/);
      if (!m) { thumb?.remove(); return; }
      const id = +m[1];

      if (!groups.has(id)) { groups.set(id, []); order.push(id); }
      const liker = getLiker(n);
      if (!groups.get(id).some(u => u.name === liker.name)) groups.get(id).push(liker);

      if (!cache.has(id)) toFetch.push(id);

      if (!thumb) {
        thumb = document.createElement('div');
        thumb.className = 'alp-thumb';
        thumb.textContent = '…';
        thumb.addEventListener('click', e => {
          e.preventDefault(); e.stopPropagation();
          openPopup(+thumb.dataset.act, currentGroups);
        });
        n.appendChild(thumb);
      }
      if (thumb.dataset.act !== String(id)) {
        thumb.dataset.act = id;
        delete thumb.dataset.paint;
        thumb.style.backgroundImage = '';
        thumb.textContent = '…';
      }
      if (cache.has(id)) paintSquare(thumb, describe(cache.get(id)));
    });

    if (fromServer) {
      // the covers and the strip follow the list that is on screen
      if (tab === 'likes') { groups.clear(); order.length = 0; }
      for (const n of lists[tab].items) {
        if (!n.activityId) continue;
        if (!cache.has(n.activityId)) toFetch.push(n.activityId);
        if (tab !== 'likes') continue;
        if (!groups.has(n.activityId)) { groups.set(n.activityId, []); order.push(n.activityId); }
        const g = groups.get(n.activityId);
        const name = (n.user && n.user.name) || 'Someone';
        if (!g.some(u => u.name === name)) g.push({ name, avatar: (n.user && n.user.avatar && n.user.avatar.medium) || null });
      }
    }

    currentGroups = groups;
    const bar = buildTabs(container);
    buildStrip(container, bar, order, groups);
    const strip = container.querySelector(':scope > .alp-strip');
    renderList(container, strip || bar);

    for (const k of Object.keys(SERVER_TYPES)) {
      fetchList(k);   // at most once a minute
      if (!listReady(k)) continue;
      const L = lists[k];
      const n = L.items.filter(x => x.createdAt > (getSeen()[k] || 0)).length;
      fresh[k] = n && n === L.items.length && L.more ? n + '+' : n;   // all 25 are new and there are more
    }

    let hint = '';
    if (fromServer) {
      shown = lists[tab].items.length;
      if (!shown) hint = 'Nothing here yet.';
    } else if (tab !== 'all' && shown === 0) {
      hint = 'None in the notifications loaded so far. Scroll down or use Load More for older ones.';
    }
    if (SERVER_TYPES[tab] && lists[tab] && lists[tab].failed) {
      hint = (hint ? hint + ' ' : '') + 'Couldn’t load the full list from AniList, so this shows only the loaded ones.';
    }
    paintTabs(bar, fresh, hint);
    if (toFetch.length) fetchActivities([...new Set(toFetch)]);
  }

  function buildStrip(container, bar, order, groups) {
    let strip = document.querySelector('.alp-strip');
    if (!order.length) { strip?.remove(); return; }

    if (!strip || strip.parentElement !== container) {
      strip?.remove();
      strip = document.createElement('div');
      strip.className = 'alp-strip';
    }
    if (bar.nextSibling !== strip) container.insertBefore(strip, bar.nextSibling);

    // The likes strip belongs to All and Likes only
    const hide = tab !== 'all' && tab !== 'likes';
    if (strip.hidden !== hide) strip.hidden = hide;

    // Rebuild only if contents changed
    const sig = order.map(id => `${id}:${groups.get(id).length}:${cache.has(id) ? 1 : 0}`).join('|');
    if (strip.dataset.sig === sig) return;
    strip.dataset.sig = sig;
    strip.textContent = '';

    const t = document.createElement('div');
    t.className = 'alp-strip-title';
    t.textContent = `What people liked (${order.length})`;
    strip.appendChild(t);

    order.forEach(id => {
      const item = document.createElement('div');
      item.className = 'alp-item';
      if (cache.has(id)) paintSquare(item, describe(cache.get(id)));
      else item.textContent = '…';
      const n = groups.get(id).length;
      if (n > 1) {
        const b = document.createElement('span');
        b.className = 'alp-badge';
        b.textContent = n;
        item.appendChild(b);
      }
      item.addEventListener('click', () => openPopup(id, currentGroups));
      strip.appendChild(item);
    });
  }

  // Throttle (not debounce): runs at most every 120ms but never gets pushed back
  // indefinitely while AniList keeps rendering
  let scanQueued = false;
  function scheduleScan() {
    if (scanQueued) return;
    scanQueued = true;
    setTimeout(() => { scanQueued = false; scan(); }, 120);
  }

  // ---------- watching (light) ----------
  // The DOM is only watched while the notifications page is open in a visible tab.
  // Everywhere else on AniList the script just checks the address once a second.
  const OURS = '.alp-thumb, .alp-strip, .alp-tabs, .alp-list, .alp-pop-bg';
  function ours(node) {
    const el = node && (node.nodeType === 1 ? node : node.parentElement);
    return !!(el && el.closest(OURS));
  }
  function relevant(m) {
    if (ours(m.target)) return false;
    const el = m.target.nodeType === 1 ? m.target : m.target.parentElement;
    if (el && el.closest('.notifications')) {
      if (m.type !== 'childList') return true;
      const nodes = [...m.addedNodes, ...m.removedNodes];
      return !nodes.length || nodes.some(x => x.nodeType !== 1 || !x.matches(OURS));
    }
    // the list itself appearing (page opened, feed switched)
    return [...m.addedNodes].some(x => x.nodeType === 1 && (x.classList.contains('notifications') || x.classList.contains('notification')));
  }

  let mo = null;
  function watch() {
    const on = isNotifPage() && !document.hidden;
    if (on && !mo) {
      mo = new MutationObserver(muts => { if (muts.some(relevant)) scheduleScan(); });
      mo.observe(document.body, { childList: true, subtree: true, characterData: true });
      scheduleScan();
    } else if (!on && mo) {
      mo.disconnect();
      mo = null;
      if (!isNotifPage()) document.querySelector('.alp-pop-bg')?.remove();
    } else if (on) {
      // safety net: list re-drawn without a mutation we noticed
      const first = document.querySelector('.notification');
      if (first && !first.parentElement.querySelector(':scope > .alp-tabs')) scheduleScan();
    }
  }
  setInterval(watch, 1000);
  document.addEventListener('visibilitychange', watch);
  window.addEventListener('popstate', watch);
  watch();
})();
