#!/usr/bin/env python3
# Find a track-playback device registration that makes Spotify serve the WIDEVINE
# cbcs variant (pssh systemid edef8ba9...) instead of FairPlay (94ce86fb...).
import asyncio, json, secrets, urllib.request, urllib.error, struct, uuid
import websockets

TOK = open('/tmp/claude-501/tok.txt').read().split('\n')
BEARER = TOK[0].strip(); CTOKEN = TOK[1].strip(); ACCESS = BEARER.replace('Bearer ', '')
SPC = "https://gae2-spclient.spotify.com"
CTX = "spotify:playlist:37i9dQZEVXbMDoHDwVN2tF"
WIDEVINE = uuid.UUID("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed")
FAIRPLAY = uuid.UUID("94ce86fb-07ff-4f43-adb8-93d2fa968ca2")

def http(method, url, body=None, hdrs=None):
    req = urllib.request.Request(url, data=body, method=method)
    req.add_header('authorization', BEARER); req.add_header('client-token', CTOKEN)
    req.add_header('content-type', 'application/json')
    for k, v in (hdrs or {}).items(): req.add_header(k, v)
    try:
        r = urllib.request.urlopen(req, timeout=25); return r.status, r.read()
    except urllib.error.HTTPError as e: return e.code, e.read()

VARIANTS = [
    ("android-chrome-cbcs", "web_player android 15;chrome 124;mobile",
     ["file_ids_mp3","file_ids_mp4_cbcs"]),
    ("android-native", "android 15;android_sdk;phone",
     ["file_ids_mp3","file_ids_mp4_cbcs"]),
    ("win-chrome-cbcs", "web_player windows 10;chrome 124;desktop",
     ["file_ids_mp3","file_ids_mp4_cbcs"]),
    ("android-mp4-plain", "web_player android 15;chrome 124;mobile",
     ["file_ids_mp3","file_ids_mp4"]),
    ("android-cenc", "web_player android 15;chrome 124;mobile",
     ["file_ids_mp3","file_ids_mp4_cenc"]),
]

async def try_variant(name, platform, formats):
    did = secrets.token_hex(20)
    async with websockets.connect(f"wss://dealer.spotify.com/?access_token={ACCESS}",
                                  open_timeout=15, max_size=None) as ws:
        conn = None
        for _ in range(5):
            m = json.loads(await asyncio.wait_for(ws.recv(), timeout=10))
            if 'Spotify-Connection-Id' in (m.get('headers') or {}):
                conn = m['headers']['Spotify-Connection-Id']; break
        if not conn: return name, "no conn_id"
        reg = {"device": {"brand": "spotify", "capabilities": {
                "change_volume": True, "enable_play_token": True, "supports_file_media_type": True,
                "play_token_lost_behavior": "pause", "disable_connect": False, "audio_podcasts": True,
                "video_playback": True, "manifest_formats": formats,
                "supports_preferred_media_type": True, "supports_playback_offsets": True,
                "supports_playback_speed": True},
             "device_id": did, "device_type": "smartphone", "metadata": {}, "model": "Spotifyre",
             "name": "Spotifyre", "platform_identifier": platform, "is_group": False,
             "is_public": False, "correlation_id": secrets.token_hex(8),
             "client_version": "harmony:4.82.0-04bdb077a"},
            "outro_endcontent_snooping": False, "connection_id": conn,
            "client_version": "harmony:4.82.0-04bdb077a", "volume": 65535}
        http("POST", f"{SPC}/track-playback/v1/devices", json.dumps(reg).encode())
        play = {"command": {"context": {"uri": CTX, "url": "context://" + CTX},
                "options": {"license": "premium", "skip_to": {"track_index": 0}},
                "play_origin": {"feature_identifier": "harmony", "feature_version": "4.82.0"},
                "logging_params": {"command_id": secrets.token_hex(16)}, "endpoint": "play"}}
        st, _ = http("POST", f"{SPC}/connect-state/v1/player/command/from/{did}/to/{did}",
                     json.dumps(play).encode(), {"x-spotify-connection-id": conn})
        for _ in range(15):
            try: raw = await asyncio.wait_for(ws.recv(), timeout=8)
            except asyncio.TimeoutError: break
            if 'file_ids_mp4' in raw:
                m = json.loads(raw)
                # find any file_ids_* array
                fids = []
                def walk(o):
                    if isinstance(o, dict):
                        for k, v in o.items():
                            if k.startswith('file_ids_') and isinstance(v, list) and v:
                                fids.append((k, v[0].get('file_id'), v[0].get('format')))
                            walk(v)
                    elif isinstance(o, list):
                        for v in o: walk(v)
                walk(m)
                if not fids: continue
                k, fid, fmt = fids[0]
                st2, b = http("GET", f"{SPC}/storage-resolve/v2/files/audio/interactive/{fmt}/{fid}?version=10000000&product=9&platform=39&alt=json")
                cdn = json.loads(b)['cdnurl'][0]
                req = urllib.request.Request(cdn); req.add_header('Range', 'bytes=0-4000')
                data = urllib.request.urlopen(req, timeout=20).read()
                i = data.find(b'pssh')
                sysid = uuid.UUID(bytes=data[i+8:i+24]) if i >= 0 else None
                drm = "WIDEVINE" if sysid == WIDEVINE else ("FAIRPLAY" if sysid == FAIRPLAY else str(sysid))
                return name, f"key={k} fmt={fmt} play={st} -> pssh={drm}"
        return name, "no file in stream"

async def main():
    for n, p, f in VARIANTS:
        try: name, res = await try_variant(n, p, f); print(f"[{name}] {res}")
        except Exception as e: print(f"[{n}] ERR {e}")

asyncio.run(main())
