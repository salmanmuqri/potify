// Spotifyre EME shim (Android) — makes the web player believe Widevine EME is
// available so it proceeds to declare Widevine to the backend and resolve the
// encrypted stream (track-playback + storage-resolve). The WebView has no real
// Widevine CDM, so actual decryption still fails — but by then the Widevine CDN
// url has been fetched (captured by netlog.js) and native ExoPlayer plays it.
(function () {
  "use strict";
  if (!/open\.spotify\.com/.test(location.hostname)) return;
  var TAG = "[spfyre-eme]";
  function log() { try { console.log.apply(console, [TAG].concat([].slice.call(arguments))); } catch (e) {} }

  function FakeSession(sessionType) {
    var self = new EventTarget();
    self.sessionId = "";
    self.expiration = NaN;
    self.closed = new Promise(function () {});
    self.keyStatuses = new Map();
    self.generateRequest = function (initDataType, initData) {
      self.sessionId = "spfyre-" + Math.random().toString(36).slice(2);
      log("generateRequest", initDataType, initData && (initData.byteLength || initData.length));
      setTimeout(function () {
        try {
          var e = new Event("message");
          e.messageType = "license-request";
          e.message = (initData && initData.slice) ? initData.slice(0) : new Uint8Array([0]).buffer;
          self.dispatchEvent(e);
        } catch (err) { log("msg err", err); }
      }, 0);
      return Promise.resolve();
    };
    self.load = function () { return Promise.resolve(false); };
    self.update = function (r) { log("update", r && r.byteLength); return Promise.resolve(); };
    self.close = function () { return Promise.resolve(); };
    self.remove = function () { return Promise.resolve(); };
    return self;
  }
  function FakeKeys() {
    this.createSession = function (t) { return FakeSession(t || "temporary"); };
    this.setServerCertificate = function (c) { log("setServerCertificate", c && c.byteLength); return Promise.resolve(true); };
  }
  function FakeAccess(ks, cfgs) {
    this.keySystem = ks;
    this._c = (cfgs && cfgs[0]) || {};
    var self = this;
    this.getConfiguration = function () {
      var c = self._c;
      return {
        label: c.label,
        initDataTypes: c.initDataTypes || ["cenc"],
        audioCapabilities: c.audioCapabilities || [{ contentType: 'audio/mp4;codecs="mp4a.40.2"', robustness: "SW_SECURE_CRYPTO" }],
        videoCapabilities: c.videoCapabilities || [],
        distinctiveIdentifier: "not-allowed",
        persistentState: c.persistentState || "not-allowed",
        sessionTypes: c.sessionTypes || ["temporary"]
      };
    };
    this.createMediaKeys = function () { return Promise.resolve(new FakeKeys()); };
  }

  var orig = navigator.requestMediaKeySystemAccess && navigator.requestMediaKeySystemAccess.bind(navigator);
  navigator.requestMediaKeySystemAccess = function (ks, cfgs) {
    if (/widevine/i.test(ks)) { log("fake access", ks); return Promise.resolve(new FakeAccess(ks, cfgs)); }
    return orig ? orig(ks, cfgs) : Promise.reject(new Error("no eme"));
  };
  try {
    var mp = HTMLMediaElement.prototype;
    mp.setMediaKeys = function (mk) { log("setMediaKeys"); this._spfyreMK = mk; return Promise.resolve(); };
  } catch (e) { log("setMediaKeys patch err", e); }

  log("EME shim active");
})();
