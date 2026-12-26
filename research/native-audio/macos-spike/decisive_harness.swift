import AppKit; import WebKit; import Foundation
let cfg = try! String(contentsOfFile:"/tmp/claude-501/resolved.json",encoding:.utf8)
let html = """
<!doctype html><html><body><audio id=a autoplay></audio><script>
const CFG=\(cfg);
function log(){try{webkit.messageHandlers.spike.postMessage(Array.from(arguments).join(' '));}catch(e){}}
function hdr(x){return Object.assign({authorization:CFG.bearer,'client-token':CFG.ctoken},x||{});}
function hx(u8,n){return Array.from(u8.slice(0,n||16)).map(b=>('0'+b.toString(16)).slice(-2)).join('');}
const CERT='https://spclient.wg.spotify.com/fairplay-license/v1/application-certificate';
const LIC='https://gae2-spclient.spotify.com/fairplay-license/v1/audio/license?assetId=hex';
const fid=CFG.file_id;
function ascii(s){return new TextEncoder().encode(s);}

let mk=null, mediaSess=null, haveKey=false;

async function getCKC(spc){
 const r=await fetch(LIC,{method:'POST',headers:hdr({'content-type':'application/octet-stream'}),body:spc});
 const bb=new Uint8Array(await r.arrayBuffer());
 log('LICENSE',r.status,'len',bb.byteLength,'head',hx(bb,12));
 return r.status===200?bb:null;
}
function ckcFramings(bb){
 const out=[['raw',bb]];
 try{ out.push(['strip8',bb.slice(8)]); }catch(_){}        // drop 00000001 00000000
 try{ const dv=new DataView(bb.buffer); let o=8+16; const ln=dv.getUint32(o,false); out.push(['inner_be',bb.slice(o+4,o+4+ln)]); }catch(_){}
 try{ const dv=new DataView(bb.buffer); let o=8+16; const ln=dv.getUint32(o,true); out.push(['inner_le',bb.slice(o+4,o+4+ln)]); }catch(_){}
 try{ out.push(['strip8_16',bb.slice(8+16)]); }catch(_){}
 return out;
}

// proactively make a session bound to file_id (the server-accepted asset)
async function provision(){
 mediaSess=mk.createSession('temporary');
 mediaSess.addEventListener('keystatuseschange',()=>{ let s=[];mediaSess.keyStatuses.forEach((v,k)=>s.push(hx(new Uint8Array(k))+'='+v));log('KEYSTATUS',s.join(',')||'(empty)'); });
 let done=false;
 mediaSess.addEventListener('message', async ev=>{
   if(done) return; done=true;
   const spc=new Uint8Array(ev.message);
   log('SPC(skd)',spc.byteLength,'head',hx(spc,8),'type',ev.messageType);
   const ckc=await getCKC(spc);
   if(!ckc){ log('no CKC'); return; }
   for(const [lbl,fr] of ckcFramings(ckc)){
     try{ await mediaSess.update(fr); log('*** update OK ('+lbl+') len',fr.byteLength); haveKey=true; return; }
     catch(err){ log('update FAIL ('+lbl+')',(''+err).slice(0,70)); }
   }
 });
 await mediaSess.generateRequest('skd', ascii(fid));
 log('generateRequest(skd,file_id) sent');
}

async function main(){
 const a=document.getElementById('a');
 const access=await navigator.requestMediaKeySystemAccess('com.apple.fps.1_0',[{initDataTypes:['sinf','skd'],audioCapabilities:[{contentType:'audio/mp4;codecs="mp4a.40.2"'}]}]);
 mk=await access.createMediaKeys();
 const cert=new Uint8Array(await (await fetch(CERT,{headers:hdr()})).arrayBuffer());
 await mk.setServerCertificate(cert); await a.setMediaKeys(mk);
 log('setup OK');
 a.addEventListener('playing',()=>log('*** PLAYING'));
 a.addEventListener('waiting',()=>log('waiting(stall)'));
 a.addEventListener('error',()=>log('media err',a.error?a.error.code:'?'));
 // suppress auto session from encrypted (we drive skd manually), but still need setMediaKeys done
 a.addEventListener('encrypted', e=>log('encrypted fired',e.initDataType));
 await provision();
 const buf=await (await fetch(CFG.cdn)).arrayBuffer();
 const ms=new MediaSource(); a.src=URL.createObjectURL(ms);
 ms.addEventListener('sourceopen',()=>{const sb=ms.addSourceBuffer('audio/mp4; codecs="mp4a.40.2"');sb.addEventListener('updateend',()=>{try{ms.endOfStream()}catch(e){}a.play().catch(()=>{});});sb.appendBuffer(buf);});
 setTimeout(()=>log('STATUS paused',a.paused,'ct',a.currentTime.toFixed(2),'err',a.error?a.error.code:0,'key',haveKey),11000);
}
main().catch(e=>log('FATAL '+e));
</script></body></html>
"""
final class H:NSObject,WKScriptMessageHandler{func userContentController(_ c:WKUserContentController,didReceive m:WKScriptMessage){print("JS> \(m.body)")}}
let app=NSApplication.shared; app.setActivationPolicy(.accessory)
let h=H(); let conf=WKWebViewConfiguration(); conf.mediaTypesRequiringUserActionForPlayback=[]
conf.userContentController.add(h,name:"spike")
let wv=WKWebView(frame:NSRect(x:0,y:0,width:300,height:120),configuration:conf)
wv.customUserAgent="Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"
let win=NSWindow(contentRect:NSRect(x:0,y:0,width:300,height:120),styleMask:[.titled],backing:.buffered,defer:false)
win.contentView=wv; win.orderFrontRegardless()
wv.loadHTMLString(html,baseURL:URL(string:"https://open.spotify.com/")!)
DispatchQueue.main.asyncAfter(deadline:.now()+16){print("JS> timeout");exit(0)}
app.run()
