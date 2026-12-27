// Spotifyre control bridge — prototype-hook edition (no data-testid).
//
// Injected at documentStart. Hooks HTMLMediaElement.prototype.play/pause to
// capture the live media element into window.__aria.el, then controls that
// element directly — so DOM selector drift can never break transport. Ads are
// detected via navigator.mediaSession.metadata and skipped by seeking the
// element to its tail (§9): a real skip the server registers, not a mute.
(function () {
  "use strict";
  const TAG = "[spotifyre-control]";
  const TAIL_SEC = 0.25;

  window.__aria = window.__aria || { el: null, els: [] };

  const MP = HTMLMediaElement.prototype;
  const origPlay = MP.play;
  const origPause = MP.pause;

  // The native ad-free engine is the ONLY audio source, so the web player must
  // be permanently silent — including its ads. Muting via a Swift-driven timer
  // tick fails in the background (WebKit throttles timers), so we silence
  // EVENT-DRIVEN instead: every time any media element starts to play or its
  // volume changes, force it muted synchronously. No timer → works even when the
  // app is backgrounded / running from the menu bar. __forceMute lets Swift turn
  // this off if the native engine is ever disabled.
  // DEFAULT OFF: the web player is the audible audio source. Only the ad-skip
  // logic mutes (during a detected ad). Swift flips this to true only once the
  // native engine is confirmed producing sound, so we never force silence.
  window.__forceMute = window.__forceMute === true;
  function silence(el) {
    if (!window.__forceMute || !el) return;
    try { if (!el.muted) el.muted = true; if (el.volume !== 0) el.volume = 0; } catch (e) {}
  }
  // Suppress autoplay until the user actually chooses something. On launch the
  // Spotify web player auto-resumes the context we loaded only for token capture;
  // this would play as surprise "startup songs". While __suppressPlay is on, we
  // PAUSE (never mute) any media that tries to start, stopping it instantly at the
  // source with no audible burst. Swift sets __suppressPlay=false on a real play.
  window.__suppressPlay = window.__suppressPlay !== false;
  function suppress(el) {
    if (!window.__suppressPlay || !el) return false;
    try { el.pause(); if (!el.paused) el.pause(); } catch (e) {}
    return true;
  }
  // Capture-phase listeners catch non-bubbling media events from EVERY element,
  // including ad elements created later and in sub-frames of this document.
  document.addEventListener("play", function (e) {
    var t = e.target; if (!t || !/AUDIO|VIDEO/.test(t.tagName || "")) return;
    if (suppress(t)) return;   // pre-play autoplay — stop it, don't mute
    silence(t);
  }, true);
  document.addEventListener("volumechange", function (e) {
    var t = e.target; if (t && /AUDIO|VIDEO/.test(t.tagName || "")) silence(t);
  }, true);

  function capture(el) {
    window.__aria.el = el;
    silence(el);
    if (!window.__aria.els.includes(el)) {
      window.__aria.els.push(el);
      console.log(TAG, "captured media element", el.tagName);
    }
  }

  MP.play = function () {
    capture(this);
    silence(this);
    return origPlay.apply(this, arguments);
  };
  MP.pause = function () {
    capture(this);
    return origPause.apply(this, arguments);
  };

  // Deep query that pierces open shadow roots (Spotify uses web components).
  function deepFindMedia() {
    const found = [];
    const walk = (root) => {
      if (!root) return;
      let els;
      try {
        els = root.querySelectorAll("video, audio");
      } catch (e) {
        els = [];
      }
      els.forEach((e) => found.push(e));
      const all = root.querySelectorAll ? root.querySelectorAll("*") : [];
      all.forEach((node) => {
        if (node.shadowRoot) walk(node.shadowRoot);
      });
    };
    walk(document);
    return found;
  }

  function el() {
    const a = window.__aria;
    if (a.el && a.el.isConnected) return a.el;
    const deep = deepFindMedia();
    return deep.length ? deep[deep.length - 1] : null;
  }

  function meta() {
    try {
      return (navigator.mediaSession && navigator.mediaSession.metadata) || null;
    } catch (e) {
      return null;
    }
  }

  // Ad detection — multi-signal so Spotify can't slip an ad past one check, but
  // conservative so a real track is NEVER mistaken for an ad (which would mute /
  // skip music). We require an explicit ad marker; a merely-missing title does
  // not count on its own.
  //
  // Signal A (strongest): the now-playing widget shows "Advertisement", or there
  //   is an explicit ad element / "Visit Advertiser" affordance in the DOM.
  // Signal B: mediaSession metadata title matches /advert/.
  // Signal C: document.title flips to "Advertisement".
  // Signal D (weak, needs corroboration): the now-playing bar has NO track link
  //   (/track/ href) while media is actively playing — Spotify ads carry no
  //   track link. Only trusted when combined with A/B/C-ish context.
  function adByDom() {
    try {
      // Explicit ad markers seen in the free web player.
      if (document.querySelector(
        '[data-testid="context-item-info-ad"],' +
        '[data-testid="now-playing-bar-ad"],' +
        'a[href*="/advertising"],' +
        '[aria-label*="Advertisement" i]'
      )) return true;
      const bar = document.querySelector(
        '[data-testid="now-playing-widget"],[data-testid="now-playing-bar"]'
      );
      if (bar && /\badvertisement\b/i.test(bar.textContent || "")) return true;
    } catch (e) {}
    return false;
  }
  function hasTrackLink() {
    try {
      const bar = document.querySelector(
        '[data-testid="now-playing-widget"],[data-testid="now-playing-bar"]'
      );
      const scope = bar || document;
      return !!scope.querySelector('a[href^="/track/"],a[href^="/episode/"]');
    } catch (e) { return true; } // assume a track if we can't tell (fail safe)
  }
  // The spotify:track:<id> URI of whatever the now-playing bar is showing, or
  // "" during an ad / when unavailable. The native engine mirrors this so it
  // plays the same real track the (muted) web player advanced to — ad-free.
  function currentTrackUri() {
    try {
      const bar = document.querySelector(
        '[data-testid="now-playing-widget"],[data-testid="now-playing-bar"]'
      );
      const scope = bar || document;
      // The now-playing track link. Spotify may render href as "/track/<id>" or
      // a full "https://open.spotify.com/track/<id>" — match on contains, and
      // pull the id out either way. Prefer the context-item link if present.
      let a = scope.querySelector('a[data-testid="context-item-link"][href*="/track/"]')
           || scope.querySelector('a[href*="/track/"]');
      let href = a && a.getAttribute("href");
      if (!href) {
        // Fallback: the whole document's now-playing context link.
        a = document.querySelector('a[data-testid="context-item-link"][href*="/track/"]');
        href = a && a.getAttribute("href");
      }
      if (!href) return "";
      const m = href.match(/\/track\/([A-Za-z0-9]+)/);
      return m ? "spotify:track:" + m[1] : "";
    } catch (e) { return ""; }
  }
  function isAd() {
    const m = meta();
    const title = (m && m.title) || "";
    const dtitle = (document.title || "").toLowerCase();
    // A / B / C: explicit markers — trusted outright.
    if (adByDom()) return true;
    if (/advert/i.test(title)) return true;
    if (dtitle.includes("advertisement")) return true;
    // D: corroborated "no track link while playing". Spotify's audio ads show no
    // /track/ link in the now-playing bar; a real track always has one. Requires
    // media actively playing AND no mediaSession track title, so an inter-track
    // gap or a momentary metadata blank on a real song won't false-positive.
    const e = el();
    if (e && !e.paused && !m && !hasTrackLink() && (dtitle.startsWith("spotify"))) {
      return true;
    }
    return false;
  }

  let adHandled = false;
  let lastSkipAt = 0;

  // Stall detection: Spotify's progress UI keeps ticking during a network stall
  // even though no audio is coming out. We watch the real media element's
  // currentTime — if it's supposed to be playing but hasn't advanced for a
  // moment, we treat it as NOT playing so the bar freezes and the icon flips.
  let lastCT = -1, lastCTStamp = 0, stalled = false;
  function updateStall(e) {
    const now = Date.now();
    if (!e) { stalled = false; lastCT = -1; return; }
    const ct = e.currentTime || 0;
    if (e.paused) { stalled = false; lastCT = ct; lastCTStamp = now; return; }
    if (lastCT < 0) { lastCT = ct; lastCTStamp = now; stalled = false; return; }
    if (Math.abs(ct - lastCT) > 0.02) { lastCT = ct; lastCTStamp = now; stalled = false; }
    else if (now - lastCTStamp > 1500) { stalled = true; } // playing but frozen
  }

  // Repeatable ad escape. Called every tick while an ad is detected, because a
  // single tail-seek is not enough: Spotify can reset the ad's currentTime after
  // we seek, so we must keep seeking until the ad element genuinely ends. We also
  // mute immediately (restored when the ad clears) so no ad audio leaks even for
  // the moment before the seek lands, and fall back to clicking Next if a run of
  // seeks never moves the position (an unseekable ad).
  let adWasMuted = null;       // the element's muted state before we forced mute
  let adSkipTries = 0;         // consecutive seek attempts within this ad
  let adSeekLastPos = -1;      // to detect a seek that won't stick
  function tailSkipAd() {
    const e = el();
    if (!e) return;
    // Mute for the duration of the ad (remember prior state to restore).
    if (adWasMuted === null) { adWasMuted = e.muted; }
    try { e.muted = true; } catch (err) {}
    if (!isFinite(e.duration) || e.duration <= 1) return;
    const target = Math.max(0, e.duration - TAIL_SEC);
    // If we're already at the tail, nothing more to do (let it end → next track).
    if (e.currentTime >= target - 0.05) return;
    const now = Date.now();
    if (now - lastSkipAt < 250) return; // §9 dwell guard
    lastSkipAt = now;
    try {
      e.currentTime = target;
      adSkipTries++;
      post({ type: "ad_skipped", durationMs: Math.round(e.duration * 1000) });
      console.log(TAG, "ad tail-seek", e.currentTime.toFixed(2), "/", e.duration.toFixed(2), "try", adSkipTries);
    } catch (err) {
      console.log(TAG, "tail-seek failed", err);
    }
    // Unseekable ad (position not advancing after several tries) → skip via Next.
    if (adSkipTries >= 4) {
      if (Math.abs(e.currentTime - adSeekLastPos) < 0.05) {
        console.log(TAG, "ad won't seek — clicking Next");
        click(nextBtn());
      }
      adSeekLastPos = e.currentTime;
      adSkipTries = 0;
    }
  }
  function adCleared() {
    const e = el();
    // When the native engine owns audio (__forceMute), NEVER restore the element
    // to unmuted — the web player must stay silent at all times, or the next real
    // track would play aloud alongside native. Only restore prior state when we
    // are actually using the web player for audio.
    if (e && adWasMuted !== null && !window.__forceMute) {
      try { e.muted = adWasMuted; } catch (err) {}
    }
    adWasMuted = null; adSkipTries = 0; adSeekLastPos = -1;
  }

  // Parse "m:ss" / "h:mm:ss" into seconds.
  function parseClock(s) {
    if (!s) return null;
    const p = s.trim().split(":").map(Number);
    if (!p.length || p.some(isNaN)) return null;
    return p.length === 3 ? p[0] * 3600 + p[1] * 60 + p[2] : p.length === 2 ? p[0] * 60 + p[1] : p[0];
  }
  // Position/duration straight from the player's own now-playing bar — the most
  // reliable source (always present in the main frame, matches what the user
  // sees, independent of which frame owns the media element). Falls back to the
  // progress slider's aria values, then the media element.
  function domTimes() {
    const posEl = document.querySelector('[data-testid="playback-position"]');
    const durEl = document.querySelector('[data-testid="playback-duration"]');
    let pos = posEl ? parseClock(posEl.textContent) : null;
    let dur = durEl ? parseClock(durEl.textContent) : null;
    const slider = progressBar();
    if ((pos == null || dur == null) && slider) {
      const now = parseFloat(slider.getAttribute("aria-valuenow"));
      const max = parseFloat(slider.getAttribute("aria-valuemax"));
      if (pos == null && isFinite(now)) pos = now;
      if (dur == null && isFinite(max)) dur = max;
    }
    return { pos, dur };
  }

  function readState() {
    const e = el();
    const m = meta();
    const ad = isAd();
    let title = "", artist = "", artwork = "";
    if (m) {
      title = m.title || "";
      artist = m.artist || "";
      if (m.artwork && m.artwork.length) artwork = m.artwork[m.artwork.length - 1].src || "";
    }
    updateStall(e);
    // Playing state: prefer the transport button's label ("Pause" shows while
    // playing), but if THIS frame owns the media element and it's paused or
    // stalled, trust that — so a network stall shows as paused, not playing.
    let playing = e ? !e.paused : false;
    const pb = document.querySelector('[data-testid="control-button-playpause"]');
    if (pb) {
      const lbl = (pb.getAttribute("aria-label") || "").toLowerCase();
      if (lbl.includes("pause")) playing = true;
      else if (lbl.includes("play")) playing = false;
    }
    if (e && (e.paused || stalled)) playing = false;

    // Position/duration: prefer the real media element's currentTime/duration —
    // it FREEZES during a stall (the DOM clock does not), keeping the bar honest
    // and tightly synced. Fall back to the player's displayed time only when this
    // frame has no media element.
    const dt = domTimes();
    let posMs, durMs;
    if (e) {
      posMs = Math.round((e.currentTime || 0) * 1000);
      durMs = isFinite(e.duration) && e.duration > 0
        ? Math.round(e.duration * 1000)
        : (dt.dur != null ? Math.round(dt.dur * 1000) : 0);
    } else {
      posMs = dt.pos != null ? Math.round(dt.pos * 1000) : 0;
      durMs = dt.dur != null ? Math.round(dt.dur * 1000) : 0;
    }
    return {
      type: "state",
      title: ad ? "Advertisement" : title,
      artist: ad ? "" : artist,
      artwork,
      isAd: ad,
      playing: playing,
      stalled: stalled,
      positionMs: posMs,
      durationMs: durMs,
      hasMedia: !!e,
      href: location.href,
      isTop: window === window.top,
      mediaCount: deepFindMedia().length,
    };
  }

  function post(o) {
    try {
      window.webkit.messageHandlers.control.postMessage(o);
    } catch (e) {}
  }

  function tick() {
    const hasEl = !!el();
    // Only the top frame (metadata) and frames that own a media element post —
    // keeps recaptcha/blank frames from flooding native with empty state.
    if (!hasEl && window !== window.top) return;
    if (isAd()) {
      adHandled = true;
      tailSkipAd();            // re-seek every tick until the ad truly ends
    } else {
      if (adHandled) adCleared(); // restore mute state once the ad is gone
      adHandled = false;
    }
    post(readState());
  }

  // Execute a command on THIS frame's media element (no-op if none here).
  // Transport goes through the web player's OWN controls (its data-testid
  // buttons) — clicking them drives Spotify's real player controller. Poking the
  // raw media element does NOT (Spotify re-syncs it). Seek still uses the element.
  // Find the web player's transport buttons robustly (testid first, then
  // aria-label fallbacks for locale/DOM drift).
  function playBtn() {
    return (
      document.querySelector('[data-testid="control-button-playpause"]') ||
      document.querySelector('button[aria-label="Play"]') ||
      document.querySelector('button[aria-label="Pause"]') ||
      document.querySelector('button[data-testid="play-button"]')
    );
  }
  function nextBtn() {
    return (
      document.querySelector('[data-testid="control-button-skip-forward"]') ||
      document.querySelector('button[aria-label="Next"]')
    );
  }
  function prevBtn() {
    return (
      document.querySelector('[data-testid="control-button-skip-back"]') ||
      document.querySelector('button[aria-label="Previous"]')
    );
  }
  function click(b) {
    if (b && !b.disabled) { b.click(); return true; }
    return false;
  }

  // Seeking/volume must go through the web player's OWN progress & volume bars —
  // setting the media element's currentTime/volume directly is ignored by
  // Spotify's MSE pipeline (and the element may live in another frame). We click
  // the bar at the target fraction, exactly like a user dragging it. The target
  // fraction is computed natively (Swift always has position+duration), so this
  // frame needs no media element at all.
  function progressBar() {
    return (
      document.querySelector('[data-testid="playback-progressbar"]') ||
      document.querySelector('[data-testid="progress-bar"]') ||
      document.querySelector('div[data-testid="playback-position"]')
    );
  }
  function volumeBar() {
    return (
      document.querySelector('[data-testid="volume-bar"]') ||
      document.querySelector('button[aria-label*="olume"] ~ * [data-testid]') ||
      document.querySelector('[aria-label="Volume"]')
    );
  }
  function fireAt(target, x, y) {
    const base = { bubbles: true, cancelable: true, clientX: x, clientY: y, view: window };
    const P = (type, buttons) => { try { return new PointerEvent(type, Object.assign({ pointerId: 1, isPrimary: true, pointerType: "mouse", button: 0, buttons: buttons }, base)); } catch (e) { return null; } };
    const M = (type, buttons) => new MouseEvent(type, Object.assign({ button: 0, buttons: buttons }, base));
    // Press on the bar...
    const pd = P("pointerdown", 1); if (pd) target.dispatchEvent(pd);
    target.dispatchEvent(M("mousedown", 1));
    // ...but encore sliders attach move/up to `document` while dragging, so the
    // release must be dispatched there (and on the target) to commit the seek.
    const pm = P("pointermove", 1); if (pm) { document.dispatchEvent(pm); target.dispatchEvent(pm); }
    const pu = P("pointerup", 0); if (pu) { document.dispatchEvent(pu); target.dispatchEvent(pu); }
    document.dispatchEvent(M("mouseup", 0));
    target.dispatchEvent(M("mouseup", 0));
    target.dispatchEvent(M("click", 0));
  }
  function clickBarAt(bar, frac) {
    if (!bar) return false;
    const r = bar.getBoundingClientRect();
    if (!r.width || !r.height) return false;
    frac = Math.max(0, Math.min(1, frac));
    const x = r.left + r.width * frac;
    const y = r.top + r.height / 2;
    const target = document.elementFromPoint(x, y) || bar;
    fireAt(target, x, y);
    return true;
  }

  function doCmd(cmd, arg) {
    switch (cmd) {
      case "play":
      case "pause":
      case "playpause":
        return click(playBtn());
      case "next":
        return click(nextBtn());
      case "prev":
        return click(prevBtn());
      // arg is a per-mille position (0..1000) computed natively. Seek by BOTH:
      // (1) if this frame owns the media element, set currentTime directly (the
      //     method proven to work by the ad tail-skip), and
      // (2) click the player's progress bar at that fraction (works in the main
      //     frame that holds the bar).
      // __spotifyre_cmd also broadcasts seeks to every frame, so the media-owning
      // frame always gets (1) even when the command starts in the main frame.
      case "seekfrac": {
        const frac = Math.max(0, Math.min(1, (arg || 0) / 1000));
        let done = false;
        const e = el();
        if (e && isFinite(e.duration) && e.duration > 0) {
          try { e.currentTime = frac * e.duration; done = true; } catch (err) {}
        }
        if (clickBarAt(progressBar(), frac)) done = true;
        return done;
      }
      case "seek": { // legacy ms form
        const e = el();
        if (e && isFinite(e.duration) && e.duration > 0) {
          clickBarAt(progressBar(), ((arg || 0) / 1000) / e.duration);
          e.currentTime = (arg || 0) / 1000;
          return true;
        }
        return false;
      }
      // arg is a percentage (0..100) — click the volume bar, fallback to element.
      case "vol": {
        if (clickBarAt(volumeBar(), (arg || 0) / 100)) return true;
        const e = el();
        if (e) { e.volume = Math.max(0, Math.min(1, (arg || 0) / 100)); return true; }
        return false;
      }
    }
    return false;
  }

  // The media element lives in a subframe; native can only evaluate JS in the
  // main frame. So we broadcast the command to every frame via postMessage, and
  // the frame that actually holds the element acts on it.
  window.addEventListener("message", function (ev) {
    const d = ev.data;
    if (d && d.__spotifyre_cmd) doCmd(d.cmd, d.arg);
  });

  function broadcast(cmd, arg) {
    const msg = { __spotifyre_cmd: 1, cmd: cmd, arg: arg };
    const visit = (w) => {
      try { w.postMessage(msg, "*"); } catch (e) {}
      try {
        for (let i = 0; i < w.frames.length; i++) visit(w.frames[i]);
      } catch (e) {}
    };
    visit(window.top);
  }

  // Native entry point (runs in the MAIN frame, where the transport buttons
  // live). Act locally first — that's what reliably controls the player — then
  // broadcast so a media-owning subframe can handle seek.
  window.__spotifyre_cmd = function (cmd, arg) {
    const done = doCmd(cmd, arg);
    // Seeks must reach the frame that owns the media element (it may not be this
    // one), so always broadcast them; other commands only broadcast if unhandled.
    const isSeek = cmd === "seekfrac" || cmd === "seek" || cmd === "vol";
    if (!done || isSeek) broadcast(cmd, arg);
    return done;
  };

  // One-shot diagnostic: reports what the seek/volume/time DOM looks like, so we
  // can confirm the selectors against the live player. Returns JSON.
  window.__spotifyre_seekdiag = function () {
    const d = { href: location.href, isTop: window === window.top };
    const pbar = progressBar();
    const vbar = volumeBar();
    const posEl = document.querySelector('[data-testid="playback-position"]');
    const durEl = document.querySelector('[data-testid="playback-duration"]');
    d.progressbar = pbar ? { tag: pbar.tagName, testid: pbar.getAttribute("data-testid"), role: pbar.getAttribute("role"), aria: pbar.getAttribute("aria-valuenow") + "/" + pbar.getAttribute("aria-valuemax"), rect: pbar.getBoundingClientRect() } : null;
    d.volumebar = vbar ? { tag: vbar.tagName, testid: vbar.getAttribute("data-testid"), rect: vbar.getBoundingClientRect() } : null;
    d.posText = posEl ? posEl.textContent : null;
    d.durText = durEl ? durEl.textContent : null;
    const e = el();
    d.media = e ? { currentTime: e.currentTime, duration: e.duration, paused: e.paused } : null;
    d.mediaCount = deepFindMedia().length;
    return JSON.stringify(d);
  };

  // Read the user's library straight from the web player's rendered DOM — no API,
  // no rate limits, always matches what the player shows. (api.spotify.com/v1
  // rate-limits the web player's token; the player uses pathfinder/spclient.)
  function scrapeLibrary(root) {
    const seen = {};
    const out = [];
    root
      .querySelectorAll('a[href^="/playlist/"], a[href^="/album/"], a[href^="/artist/"]')
      .forEach(function (a) {
        const href = a.getAttribute("href") || "";
        const parts = href.split("/");
        const kind = parts[1];
        const id = parts[2];
        if (!id || seen[id]) return;
        const name = (a.getAttribute("aria-label") || a.textContent || "").trim();
        if (!name || name.length > 90) return;
        const img = a.querySelector("img");
        seen[id] = 1;
        out.push({ uri: "spotify:" + kind + ":" + id, name: name, image: img ? img.src : "" });
      });
    return out;
  }

  // Diagnostic: find containers that hold several playlist links, report their
  // data-testid / aria-label so we can scope the library scrape precisely.
  window.__spotifyre_dom_probe = function () {
    const cands = [];
    document.querySelectorAll("div,nav,aside,section,ul").forEach(function (el) {
      const n = el.querySelectorAll('a[href^="/playlist/"]').length;
      if (n >= 3 && el.querySelectorAll('a[href^="/playlist/"]').length < 200) {
        const tid = el.getAttribute("data-testid");
        const al = el.getAttribute("aria-label");
        if (tid || al) cands.push({ n: n, testid: tid, aria: al, tag: el.tagName });
      }
    });
    return JSON.stringify(cands.slice(0, 12));
  };

  window.__spotifyre_dom_library = function () {
    // Prefer the "Your Library" nav container; fall back to the whole document
    // if it isn't found or yields too little.
    const root =
      document.querySelector('[data-testid="rootlist"]') ||
      document.querySelector('[aria-label="Your Library"]') ||
      document.querySelector('nav[aria-label*="Library"]');
    let out = root ? scrapeLibrary(root) : [];
    if (out.length < 3) out = scrapeLibrary(document);
    return JSON.stringify(out.slice(0, 60));
  };

  // Read "next in queue" from the now-playing queue panel if present.
  window.__spotifyre_dom_queue = function () {
    const out = [];
    document
      .querySelectorAll('[aria-label="Next in queue"] [role="row"], [data-testid="queue"] [role="row"]')
      .forEach(function (row) {
        const t = row.querySelector('a[href^="/track/"]');
        if (t) out.push({ title: (t.textContent || "").trim(), artist: "" });
      });
    return JSON.stringify(out.slice(0, 30));
  };

  // The authoritative up-next queue, from the Web API (not the DOM panel, which
  // is only populated when the queue view is open). Returns upcoming tracks.
  window.__spotifyre_queue_get = async function () {
    const tok = window.__spotifyre_token || (window.top && window.top.__spotifyre_token);
    if (!tok) return "[]";
    try {
      const r = await fetch("https://api.spotify.com/v1/me/player/queue", {
        headers: { authorization: tok }, credentials: "include",
      });
      if (!r.ok) return "[]";   // Web API is 429'd for the web token; no queue here
      const j = await r.json();
      const q = (j.queue || []).slice(0, 40).map(function (t) {
        return { title: t.name || "", artist: ((t.artists || [])[0] || {}).name || "" };
      });
      return JSON.stringify(q);
    } catch (e) { return "[]"; }
  };

  // Add a track to the web player's queue. Native mirrors whatever the web
  // player resolves next, so a queued track plays ad-free when it comes up.
  window.__spotifyre_queue_add = async function (uri) {
    const tok = window.__spotifyre_token || (window.top && window.top.__spotifyre_token);
    if (!tok) return "no-token";
    try {
      const r = await fetch(
        "https://api.spotify.com/v1/me/player/queue?uri=" + encodeURIComponent(uri),
        { method: "POST", headers: { authorization: tok }, credentials: "include" }
      );
      return "add:" + r.status;
    } catch (e) { return "err:" + e; }
  };

  // Native search: navigate the web player to the search results for a query.
  window.__spotifyre_search = function (q) {
    location.assign("https://open.spotify.com/search/" + encodeURIComponent(q));
    return "ok";
  };

  // Call the Spotify Web API with the web player's own bearer token so native
  // can render playlists/queue. Returns a Promise<string> (use callAsyncJavaScript).
  window.__spotifyre_api = async function (path) {
    const tok = window.__spotifyre_token || (window.top && window.top.__spotifyre_token);
    if (!tok) return JSON.stringify({ error: "no token yet" });
    try {
      const r = await fetch("https://api.spotify.com/v1/" + path, {
        headers: { authorization: tok, "content-type": "application/json" },
        credentials: "include",
      });
      const text = await r.text();
      return JSON.stringify({ status: r.status, body: text });
    } catch (e) {
      return JSON.stringify({ error: "" + e });
    }
  };

  // Transfer playback to this web player and play a context (playlist/album/track).
  window.__spotifyre_play_uri = async function (uri) {
    const tok = window.__spotifyre_token || (window.top && window.top.__spotifyre_token);
    if (!tok) return "no-token";
    const body = uri.includes(":track:")
      ? JSON.stringify({ uris: [uri] })
      : JSON.stringify({ context_uri: uri });
    try {
      const r = await fetch("https://api.spotify.com/v1/me/player/play", {
        method: "PUT",
        headers: { authorization: tok, "content-type": "application/json" },
        credentials: "include",
        body: body,
      });
      return "play:" + r.status;
    } catch (e) {
      return "err:" + e;
    }
  };

  // Auto-play helper: click the first big play affordance once the page is ready,
  // used by native to start a queued playlist with zero user clicks (autoplay is
  // enabled natively via mediaTypesRequiringUserActionForPlayback=[]).
  window.__spotifyre_autostart = function () {
    // Autostart only runs for a real user play, so lift autoplay suppression here
    // too — a page navigation reloads this script with __suppressPlay back on, and
    // without this the play below would be paused at the source.
    window.__suppressPlay = false;
    const media = deepFindMedia();
    const diag = { media: media.length, iframes: document.querySelectorAll("iframe").length };
    const e = el();
    if (e) {
      diag.action = e.paused ? "play-media" : "already-playing";
      if (e.paused) { try { e.play(); } catch (err) { diag.err = "" + err; } }
      return JSON.stringify(diag);
    }
    // No media element yet — click the MAIN context play affordance to make the
    // player create one. Prefer the big action-bar play button (the one that
    // plays the whole playlist/album), NOT a per-row track play button — clicking
    // a row button would start the wrong track. Fall back to a generic match only
    // if the specific one isn't found.
    const main =
      document.querySelector('[data-testid="action-bar-row"] [data-testid="play-button"]') ||
      document.querySelector('[data-testid="play-button"]') ||
      document.querySelector('button[aria-label^="Play"]');
    if (main) {
      main.click();
      diag.action = "clicked:" + (main.getAttribute("aria-label") || main.getAttribute("title") || "play-button");
    } else {
      diag.action = "no-target";
    }
    return JSON.stringify(diag);
  };

  // One-time FairPlay EME capability probe (top frame only, to avoid spam).
  if (window === window.top)
  (function probeEME() {
    const report = (supported, detail) =>
      post({ type: "eme", supported: supported, detail: "" + detail });
    try {
      const legacy = typeof window.WebKitMediaKeys !== "undefined"
        && window.WebKitMediaKeys.isTypeSupported
        && window.WebKitMediaKeys.isTypeSupported("com.apple.fps.1_0", "video/mp4");
      if (navigator.requestMediaKeySystemAccess) {
        navigator
          .requestMediaKeySystemAccess("com.apple.fps.1_0", [
            {
              initDataTypes: ["sinf", "cenc", "keyids"],
              audioCapabilities: [{ contentType: 'audio/mp4; codecs="mp4a.40.2"' }],
            },
          ])
          .then(() => report(true, "requestMediaKeySystemAccess ok; legacy=" + legacy))
          .catch((e) => report(!!legacy, "rmksa rejected (" + e.name + "); legacy=" + legacy));
      } else {
        report(!!legacy, "no requestMediaKeySystemAccess; legacy=" + legacy);
      }
    } catch (e) {
      report(false, "probe error " + e);
    }
  })();

  console.log(TAG, "control bridge (prototype hook) active");
  setInterval(tick, 500);
})();
