package com.example.minicam;

import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import java.net.*;
import java.util.*;

public class MainActivity extends Activity {
    private SharedPreferences sp;
    private Spinner sizeSp;
    private SeekBar qBar, fBar;
    private TextView qTxt, fTxt, info;
    private EditText user, pass;
    private Button btn;
    private CheckBox h264;
    private final List<String> sizes = new ArrayList<>();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("cfg", MODE_PRIVATE);
        loadSizes();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(32, 32, 32, 32);
        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);

        root.addView(label("Độ phân giải"));
        sizeSp = new Spinner(this);
        sizeSp.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, sizes));
        int idx = sizes.indexOf(sp.getString("size", "640x480"));
        if (idx >= 0) sizeSp.setSelection(idx);
        root.addView(sizeSp);

        qTxt = label("");
        root.addView(qTxt);
        qBar = new SeekBar(this);
        qBar.setMax(80); // 10..90
        qBar.setProgress(sp.getInt("quality", 40) - 10);
        root.addView(qBar);

        fTxt = label("");
        root.addView(fTxt);
        fBar = new SeekBar(this);
        fBar.setMax(29); // 1..30
        fBar.setProgress(sp.getInt("fps", 20) - 1);
        root.addView(fBar);

        SeekBar.OnSeekBarChangeListener l = new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s, int p, boolean u) { updateLabels(); }
            public void onStartTrackingTouch(SeekBar s) {}
            public void onStopTrackingTouch(SeekBar s) {}
        };
        qBar.setOnSeekBarChangeListener(l);
        fBar.setOnSeekBarChangeListener(l);
        updateLabels();

        h264 = new CheckBox(this);
        h264.setText("Dùng H.264 (xem trên web bằng WebSocket + JMuxer)");
        h264.setChecked(sp.getBoolean("h264", false));
        root.addView(h264);

        root.addView(label("Tài khoản / Mật khẩu (để trống mật khẩu = không khóa)"));
        user = new EditText(this);
        user.setText(sp.getString("user", "admin"));
        root.addView(user);
        pass = new EditText(this);
        pass.setText(sp.getString("pass", ""));
        pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(pass);

        btn = new Button(this);
        btn.setOnClickListener(v -> toggle());
        root.addView(btn);

        info = label("");
        root.addView(info);
    }

    @Override protected void onResume() { super.onResume(); refresh(); }

    private void toggle() {
        if (StreamService.running) {
            stopService(new Intent(this, StreamService.class));
            btn.postDelayed(this::refresh, 300);
            return;
        }
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
            return;
        }
        sp.edit().putString("size", (String) sizeSp.getSelectedItem())
                .putInt("quality", qBar.getProgress() + 10)
                .putInt("fps", fBar.getProgress() + 1)
                .putBoolean("h264", h264.isChecked())
                .putString("user", user.getText().toString())
                .putString("pass", pass.getText().toString()).apply();
        Intent i = new Intent(this, StreamService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        btn.postDelayed(this::refresh, 800);
    }

    private void refresh() {
        boolean on = StreamService.running;
        btn.setText(on ? "DỪNG" : "BẮT ĐẦU");
        StringBuilder sb = new StringBuilder();
        if (on) {
            sb.append("Đang phát. Mở trên máy xem:\n");
            boolean h = sp.getBoolean("h264", false);
            for (String ip : localIps()) sb.append("http://").append(ip).append(':').append(StreamService.PORT)
                    .append("/   (xem trực tiếp H.264 hoặc MJPEG dự phòng)\n");
        }
        info.setText(sb.toString());
    }

    private List<String> localIps() {
        List<String> r = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && a instanceof Inet4Address) r.add(a.getHostAddress());
                }
            }
        } catch (SocketException ignored) {}
        return r;
    }

    private void loadSizes() {
        try {
            Camera c = Camera.open();
            List<Camera.Size> list = c.getParameters().getSupportedPreviewSizes();
            c.release();
            Collections.sort(list, (a, b) -> a.width * a.height - b.width * b.height);
            for (Camera.Size s : list) sizes.add(s.width + "x" + s.height);
        } catch (Exception e) {
            sizes.add("640x480");
        }
    }

    private void updateLabels() {
        qTxt.setText("Quality: " + (qBar.getProgress() + 10) + "%");
        fTxt.setText("FPS: " + (fBar.getProgress() + 1));
    }

    private TextView label(String t) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setPadding(0, 24, 0, 8);
        return v;
    }
}
