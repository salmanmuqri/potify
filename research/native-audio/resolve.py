#!/usr/bin/env python3
# Prototype: resolve a Spotify track to its Widevine (mp4_cbcs) file_id + CDN url
# using the web session token, by driving the JSON Connect/track-playback flow.
import asyncio, json, os, secrets, urllib.request, urllib.error, sys
import websockets

TOK = open('/tmp/claude-501/tok.txt').read().split('\n')
BEARER = TOK[0].strip(); CTOKEN = TOK[1].strip()
ACCESS = BEARER.replace('Bearer ', '')
DEVICE_ID = secrets.token_hex(20)
SPC = "https://gae2-spclient.spotify.com"
CTX = "spotify:playlist:37i9dQZEVXbMDoHDwVN2tF"  # Top 50 Global

def http(method, url, headers, body=None):
    req = urllib.request.Request(url, data=body, method=method)
    for k, v in headers.items(): req.add_header(k, v)
    try:
        r = urllib.request.urlopen(req, timeout=25)
        return r.status, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()
    except Exception as e:
        return -1, str(e).encode()

def auth(extra=None):
    h = {'authorization': BEARER, 'client-token': CTOKEN,
         'accept': 'application/json', 'content-type': 'application/json'}
    if extra: h.update(extra)
    return h

async def main():
    url = f"wss://dealer.spotify.com/?access_token={ACCESS}"
    async with websockets.connect(url, open_timeout=15, max_size=None, ping_interval=15) as ws:
        # 1) get connection_id from the pusher message
        conn_id = None
        for _ in range(5):
            msg = json.loads(await asyncio.wait_for(ws.recv(), timeout=10))
            hdr = msg.get('headers') or {}
            if 'Spotify-Connection-Id' in hdr:
                conn_id = hdr['Spotify-Connection-Id']; break
        print("connection_id:", (conn_id or 'NONE')[:40], "...")
        if not conn_id: return

        # 2) register track-playback device (declare file_ids_mp4_cbcs)
        reg = {"device": {"brand": "spotify", "capabilities": {
                "change_volume": True, "enable_play_token": True, "supports_file_media_type": True,
                "play_token_lost_behavior": "pause", "disable_connect": False, "audio_podcasts": True,
                "video_playback": True,
                "manifest_formats": ["file_ids_mp3", "file_urls_mp3", "manifest_urls_audio_ad",
                                     "manifest_ids_video", "file_urls_external", "file_ids_mp4_cbcs"],
                "supports_preferred_media_type": True, "supports_playback_offsets": True,
                "supports_playback_speed": True},
             "device_id": DEVICE_ID, "device_type": "computer", "metadata": {},
             "model": "web_player", "name": "Spotifyre", "platform_identifier": "web_player android 15;chrome 124;mobile",
             "is_group": False, "is_public": False, "correlation_id": secrets.token_hex(8),
             "client_version": "harmony:4.82.0-04bdb077a"},
            "outro_endcontent_snooping": False, "connection_id": conn_id,
            "client_version": "harmony:4.82.0-04bdb077a", "volume": 65535}
        st, b = http("POST", f"{SPC}/track-playback/v1/devices", auth(), json.dumps(reg).encode())
        print("register:", st, b[:160])

        # 3) issue a PLAY command to ourselves (connect-state)
        play = {"command": {"context": {"uri": CTX, "url": "context://" + CTX},
                            "options": {"license": "premium", "skip_to": {"track_index": 0}},
                            "play_origin": {"feature_identifier": "harmony", "feature_version": "4.82.0"},
                            "logging_params": {"command_id": secrets.token_hex(16)},
                            "endpoint": "play"}}
        st, b = http("POST", f"{SPC}/connect-state/v1/player/command/from/{DEVICE_ID}/to/{DEVICE_ID}",
                     auth({'x-spotify-connection-id': conn_id}), json.dumps(play).encode())
        print("play cmd:", st, b[:200])

        # 4) listen on dealer for state updates containing file_ids
        found = None
        for _ in range(20):
            try:
                raw = await asyncio.wait_for(ws.recv(), timeout=8)
            except asyncio.TimeoutError:
                break
            if 'file_ids_mp4_cbcs' in raw or 'file_id' in raw:
                found = raw; print(">>> dealer msg has file ref, len", len(raw)); break
            try:
                m = json.loads(raw); print("  dealer:", (m.get('uri') or m.get('type') or '')[:70])
            except: pass
        if not found:
            print("no file_id in dealer stream"); return
        msg = json.loads(found)
        # extract file_ids_mp4_cbcs across all tracks
        fids = []
        def walk(o):
            if isinstance(o, dict):
                if 'file_ids_mp4_cbcs' in o:
                    for f in o['file_ids_mp4_cbcs']:
                        fids.append((f.get('file_id'), f.get('format') or o.get('format')))
                for v in o.values(): walk(v)
            elif isinstance(o, list):
                for v in o: walk(v)
        walk(msg)
        print("mp4_cbcs file_ids found:", fids[:4])
        if not fids: return
        fid = fids[0][0]
        print("resolving file_id:", fid)
        # try storage-resolve across format numbers to find the Widevine CDN url
        for fmt in [11, 12, 13, 15, 16, 10, 14]:
            st, b = http("GET",
                f"{SPC}/storage-resolve/v2/files/audio/interactive/{fmt}/{fid}?version=10000000&product=9&platform=39&alt=json",
                auth())
            tag = ''
            try:
                j = json.loads(b); tag = j.get('result', ''); cdn = (j.get('cdnurl') or [''])[0]
            except: cdn = b[:60]
            print(f"  storage-resolve fmt/{fmt}: {st} {tag} {str(cdn)[:80]}")
        # confirm the widevine license cert works for this free account
        st, b = http("GET", f"{SPC.replace('gae2-','')}/widevine-license/v1/application-certificate",
                     auth()) if False else (None, b'')
        st, b = http("GET", "https://spclient.wg.spotify.com/widevine-license/v1/application-certificate", auth())
        print("widevine app-certificate:", st, "len", len(b))

asyncio.run(main())
