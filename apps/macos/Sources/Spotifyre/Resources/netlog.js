// Spotifyre network oracle: hooks fetch + XMLHttpRequest and forwards every
// Spotify backend request/response to the native side, which writes a capture
// log. This is our own HAR generator — no DevTools. Used to diff what the real
// web player sends against what the Rust engine sends (esp. /playplay/v1/key,
// storage-resolve, metadata, and which file format/product the player uses).
(function () {
  "use strict";
  const TAG = "[spotifyre-netlog]";

  function interesting(url) {
    return (
      /spclient/.test(url) ||
      /playplay/.test(url) ||
      /storage-resolve/.test(url) ||
      /metadata\/4/.test(url) ||
      /audio\/interactive/.test(url) ||
      /melody/.test(url) ||
      /clienttoken/.test(url) ||
      /login5/.test(url) ||
      /gabo-receiver/.test(url) ||
      /seektables/.test(url)
    );
  }

  function post(entry) {
    try {
      window.webkit.messageHandlers.spotifyre.postMessage(entry);
    } catch (e) {
      console.log(TAG, "post failed", e);
    }
  }

  // Capture the web player's bearer token so native can call the Web API with
  // the same authenticated session (for playlists, queue, etc.).
  var tokenSignaled = false;
  function signalTokens() {
    // Fire once we have BOTH the bearer and the client-token — the native
    // FairPlay engine needs both to register/resolve/license.
    if (tokenSignaled) return;
    if (!window.__spotifyre_token || !window.__spotifyre_ctoken) return;
    tokenSignaled = true;
    try {
      window.webkit.messageHandlers.control.postMessage({
        type: "token_ready",
        bearer: window.__spotifyre_token,
        ctoken: window.__spotifyre_ctoken,
      });
    } catch (e) {}
  }
  function captureToken(headers) {
    try {
      for (const k in headers) {
        const lk = k.toLowerCase();
        if (lk === "authorization" && /bearer /i.test(headers[k])) {
          const t = headers[k];
          window.__spotifyre_token = t;
          if (window.top) window.top.__spotifyre_token = t;
        } else if (lk === "client-token" && headers[k]) {
          window.__spotifyre_ctoken = headers[k];
          if (window.top) window.top.__spotifyre_ctoken = headers[k];
        }
      }
      signalTokens();
    } catch (e) {}
  }

  function b64(buf) {
    try {
      const bytes = new Uint8Array(buf);
      let bin = "";
      for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
      return btoa(bin);
    } catch (e) {
      return null;
    }
  }

  // --- fetch hook ---
  const origFetch = window.fetch;
  window.fetch = async function (input, init) {
    const url = typeof input === "string" ? input : input.url;
    const method = (init && init.method) || (input && input.method) || "GET";
    let reqHeaders = {};
    try {
      const h = (init && init.headers) || (input && input.headers);
      if (h) {
        if (h.forEach) h.forEach((v, k) => (reqHeaders[k] = v));
        else Object.assign(reqHeaders, h);
      }
    } catch (e) {}
    let reqBody = null;
    try {
      const body = init && init.body;
      if (body instanceof ArrayBuffer) reqBody = b64(body);
      else if (body && body.buffer) reqBody = b64(body.buffer);
      else if (typeof body === "string") reqBody = "str:" + body.slice(0, 2048);
    } catch (e) {}

    captureToken(reqHeaders);
    const resp = await origFetch.apply(this, arguments);
    if (interesting(url)) {
      let respInfo = { status: resp.status };
      try {
        const clone = resp.clone();
        const buf = await clone.arrayBuffer();
        respInfo.body_b64 = b64(buf);
        respInfo.body_len = buf.byteLength;
      } catch (e) {}
      post({
        kind: "fetch",
        method,
        url,
        req_headers: reqHeaders,
        req_body: reqBody,
        resp: respInfo,
      });
    }
    return resp;
  };

  // --- XHR hook ---
  const XO = XMLHttpRequest.prototype.open;
  const XS = XMLHttpRequest.prototype.send;
  const XSH = XMLHttpRequest.prototype.setRequestHeader;
  XMLHttpRequest.prototype.open = function (method, url) {
    this.__sp = { method, url, headers: {} };
    return XO.apply(this, arguments);
  };
  XMLHttpRequest.prototype.setRequestHeader = function (k, v) {
    if (this.__sp) this.__sp.headers[k] = v;
    if (/^authorization$/i.test(k) && /bearer /i.test(v)) {
      window.__spotifyre_token = v;
      if (window.top) window.top.__spotifyre_token = v;
      signalTokens();
    } else if (/^client-token$/i.test(k) && v) {
      window.__spotifyre_ctoken = v;
      if (window.top) window.top.__spotifyre_ctoken = v;
      signalTokens();
    }
    return XSH.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function (body) {
    const sp = this.__sp;
    if (sp && interesting(sp.url)) {
      let reqBody = null;
      try {
        if (body instanceof ArrayBuffer) reqBody = b64(body);
        else if (body && body.buffer) reqBody = b64(body.buffer);
        else if (typeof body === "string") reqBody = "str:" + body.slice(0, 2048);
      } catch (e) {}
      this.addEventListener("load", function () {
        let respBody = null,
          len = 0;
        try {
          if (this.responseType === "arraybuffer") {
            respBody = b64(this.response);
            len = this.response.byteLength;
          } else if (this.responseText) {
            respBody = "str:" + this.responseText.slice(0, 2048);
            len = this.responseText.length;
          }
        } catch (e) {}
        post({
          kind: "xhr",
          method: sp.method,
          url: sp.url,
          req_headers: sp.headers,
          req_body: reqBody,
          resp: { status: this.status, body_b64: respBody, body_len: len },
        });
      });
    }
    return XS.apply(this, arguments);
  };

  console.log(TAG, "network oracle active");
})();
