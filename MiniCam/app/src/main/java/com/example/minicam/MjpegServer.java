package com.example.minicam;

import android.util.Base64;
import android.content.res.AssetManager;
import java.io.*;
import java.net.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** Minimal HTTP server: / (viewer page), /video (MJPEG), /shot.jpg (one frame). */
public class MjpegServer {
    public interface ControlHandler { String handle(Map<String, String> query); String handleJson(String json); void handleBinary(byte[] data); }
    private volatile ControlHandler controlHandler;
    public void setControlHandler(ControlHandler h) { controlHandler = h; }

    // ---- H.264 raw stream (Annex-B) ----
    private static class H264Client {
        final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<>(30);
        volatile boolean needKey = true;
    }
    private static class WsClient {
        final Socket socket;
        final OutputStream out;
        final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<>(30);
        volatile boolean active = true;
        volatile boolean needKey = true;
        WsClient(Socket s, OutputStream o) { socket=s; out=o; }
        synchronized void send(int opcode, byte[] data) throws IOException {
            int n=data.length;
            out.write(0x80 | opcode);
            if(n < 126) out.write(n);
            else if(n <= 65535) { out.write(126); out.write((n >>> 8)&255); out.write(n&255); }
            else { out.write(127); for(int i=7;i>=0;i--) out.write((int)(((long)n >>> (8*i)) & 255)); }
            out.write(data); out.flush();
        }
    }
    private final List<H264Client> clients = new CopyOnWriteArrayList<>();
    private final List<WsClient> wsClients = new CopyOnWriteArrayList<>();
    private volatile boolean h264Enabled;
    private volatile int streamFps = 20;
    private volatile Runnable keyRequest;
    public void setH264Enabled(boolean b) { h264Enabled = b; }
    public void sendEvent(String json) { byte[] b=json.getBytes(java.nio.charset.StandardCharsets.UTF_8); for (WsClient c: wsClients) { try { c.send(1,b); } catch(Exception e) { c.active=false; try { c.socket.close(); } catch(Exception ignored) {} } } }
    public void setFps(int fps) { streamFps = Math.max(1, Math.min(30, fps)); }
    public void setKeyRequest(Runnable r) { keyRequest = r; }

    /** A slow client never builds up delay: if its queue fills, it is cleared and resumes at the next keyframe. */
    public void pushH264(byte[] data, boolean key) {
        for (H264Client c : clients) {
            if (c.needKey) { if (!key) continue; c.needKey = false; }
            if (!c.q.offer(data)) { c.q.clear(); c.needKey = true; }
        }
        for (WsClient c : wsClients) {
            if (!c.active) continue;
            if (c.needKey) { if (!key) continue; c.needKey = false; }
            if (!c.q.offer(data)) { c.q.clear(); c.needKey = true; }
        }
    }

    private final int port;
    private final AssetManager assets;
    private final String expectedAuth; // null = no password
    private final Object lock = new Object();
    private byte[] frame;
    private byte[] stillFrame;
    private long seq;
    private volatile boolean running;
    private ServerSocket server;

    public MjpegServer(int port, String user, String pass, AssetManager assets) {
        this.port = port;
        this.assets = assets;
        this.expectedAuth = (pass == null || pass.isEmpty()) ? null
                : "Basic " + Base64.encodeToString((user + ":" + pass).getBytes(), Base64.NO_WRAP);
    }

    public void pushFrame(byte[] jpg) {
        synchronized (lock) { frame = jpg; seq++; lock.notifyAll(); }
    }
    public void pushStill(byte[] jpg) { synchronized(lock) { stillFrame=jpg; } }

    public void start() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        running = true;
        new Thread(() -> {
            while (running) {
                try {
                    final Socket s = server.accept();
                    new Thread(() -> handle(s)).start();
                } catch (IOException e) { break; }
            }
        }).start();
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        synchronized (lock) { lock.notifyAll(); }
        for (WsClient c : wsClients) { c.active = false; try { c.socket.close(); } catch (Exception ignored) {} }
        wsClients.clear();
    }

    private void handle(Socket s) {
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(15000);
            InputStream rawIn = s.getInputStream();
            StringBuilder head = new StringBuilder();
            int state = 0, ch;
            while ((ch = rawIn.read()) != -1 && head.length() < 16384) {
                head.append((char) ch);
                if ((state==0 && ch=='\r') || (state==2 && ch=='\r')) state++;
                else if ((state==1 && ch=='\n') || (state==3 && ch=='\n')) state++;
                else if (state==4) state=0;
                if (head.length() >= 4 && head.substring(head.length()-4).equals("\r\n\r\n")) break;
            }
            String[] lines=head.toString().split("\r\n");
            if (lines.length==0) return;
            String[] parts=lines[0].split(" ");
            String target=parts.length>1?parts[1]:"/";
            String method=parts.length>0?parts[0]:"GET";
            Map<String,String> headers=new HashMap<>();
            for(int i=1;i<lines.length;i++){ int x=lines[i].indexOf(':'); if(x>0) headers.put(lines[i].substring(0,x).trim().toLowerCase(Locale.US),lines[i].substring(x+1).trim()); }
            String auth=headers.get("authorization");
            OutputStream out=new BufferedOutputStream(s.getOutputStream());
            if(expectedAuth!=null && !expectedAuth.equals(auth)) {
                writeHttp(out,"401 Unauthorized","WWW-Authenticate: Basic realm=\"MiniCam\"\r\n","",new byte[0]); return;
            }
            int qi=target.indexOf('?');
            String path=qi>=0?target.substring(0,qi):target;
            String query=qi>=0?target.substring(qi+1):"";
            if("/ws".equals(path) && "websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                if (!h264Enabled) writeHttp(out,"503 Service Unavailable","","text/plain","Enable H.264 in MiniCam settings".getBytes("UTF-8"));
                else websocket(s, rawIn, out, headers.get("sec-websocket-key"));
                return;
            }
            if (path.equals("/video")) {
                out.write(("HTTP/1.0 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\nCache-Control: no-cache\r\n\r\n").getBytes("ISO-8859-1"));
                out.flush(); long last=-1;
                while(running && !s.isClosed()) {
                    byte[] f;
                    synchronized(lock){ while(running && seq==last) lock.wait(1500); f=frame; last=seq; }
                    if(f==null) continue;
                    out.write(("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "+f.length+"\r\n\r\n").getBytes("ISO-8859-1")); out.write(f); out.write("\r\n".getBytes("ISO-8859-1")); out.flush();
                }
            } else if(path.equals("/shot.jpg")) {
                byte[] f; synchronized(lock){ if(stillFrame==null && frame==null) lock.wait(3000); f=stillFrame!=null?stillFrame:frame; }
                if(f==null) writeHttp(out,"503 Service Unavailable","","text/plain", "No frame yet".getBytes("UTF-8"));
                else writeHttp(out,"200 OK","","image/jpeg",f);
            } else if(path.equals("/stream.h264")) {
                if(!h264Enabled){ writeHttp(out,"503 Service Unavailable","","text/plain","H.264 is off".getBytes("UTF-8")); return; }
                H264Client c=new H264Client(); clients.add(c);
                try { out.write("HTTP/1.0 200 OK\r\nContent-Type: video/h264\r\nCache-Control: no-cache\r\n\r\n".getBytes("ISO-8859-1")); out.flush(); Runnable kr=keyRequest; if(kr!=null) kr.run();
                    while(running){ byte[] d=c.q.poll(2,TimeUnit.SECONDS); if(d!=null){out.write(d);out.flush();} }
                } finally { clients.remove(c); }
            } else if(path.equals("/control")) {
                Map<String,String> q=parseQuery(query); ControlHandler h=controlHandler;
                byte[] body=(h==null?"no handler":h.handle(q)).getBytes("UTF-8");
                writeHttp(out,"200 OK","Access-Control-Allow-Origin: *\r\n","text/plain; charset=utf-8",body);
            } else if(path.equals("/")) {
                byte[] body=viewerPage().getBytes("UTF-8");
                writeHttp(out,"200 OK","Cache-Control: no-store\r\n","text/html; charset=utf-8",body);
            } else if(path.equals("/jmuxer.min.js")) {
                byte[] body;
                try (InputStream asset = assets.open("jmuxer.min.js"); ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
                    byte[] chunk = new byte[8192]; int count;
                    while ((count = asset.read(chunk)) != -1) buffer.write(chunk, 0, count);
                    body = buffer.toByteArray();
                }
                writeHttp(out,"200 OK","Cache-Control: public, max-age=31536000\r\n","application/javascript; charset=utf-8",body);
            } else if(path.equals("/health")) {
                writeHttp(out,"200 OK","","text/plain","MiniCam online".getBytes("UTF-8"));
            } else {
                writeHttp(out,"404 Not Found","","text/plain",new byte[0]);
            }
        } catch(Exception ignored) {
        } finally { try{s.close();}catch(IOException ignored){} }
    }

    private void websocket(Socket s, InputStream in, OutputStream rawOut, String key) throws Exception {
        if(key==null) return;
        String accept=Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest((key+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes("UTF-8")), Base64.NO_WRAP);
        rawOut.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "+accept+"\r\n\r\n").getBytes("ISO-8859-1")); rawOut.flush();
        WsClient c=new WsClient(s,rawOut); wsClients.add(c); s.setSoTimeout(0);
        Runnable kr=keyRequest; if(kr!=null) kr.run();
        Thread sender=new Thread(() -> { try { while(running && c.active){ byte[] d=c.q.poll(2,TimeUnit.SECONDS); if(d!=null)c.send(2,d); } } catch(Exception e) { c.active=false; } }); sender.setDaemon(true); sender.start();
        try {
            while(running && c.active) {
                int a=in.read(); if(a<0)break; int b=in.read(); if(b<0)break;
                int opcode=a&15; boolean masked=(b&128)!=0; long len=b&127;
                if(len==126) len=((in.read()&255)<<8)|(in.read()&255);
                else if(len==127){ len=0; for(int i=0;i<8;i++) len=(len<<8)|(in.read()&255); }
                if(len>8L*1024L*1024L)break;
                byte[] mask=new byte[4]; if(masked) readFully(in,mask);
                byte[] payload=new byte[(int)len]; readFully(in,payload);
                if(masked) for(int i=0;i<payload.length;i++) payload[i]^=mask[i&3];
                if(opcode==8)break;
                if(opcode==9){c.send(10,payload);continue;}
                if(opcode==1){ String cmd=new String(payload,"UTF-8");
                    ControlHandler h=controlHandler; String result=h==null?"no handler":h.handleJson(cmd);
                    c.send(1,result.getBytes("UTF-8"));
                } else if(opcode==2) { ControlHandler h=controlHandler; if(h!=null)h.handleBinary(payload); }
            }
        } finally { c.active=false; wsClients.remove(c); try{s.close();}catch(Exception ignored){} }
    }

    private static void readFully(InputStream in, byte[] b) throws IOException { int p=0; while(p<b.length){int n=in.read(b,p,b.length-p);if(n<0)throw new EOFException();p+=n;} }
    private static Map<String,String> parseQuery(String query) throws Exception { Map<String,String> q=new HashMap<>(); for(String kv:query.split("&")){if(kv.isEmpty())continue;int e=kv.indexOf('=');q.put(e>=0?URLDecoder.decode(kv.substring(0,e),"UTF-8"):kv,e>=0?URLDecoder.decode(kv.substring(e+1),"UTF-8"):"");}return q; }
    private static void writeHttp(OutputStream out,String status,String extra,String type,byte[] body) throws IOException { out.write(("HTTP/1.1 "+status+"\r\n"+extra+(type.isEmpty()?"":"Content-Type: "+type+"\r\n")+"Content-Length: "+body.length+"\r\nConnection: close\r\n\r\n").getBytes("ISO-8859-1"));out.write(body);out.flush(); }

    private String viewerPage() {
        int fps = streamFps; boolean h264 = h264Enabled;
        StringBuilder h = new StringBuilder(9000);
        h.append("<!doctype html><html lang='vi'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'><title>MiniCam</title>")
         .append("<script src='/jmuxer.min.js'></script>")
         .append("<style>body{margin:0;background:#10151d;color:#eef2f7;font:15px Arial}header{padding:14px;background:#1b2634;font-weight:bold}main{max-width:900px;margin:auto;padding:12px}video,img{width:100%;max-height:62vh;background:#000;object-fit:contain;border-radius:8px}#fallback{display:none}.status{padding:9px;color:#b9c7d8}.panel{background:#1b2634;padding:12px;border-radius:10px;margin:10px 0}.row{display:flex;flex-wrap:wrap;gap:7px;margin:8px 0}button,select{background:#30445c;color:white;border:0;border-radius:7px;padding:10px 12px;font-size:14px}input[type=range]{width:100%}.badge{background:#263b31;color:#a9f0c2;padding:5px 9px;border-radius:20px;display:inline-block;margin:3px}</style></head><body><header>MiniCam · Điều khiển camera</header><main>")
         .append("<video id='player' autoplay muted playsinline controls></video><img id='fallback' src='/video'><div class='status' id='status'>Đang kết nối...</div>")
         .append("<div class='panel'><b>Chế độ & camera</b><div class='row'><button onclick=\"cmd({cmd:'mode',mode:'normal'})\">Auto</button><button onclick=\"cmd({cmd:'mode',mode:'moon'})\">Mặt Trăng</button><button onclick=\"cmd({cmd:'mode',mode:'night'})\">Quay đêm</button><button onclick=\"cmd({cmd:'mode',mode:'landscape'})\">Phong cảnh</button><button onclick=\"cmd({cmd:'switch_cam'})\">Đổi cam trước/sau</button><button onclick=\"torch=!torch;cmd({cmd:'misc',torch:torch})\">Flash bật/tắt</button></div>")
         .append("<label>Zoom: <span id='zv'>0</span></label><input id='zoom' type='range' min='0' max='30' value='0'><div class='row'><button onclick=\"capturePhoto()\">Chụp ảnh độ phân giải cao</button><span class='badge' id='battery'>Pin --%</span><span class='badge' id='temp'>Nhiệt độ --°C</span></div></div>")
         .append("<div class='panel'><b>Chất lượng truyền</b><select id='quality'><option value='400000'>Tầm xa / sóng yếu · 400 kbps</option><option value='1200000' selected>Cân bằng · 1.2 Mbps</option><option value='2500000'>Siêu nét · 2.5 Mbps</option></select><div class='row'><button onclick='setQuality()'>Áp dụng</button></div></div>")
         .append("<div class='panel'><b>Phát hiện chuyển động</b><div><label><input id='motion' type='checkbox'> Bật cảnh báo</label></div><label>Độ nhạy: <span id='sensv'>25</span></label><input id='sens' type='range' min='5' max='80' value='25'><div class='row'><button onclick=\"cmd({cmd:'play_sound',type:'alarm'})\">Hú còi trên Oppo</button><button onclick=\"cmd({cmd:'play_sound',type:'warning'})\">Cảnh báo</button><button onclick=\"document.getElementById('mp3').click()\">Chọn MP3</button><input id='mp3' type='file' accept='audio/*' style='display:none'></div><small>MP3 tự chọn phát trên trình duyệt đang xem; âm thanh trên Oppo dùng hai nút còi/cảnh báo.</small></div>")
         .append("</main><script>var player=document.getElementById('player'),fallback=document.getElementById('fallback'),statusEl=document.getElementById('status'),ws=null,mux=null,torch=false;function status(s){statusEl.textContent=s;}function cmd(o){if(ws&&ws.readyState===1)ws.send(JSON.stringify(o));else fetch('/control?'+new URLSearchParams(o)).then(r=>r.text()).then(status).catch(e=>status(e.message));}")
         .append("if(").append(h264).append("&&window.WebSocket&&window.JMuxer){try{mux=new JMuxer({node:'player',mode:'video',fps:").append(fps).append(",flushingTime:100,clearBuffer:true,debug:false,onError:function(){status('Lỗi H.264; thử MJPEG');fallback.style.display='block';player.style.display='none';}});ws=new WebSocket((location.protocol==='https:'?'wss://':'ws://')+location.host+'/ws');ws.binaryType='arraybuffer';ws.onopen=function(){status('Đã kết nối H.264 / WebSocket');};ws.onmessage=function(e){if(typeof e.data!=='string'){try{mux.feed({video:new Uint8Array(e.data),duration:").append(1000.0/fps).append("});}catch(x){status('Lỗi video: '+x.message);}return;}try{var m=JSON.parse(e.data);if(m.event==='motion_detected'){status('⚠ Phát hiện chuyển động!');try{var a=new AudioContext(),o=a.createOscillator(),g=a.createGain();o.connect(g);g.connect(a.destination);o.frequency.value=880;g.gain.value=.08;o.start();o.stop(a.currentTime+.12);}catch(x){}}if(m.battery!=null)document.getElementById('battery').textContent='Pin '+m.battery+'%';if(m.temp!=null)document.getElementById('temp').textContent='Nhiệt độ '+m.temp+'°C';if(m.maxZoom!=null)document.getElementById('zoom').max=m.maxZoom;if(m.torch!=null)torch=m.torch;}catch(x){status(e.data);}};ws.onerror=function(){status('WebSocket lỗi - chuyển MJPEG');fallback.style.display='block';player.style.display='none';};ws.onclose=function(){status('Mất kết nối WebSocket');};}catch(e){status('Không khởi tạo H.264: '+e.message);fallback.style.display='block';player.style.display='none';}}else{status('H.264 tắt hoặc JMuxer không tải được; dùng MJPEG');fallback.style.display='block';player.style.display='none';}")
         .append("var z=document.getElementById('zoom'),zt;z.oninput=function(){document.getElementById('zv').textContent=this.value;clearTimeout(zt);var v=+this.value;zt=setTimeout(function(){cmd({cmd:'zoom',val:v});},100);};var sens=document.getElementById('sens');sens.oninput=function(){document.getElementById('sensv').textContent=this.value;};document.getElementById('motion').onchange=function(){cmd({cmd:'motion',enable:this.checked,sens:+sens.value});};sens.onchange=function(){if(document.getElementById('motion').checked)cmd({cmd:'motion',enable:true,sens:+this.value});};function setQuality(){cmd({cmd:'quality',bitrate:+document.getElementById('quality').value,fps:20});}function capturePhoto(){cmd({cmd:'capture'});setTimeout(function(){window.open('/shot.jpg','_blank');},1200);}document.getElementById('mp3').onchange=function(){var f=this.files[0];if(!f)return;if(f.size>8*1024*1024){status('MP3 quá lớn (tối đa 8 MB)');return;}var r=new FileReader();r.onload=function(){if(ws&&ws.readyState===1){ws.send(r.result);status('Đã gửi file âm thanh đến Oppo');}else status('Cần bật H.264/WebSocket để gửi âm thanh đến Oppo');};r.readAsArrayBuffer(f);};</script></body></html>");
        return h.toString();
    }

}
