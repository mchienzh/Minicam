package com.example.minicam;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.hardware.Camera;
import android.net.wifi.WifiManager;
import android.os.*;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.ToneGenerator;
import android.media.AudioManager;
import android.media.MediaPlayer;
import java.io.File;
import java.io.FileOutputStream;
import android.content.IntentFilter;
import android.os.BatteryManager;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

public class StreamService extends Service implements Camera.PreviewCallback, MjpegServer.ControlHandler {
    public static volatile boolean running = false;
    public static final int PORT = 8080;

    private Camera camera;
    private int cameraId = Camera.CameraInfo.CAMERA_FACING_BACK;
    private SurfaceTexture previewTexture;
    private boolean torchOn;
    private volatile boolean motionEnabled;
    private volatile int motionSensitivity = 25;
    private byte[] previousLuma;
    private long lastMotionEvent, lastStatusEvent;
    private ToneGenerator toneGenerator;
    private MediaPlayer uploadedPlayer;
    private MjpegServer server;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private int quality, userFps;
    private volatile int fps;
    private volatile int previewW, previewH;
    private String mode = "normal";
    private long lastFrame;
    private long lastMjpegFrame;

    // H.264 encoder state
    private volatile boolean useH264;
    private MediaCodec codec;
    private int colorFormat;
    private byte[] scratch;
    private volatile byte[] config; // SPS/PPS, prepended to every keyframe
    private final ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024);

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_STICKY;
        SharedPreferences sp = getSharedPreferences("cfg", MODE_PRIVATE);
        quality = sp.getInt("quality", 40);
        userFps = sp.getInt("fps", 20);
        fps = userFps;
        String[] wh = sp.getString("size", "640x480").split("x");

        startForeground(1, buildNotification());
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "minicam:wake");
        wake.acquire();
        wifi = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE))
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "minicam:wifi");
        wifi.acquire();

        try {
            server = new MjpegServer(PORT, sp.getString("user", "admin"), sp.getString("pass", ""), getAssets());
            server.setControlHandler(this);
            server.start();
            cameraId = findCamera(Camera.CameraInfo.CAMERA_FACING_BACK);
            if(cameraId<0)cameraId=0;
            camera = Camera.open(cameraId);
            Camera.Parameters p = camera.getParameters();
            p.setPreviewSize(Integer.parseInt(wh[0]), Integer.parseInt(wh[1]));
            p.setPreviewFormat(ImageFormat.NV21);
            applyMode(p, "normal");
            camera.setParameters(p);
            previewW = p.getPreviewSize().width;
            previewH = p.getPreviewSize().height;
            if (sp.getBoolean("h264", false)) {
                try {
                    startEncoder(previewW, previewH);
                    useH264 = true;
                } catch (Exception e) {
                    stopEncoder(); // fall back to MJPEG
                }
            }
            server.setH264Enabled(useH264);
            server.setFps(userFps);
            server.setKeyRequest(this::requestKeyFrame);
            previewTexture = new SurfaceTexture(10);
            camera.setPreviewTexture(previewTexture);
            camera.setPreviewCallback(this);
            camera.startPreview();
            running = true;
        } catch (Exception e) {
            stopSelf();
        }
        return START_STICKY;
    }

    /** Resets to defaults, then applies the mode. Does not touch zoom. */
    private void applyMode(Camera.Parameters p, String m) {
        p.setExposureCompensation(0);
        if (p.isAutoExposureLockSupported()) p.setAutoExposureLock(false);
        setScene(p, Camera.Parameters.SCENE_MODE_AUTO);
        setFocus(p, Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
        pickRange(p, -1, userFps * 1000);
        fps = userFps;

        switch (m) {
            case "moon": // darken exposure, lock it, focus at infinity
                p.setExposureCompensation(p.getMinExposureCompensation());
                if (p.isAutoExposureLockSupported()) p.setAutoExposureLock(true);
                setFocus(p, Camera.Parameters.FOCUS_MODE_INFINITY);
                break;
            case "night": // low fps range so the sensor can expose longer
                setScene(p, Camera.Parameters.SCENE_MODE_NIGHT);
                pickRange(p, 8000, 15000);
                fps = Math.min(userFps, 15);
                break;
            case "landscape":
                setScene(p, Camera.Parameters.SCENE_MODE_LANDSCAPE);
                break;
            default: // normal
        }
    }

    private void setScene(Camera.Parameters p, String scene) {
        List<String> l = p.getSupportedSceneModes();
        if (l != null && l.contains(scene)) p.setSceneMode(scene);
    }

    private void setFocus(Camera.Parameters p, String focus) {
        List<String> l = p.getSupportedFocusModes();
        if (l != null && l.contains(focus)) p.setFocusMode(focus);
    }

    /** minT < 0 means ignore the lower bound. Values are fps * 1000. */
    private void pickRange(Camera.Parameters p, int minT, int maxT) {
        int[] best = null;
        int bestD = Integer.MAX_VALUE;
        for (int[] r : p.getSupportedPreviewFpsRange()) {
            int d = Math.abs(r[1] - maxT) + (minT < 0 ? 0 : Math.abs(r[0] - minT));
            if (d < bestD) { bestD = d; best = r; }
        }
        if (best != null) p.setPreviewFpsRange(best[0], best[1]);
    }

    /** Legacy HTTP query control. */
    @Override public synchronized String handle(Map<String, String> q) {
        try {
            String cmd=q.get("cmd");
            if("mode".equals(cmd) || q.containsKey("mode")) applyCameraMode(q.get("mode"));
            else if("zoom".equals(cmd)) setZoom(Integer.parseInt(q.get("val")));
            else if("quality".equals(cmd)) setStreamQuality(Integer.parseInt(q.get("bitrate")),Integer.parseInt(q.get("fps")));
            else if("switch_cam".equals(cmd)) switchCamera();
            else if("motion".equals(cmd)){motionEnabled=Boolean.parseBoolean(q.get("enable"));motionSensitivity=Math.max(5,Math.min(80,Integer.parseInt(q.get("sens"))));previousLuma=null;}
            else if("misc".equals(cmd)) setTorch(Boolean.parseBoolean(q.get("torch")));
            else if("play_sound".equals(cmd)) playSound(q.get("type"));
            else if("capture".equals(cmd)) captureStill();
            else if(q.containsKey("zoom")) setZoom(Integer.parseInt(q.get("zoom")));
            return statusText();
        } catch (Exception e) { return "error: " + e.getMessage(); }
    }

    @Override public synchronized String handleJson(String json) {
        try {
            JSONObject o = new JSONObject(json);
            String cmd = o.optString("cmd", "");
            if ("zoom".equals(cmd)) setZoom(o.optInt("val", 0));
            else if ("mode".equals(cmd)) applyCameraMode(o.optString("mode", "normal"));
            else if ("quality".equals(cmd)) setStreamQuality(o.optInt("bitrate", 1200000), o.optInt("fps", userFps));
            else if ("switch_cam".equals(cmd)) switchCamera();
            else if ("motion".equals(cmd)) { motionEnabled=o.optBoolean("enable",false); motionSensitivity=Math.max(5,Math.min(80,o.optInt("sens",25))); previousLuma=null; }
            else if ("misc".equals(cmd)) setTorch(o.optBoolean("torch",false));
            else if ("play_sound".equals(cmd)) playSound(o.optString("type","alarm"));
            else if ("capture".equals(cmd)) captureStill();
            else return "{\"ok\":false,\"error\":\"unknown command\"}";
            return "{\"ok\":true,\"cmd\":\""+cmd+"\"}";
        } catch (Exception e) { return "{\"ok\":false,\"error\":\""+e.getMessage().replace("\"","'")+"\"}"; }
    }

    private void applyCameraMode(String m) throws Exception {
        if (!m.matches("normal|moon|night|landscape")) throw new IllegalArgumentException("unknown mode");
        Camera.Parameters p=camera.getParameters(); applyMode(p,m); camera.stopPreview(); camera.setParameters(p); camera.startPreview(); mode=m; if(server!=null)server.setFps(fps);
    }
    private void setZoom(int z) throws Exception {
        Camera.Parameters p=camera.getParameters(); if(!p.isZoomSupported()) return;
        p.setZoom(Math.max(0,Math.min(p.getMaxZoom(),z))); camera.setParameters(p);
        if(server!=null) server.sendEvent("{\"maxZoom\":"+p.getMaxZoom()+"}");
    }
    private void setStreamQuality(int bitrate,int requestedFps) throws Exception {
        int br=Math.max(200000,Math.min(3000000,bitrate));
        MediaCodec c=codec;
        if(c!=null){ Bundle b=new Bundle(); b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE,br); c.setParameters(b); }
        int nf=Math.max(5,Math.min(30,requestedFps));
        Camera.Parameters p=camera.getParameters(); pickRange(p,-1,nf*1000); camera.stopPreview(); camera.setParameters(p); camera.startPreview();
        fps=nf; if(server!=null) server.setFps(nf);
    }
    private int findCamera(int facing) {
        Camera.CameraInfo info=new Camera.CameraInfo();
        for(int i=0;i<Camera.getNumberOfCameras();i++){ Camera.getCameraInfo(i,info); if(info.facing==facing)return i; }
        return -1;
    }
    private synchronized void switchCamera() throws Exception {
        int nextFacing=(cameraId==findCamera(Camera.CameraInfo.CAMERA_FACING_BACK))?Camera.CameraInfo.CAMERA_FACING_FRONT:Camera.CameraInfo.CAMERA_FACING_BACK;
        int next=findCamera(nextFacing); if(next<0 || next==cameraId)return;
        boolean wasH264=useH264;
        if(camera!=null){ try{camera.setPreviewCallback(null); camera.stopPreview();}catch(Exception ignored){} camera.release(); camera=null; }
        if(previewTexture!=null){try{previewTexture.release();}catch(Exception ignored){} previewTexture=null;}
        cameraId=next; camera=Camera.open(cameraId);
        Camera.Parameters p=camera.getParameters();
        Camera.Size chosen=null; for(Camera.Size z:p.getSupportedPreviewSizes()) if(z.width==previewW&&z.height==previewH){chosen=z;break;}
        if(chosen==null){ chosen=p.getPreviewSize(); previewW=chosen.width; previewH=chosen.height; }
        p.setPreviewSize(chosen.width,chosen.height); p.setPreviewFormat(ImageFormat.NV21); applyMode(p,mode);
        camera.setParameters(p); previewTexture=new SurfaceTexture(10+cameraId); camera.setPreviewTexture(previewTexture); camera.setPreviewCallback(this);
        if(wasH264){ stopEncoder(); startEncoder(previewW,previewH); useH264=true; }
        camera.startPreview(); torchOn=false;
        Camera.Parameters now=camera.getParameters(); if(server!=null)server.sendEvent("{\"maxZoom\":"+(now.isZoomSupported()?now.getMaxZoom():0)+"}");
    }
    private void setTorch(boolean on) throws Exception {
        Camera.Parameters p=camera.getParameters(); List<String> modes=p.getSupportedFlashModes();
        if(modes==null)return;
        String wanted=on?Camera.Parameters.FLASH_MODE_TORCH:Camera.Parameters.FLASH_MODE_OFF;
        if(modes.contains(wanted)){p.setFlashMode(wanted);camera.setParameters(p);torchOn=on;}
        if(server!=null)server.sendEvent("{\"torch\":"+torchOn+"}");
    }
    private void captureStill() throws Exception {
        if(camera==null)return;
        Camera.Parameters p=camera.getParameters();
        List<Camera.Size> sizes=p.getSupportedPictureSizes();
        if(sizes!=null&&!sizes.isEmpty()){
            Camera.Size best=sizes.get(0);
            for(Camera.Size z:sizes)if((long)z.width*z.height>(long)best.width*best.height)best=z;
            p.setPictureSize(best.width,best.height); camera.setParameters(p);
        }
        camera.takePicture(null,null,(data,cam)->{
            try{if(server!=null)server.pushStill(data);}catch(Exception ignored){}
            try{cam.startPreview();}catch(Exception ignored){}
        });
    }
    @Override public void handleBinary(byte[] data) {
        if(data==null||data.length==0||data.length>8*1024*1024)return;
        try {
            if(uploadedPlayer!=null){try{uploadedPlayer.stop();}catch(Exception ignored){} try{uploadedPlayer.release();}catch(Exception ignored){} uploadedPlayer=null;}
            File f=new File(getCacheDir(),"minicam-upload-audio");
            FileOutputStream os=new FileOutputStream(f); os.write(data); os.flush(); os.close();
            MediaPlayer mp=new MediaPlayer(); uploadedPlayer=mp; mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(f.getAbsolutePath());
            mp.setOnCompletionListener(player->{try{player.release();}catch(Exception ignored){} if(uploadedPlayer==player)uploadedPlayer=null;});
            mp.setOnErrorListener((player,what,extra)->{try{player.release();}catch(Exception ignored){} if(uploadedPlayer==player)uploadedPlayer=null;return true;});
            mp.setOnPreparedListener(player->player.start()); mp.prepareAsync();
        } catch(Exception ignored) { if(uploadedPlayer!=null){try{uploadedPlayer.release();}catch(Exception ignored2){} uploadedPlayer=null;} }
    }

    private void playSound(String type) {
        try { if(toneGenerator==null)toneGenerator=new ToneGenerator(AudioManager.STREAM_ALARM,100);
            toneGenerator.startTone("warning".equals(type)?ToneGenerator.TONE_PROP_BEEP2:ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, "warning".equals(type)?700:1800);
        } catch(Exception ignored){}
    }
    private String statusText(){
        try{Camera.Parameters p=camera.getParameters();return "mode="+mode+" zoom="+(p.isZoomSupported()?p.getZoom()+"/"+p.getMaxZoom():"unsupported")+" fps="+fps;}catch(Exception e){return "MiniCam";}
    }

    @Override public void onPreviewFrame(byte[] data, Camera cam) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastFrame < 1000 / fps) return;
        lastFrame = now;
        int w = previewW, h = previewH;
        if (motionEnabled) detectMotion(data, w, h, now);
        if (now-lastStatusEvent>5000) { lastStatusEvent=now; sendDeviceStatus(); }
        if (useH264) encodeFrame(data, w, h);
        // Keep a low-rate MJPEG fallback and a recent still image without doing a JPEG
        // conversion on every H.264 frame (important on older phones such as Oppo A37f).
        long jpegInterval = useH264 ? 250 : 0; // up to ~4 fps fallback while H.264 is active
        if (jpegInterval > 0 && now - lastMjpegFrame < jpegInterval) return;
        lastMjpegFrame = now;
        baos.reset();
        new YuvImage(data, ImageFormat.NV21, w, h, null)
                .compressToJpeg(new Rect(0, 0, w, h), quality, baos);
        server.pushFrame(baos.toByteArray());
    }

    private void detectMotion(byte[] nv21,int w,int h,long now){
        int count=((w+15)/16)*((h+15)/16); byte[] sample=new byte[count]; int n=0,sum=0;
        for(int y=0;y<h;y+=16)for(int x=0;x<w;x+=16){int v=nv21[y*w+x]&255;sample[n++]=(byte)v;sum+=v;}
        byte[] old=previousLuma; previousLuma=sample; if(old==null||old.length!=sample.length||now-lastMotionEvent<1800)return;
        int diff=0;for(int i=0;i<sample.length;i++)diff+=Math.abs((sample[i]&255)-(old[i]&255));
        int avg=diff/Math.max(1,sample.length); int threshold=Math.max(2,21-motionSensitivity/4);
        if(avg>threshold){lastMotionEvent=now;if(server!=null)server.sendEvent("{\"event\":\"motion_detected\",\"delta\":"+avg+"}");}
    }
    private void sendDeviceStatus(){
        try{Intent b=registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));int level=b==null? -1:b.getIntExtra(BatteryManager.EXTRA_LEVEL,-1);int scale=b==null?100:b.getIntExtra(BatteryManager.EXTRA_SCALE,100);int temp=b==null?-1:b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,-1);int pct=scale>0?level*100/scale:level;float c=temp/10f;
            if(server!=null)server.sendEvent("{\"battery\":"+pct+",\"temp\":"+c+"}");}catch(Exception ignored){}
    }

    @Override public synchronized void onDestroy() {
        running = false;
        if (camera != null) { try{camera.setPreviewCallback(null); camera.stopPreview();}catch(Exception ignored){} camera.release(); camera = null; }
        if(previewTexture!=null){try{previewTexture.release();}catch(Exception ignored){} previewTexture=null;}
        stopEncoder();
        if(toneGenerator!=null){try{toneGenerator.release();}catch(Exception ignored){} toneGenerator=null;}
        if(uploadedPlayer!=null){try{uploadedPlayer.release();}catch(Exception ignored){} uploadedPlayer=null;}
        if (server != null) server.stop();
        if (wake != null && wake.isHeld()) wake.release();
        if (wifi != null && wifi.isHeld()) wifi.release();
        super.onDestroy();
    }

    // ---------------- H.264 (MediaCodec, byte-buffer input) ----------------

    private void startEncoder(int w, int h) throws Exception {
        MediaCodec c = MediaCodec.createEncoderByType("video/avc");
        try {
            colorFormat = -1;
            int[] fmts = c.getCodecInfo().getCapabilitiesForType("video/avc").colorFormats;
            for (int f : fmts) if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) colorFormat = f;
            if (colorFormat < 0)
                for (int f : fmts) if (f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) colorFormat = f;
            if (colorFormat < 0) throw new IllegalStateException("no usable color format");

            // bitrate from the Quality slider: 40% ~ 0.1 bit/pixel (640x480@20fps ~ 0.6 Mbps)
            int br = 1200000; // Balanced default; web UI can change it live.
            br = Math.max(200000, Math.min(2500000, br));

            MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
            f.setInteger(MediaFormat.KEY_BIT_RATE, br);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, userFps);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            c.start();
        } catch (Exception e) {
            c.release();
            throw e;
        }
        scratch = new byte[w * h * 3 / 2];
        config = null;
        codec = c;
        final MediaCodec enc = c;
        new Thread(() -> {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            try {
                while (codec == enc) {
                    int i = enc.dequeueOutputBuffer(info, 100000);
                    if (i < 0) continue;
                    ByteBuffer ob = enc.getOutputBuffer(i);
                    byte[] b = new byte[info.size];
                    ob.position(info.offset);
                    ob.limit(info.offset + info.size);
                    ob.get(b);
                    int flags = info.flags;
                    enc.releaseOutputBuffer(i, false);
                    if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) { config = b; continue; }
                    boolean key = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    byte[] cfg = config;
                    if (key && cfg != null) {
                        byte[] all = new byte[cfg.length + b.length];
                        System.arraycopy(cfg, 0, all, 0, cfg.length);
                        System.arraycopy(b, 0, all, cfg.length, b.length);
                        b = all;
                    }
                    server.pushH264(b, key);
                }
            } catch (Exception ignored) {} // codec stopped
        }).start();
    }

    private void encodeFrame(byte[] nv21, int w, int h) {
        try {
            MediaCodec c = codec;
            int i = c.dequeueInputBuffer(0);
            if (i < 0) return; // encoder busy: drop this frame
            int ySize = w * h, len = ySize * 3 / 2;
            System.arraycopy(nv21, 0, scratch, 0, ySize);
            if (colorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) {
                for (int j = ySize; j < len; j += 2) { scratch[j] = nv21[j + 1]; scratch[j + 1] = nv21[j]; } // VU -> UV
            } else {
                int u = ySize, v = ySize + ySize / 4;
                for (int j = ySize; j < len; j += 2) { scratch[v++] = nv21[j]; scratch[u++] = nv21[j + 1]; }
            }
            ByteBuffer ib = c.getInputBuffer(i);
            ib.clear();
            ib.put(scratch, 0, len);
            c.queueInputBuffer(i, 0, len, SystemClock.elapsedRealtimeNanos() / 1000, 0);
        } catch (Exception ignored) {}
    }

    private void requestKeyFrame() {
        try {
            MediaCodec c = codec;
            if (c == null) return;
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
        } catch (Exception ignored) {}
    }

    private void stopEncoder() {
        useH264 = false;
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try { c.stop(); } catch (Exception ignored) {}
            try { c.release(); } catch (Exception ignored) {}
        }
    }

    private Notification buildNotification() {
        PendingIntent pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), 0);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("cam", "MiniCam", NotificationManager.IMPORTANCE_LOW);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
            b = new Notification.Builder(this, "cam");
        } else {
            b = new Notification.Builder(this);
        }
        return b.setContentTitle("MiniCam đang phát").setContentText("Cổng " + PORT)
                .setSmallIcon(android.R.drawable.ic_menu_camera).setContentIntent(pi).build();
    }
}
