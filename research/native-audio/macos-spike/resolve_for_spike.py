import json, secrets, urllib.request, urllib.error, asyncio, websockets
TOK=open('/tmp/claude-501/tok.txt').read().split('\n')
BEARER=TOK[0].strip(); CTOKEN=TOK[1].strip()
SPC="https://gae2-spclient.spotify.com"; CTX="spotify:playlist:37i9dQZEVXbMDoHDwVN2tF"
def http(m,u,h,b=None):
    r=urllib.request.Request(u,data=b,method=m)
    for k,v in h.items(): r.add_header(k,v)
    try: x=urllib.request.urlopen(r,timeout=25); return x.status,x.read()
    except urllib.error.HTTPError as e: return e.code,e.read()
def auth(x=None):
    h={'authorization':BEARER,'client-token':CTOKEN,'accept':'application/json','content-type':'application/json'}
    if x:h.update(x)
    return h
DEV=secrets.token_hex(20)
async def main():
    async with websockets.connect(f"wss://dealer.spotify.com/?access_token={BEARER.replace('Bearer ','')}",open_timeout=15,max_size=None,ping_interval=15) as ws:
        cid=None
        for _ in range(6):
            m=json.loads(await asyncio.wait_for(ws.recv(),timeout=10))
            if 'Spotify-Connection-Id' in (m.get('headers') or {}): cid=m['headers']['Spotify-Connection-Id']; break
        reg={"device":{"brand":"spotify","capabilities":{"change_volume":True,"enable_play_token":True,"supports_file_media_type":True,"play_token_lost_behavior":"pause","disable_connect":False,"audio_podcasts":True,"video_playback":True,"manifest_formats":["file_ids_mp3","file_urls_mp3","manifest_urls_audio_ad","manifest_ids_video","file_urls_external","file_ids_mp4_cbcs"],"supports_preferred_media_type":True,"supports_playback_offsets":True,"supports_playback_speed":True},"device_id":DEV,"device_type":"computer","metadata":{},"model":"web_player","name":"Spotifyre","platform_identifier":"web_player osx 10.15.7;safari 17.0;desktop","is_group":False,"is_public":False,"correlation_id":secrets.token_hex(8),"client_version":"harmony:4.83.0-2ceb6ec9e"},"outro_endcontent_snooping":False,"connection_id":cid,"client_version":"harmony:4.83.0-2ceb6ec9e","volume":65535}
        http("POST",f"{SPC}/track-playback/v1/devices",auth(),json.dumps(reg).encode())
        play={"command":{"context":{"uri":CTX,"url":"context://"+CTX},"options":{"license":"premium","skip_to":{"track_index":0}},"play_origin":{"feature_identifier":"harmony","feature_version":"4.83.0"},"logging_params":{"command_id":secrets.token_hex(16)},"endpoint":"play"}}
        http("POST",f"{SPC}/connect-state/v1/player/command/from/{DEV}/to/{DEV}",auth({'x-spotify-connection-id':cid}),json.dumps(play).encode())
        found=None
        for _ in range(20):
            try: raw=await asyncio.wait_for(ws.recv(),timeout=8)
            except asyncio.TimeoutError: break
            if 'file_ids_mp4_cbcs' in raw: found=json.loads(raw); break
        fid=None; title=""; artist=""
        def walk(o):
            nonlocal fid,title,artist
            if isinstance(o,dict):
                if fid is None and 'file_ids_mp4_cbcs' in o and o['file_ids_mp4_cbcs']:
                    fid=o['file_ids_mp4_cbcs'][0].get('file_id')
                md=o.get('metadata')
                if md and not title: title=md.get('name',''); 
                for v in o.values(): walk(v)
            elif isinstance(o,list):
                for v in o: walk(v)
        walk(found)
        st,b=http("GET",f"{SPC}/storage-resolve/v2/files/audio/interactive/14/{fid}?version=10000000&product=9&platform=39&alt=json",auth())
        cdn=json.loads(b)['cdnurl'][0]
        out={"bearer":BEARER,"ctoken":CTOKEN,"cdn":cdn,"file_id":fid,"kid":fid[:32],"title":title}
        open('/tmp/claude-501/resolved.json','w').write(json.dumps(out))
        print("resolved:",title,"| file_id",fid,"| cdn",cdn[:70])
asyncio.run(main())
