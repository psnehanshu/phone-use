package dev.phoneuse

import java.security.MessageDigest

class Router(private val svc: PhoneUseService) : (Request) -> Response {
    private val mcp = McpServer(svc.device, svc.prefs)

    override fun invoke(r: Request): Response {
        when (r.path) {
            "/health" -> return Response.text(200, "ok")
            "/" -> return Response(200, "text/html; charset=utf-8", WebPage.HTML.toByteArray())
        }
        if (!authorized(r)) return Response.json(401, """{"error":"missing or wrong token"}""")
        return when (r.path) {
            "/mcp" -> when (r.method) {
                "POST" -> mcp.handle(String(r.body, Charsets.UTF_8))
                    ?.let { Response.json(200, it) } ?: Response(202)
                else -> Response(405, headers = mapOf("Allow" to "POST"))
            }
            "/screenshot", "/screenshot.jpg" -> Response(200, "image/jpeg", svc.device.jpeg(maxAgeMs = 200))
            "/stream" -> mjpeg()
            else -> Response.text(404, "not found")
        }
    }

    private fun authorized(r: Request): Boolean {
        val given = r.headers["authorization"]?.removePrefix("Bearer ")?.trim() ?: r.query["token"] ?: return false
        return MessageDigest.isEqual(given.toByteArray(), svc.prefs.token.toByteArray())
    }

    /** Live view for humans: multipart JPEG stream, ~2-3 fps. */
    private fun mjpeg() = Response(200, "multipart/x-mixed-replace; boundary=frame") { out ->
        while (!Thread.currentThread().isInterrupted) {
            val jpg = try { svc.device.jpeg(maxAgeMs = 300) } catch (e: ToolError) { Thread.sleep(1000); continue }
            out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n".toByteArray())
            out.write(jpg)
            out.write("\r\n".toByteArray())
            out.flush()
            Thread.sleep(150)
        }
    }
}

object WebPage {
    const val HTML = """<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Phone Use</title>
<style>
body{margin:0;background:#15171c;color:#ddd;font:14px system-ui,sans-serif;display:flex;flex-direction:column;align-items:center}
#bar{display:flex;gap:8px;padding:10px;flex-wrap:wrap;justify-content:center}
button{background:#2a2f3a;color:#eee;border:0;border-radius:8px;padding:8px 14px;cursor:pointer}
button:hover{background:#384050}
img{max-height:86vh;max-width:96vw;border-radius:14px;cursor:crosshair;user-select:none;-webkit-user-drag:none}
#msg{opacity:.7;padding:6px;min-height:1em}
</style></head><body>
<div id="bar">
<button onclick="key('back')">Back</button><button onclick="key('home')">Home</button>
<button onclick="key('recents')">Recents</button><button onclick="typeIt()">Type…</button>
<button onclick="localStorage.removeItem('t');location.reload()">Change token</button>
</div>
<img id="s" alt="screen (check token)">
<div id="msg">Click to tap, drag to swipe.</div>
<script>
const h=new URLSearchParams(location.hash.slice(1));
let t=h.get('token')||localStorage.getItem('t')||prompt('Phone Use token (shown in the app)');
localStorage.setItem('t',t);
const s=document.getElementById('s'),msg=document.getElementById('msg');
s.src='/stream?token='+encodeURIComponent(t);
async function call(name,args){
  const r=await fetch('/mcp',{method:'POST',headers:{'Content-Type':'application/json','Authorization':'Bearer '+t},
    body:JSON.stringify({jsonrpc:'2.0',id:Date.now(),method:'tools/call',params:{name,arguments:Object.assign({screenshot:false},args)}})});
  const j=await r.json();msg.textContent=j.result?j.result.content[0].text:(j.error||{}).message||r.status;
}
function key(k){call('press_key',{key:k})}
function typeIt(){const v=prompt('Text to type into the focused field');if(v!=null)call('type_text',{text:v})}
function pt(e){const r=s.getBoundingClientRect();return[(e.clientX-r.left)*s.naturalWidth/r.width,(e.clientY-r.top)*s.naturalHeight/r.height]}
let d=null;
s.addEventListener('pointerdown',e=>{d={p:pt(e),t:Date.now()};e.preventDefault()});
s.addEventListener('pointerup',e=>{if(!d)return;const[a,b]=d.p,[c,f]=pt(e),ms=Date.now()-d.t;d=null;
  if(Math.hypot(c-a,f-b)<8)call(ms>600?'long_press':'tap',{x:a,y:b});
  else call('swipe',{x1:a,y1:b,x2:c,y2:f,duration_ms:Math.max(100,Math.min(ms,2000))})});
</script></body></html>"""
}
