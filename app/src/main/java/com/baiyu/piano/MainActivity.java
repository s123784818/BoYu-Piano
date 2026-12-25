package com.baiyu.piano;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.midi.MidiDevice;
import android.media.midi.MidiDeviceInfo;
import android.media.midi.MidiManager;
import android.media.midi.MidiOutputPort;
import android.media.midi.MidiReceiver;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends AppCompatActivity {

    private static final ParcelUuid BLE_MIDI_UUID =
            ParcelUuid.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700");

    private WebView webView;
    private MidiManager midiManager;
    private BluetoothLeScanner bleScanner;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> connectedBleAddresses = new HashSet<>();

    private ValueCallback<Uri[]> filePathCallback;
    private Uri cameraPhotoUri;

    private final ActivityResultLauncher<String[]> permsLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), r -> {});

    private final ActivityResultLauncher<Intent> fileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (filePathCallback == null) return;
                Uri[] results = null;
                if (result.getResultCode() == RESULT_OK) {
                    Intent data = result.getData();
                    if (data != null && data.getClipData() != null) {
                        int count = data.getClipData().getItemCount();
                        results = new Uri[count];
                        for (int i = 0; i < count; i++) {
                            results[i] = data.getClipData().getItemAt(i).getUri();
                        }
                    } else if (data != null && data.getData() != null) {
                        results = new Uri[]{data.getData()};
                    } else if (cameraPhotoUri != null) {
                        results = new Uri[]{cameraPhotoUri};
                    }
                }
                filePathCallback.onReceiveValue(results);
                filePathCallback = null;
            });

    private final MidiReceiver noteReceiver = new MidiReceiver() {
        @Override
        public void onSend(byte[] msg, int offset, int count, long timestamp) {
            int i = offset;
            int end = offset + count;
            while (i + 2 < end) {
                int b0 = msg[i] & 0xFF;
                if (b0 >= 0x80) {
                    int status = b0 & 0xF0;
                    int note = msg[i + 1] & 0x7F;
                    int vel = msg[i + 2] & 0x7F;
                    if (status == 0x90 && vel > 0) {
                        sendNoteToWeb(note, vel, true);
                    } else if (status == 0x80 || (status == 0x90 && vel == 0)) {
                        sendNoteToWeb(note, 0, false);
                    }
                    i += 3;
                } else {
                    i++;
                }
            }
        }
    };

    private final ScanCallback bleCallback = new ScanCallback() {
        @SuppressLint("MissingPermission")
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && midiManager != null) {
                String addr = result.getDevice().getAddress();
                if (addr != null && connectedBleAddresses.contains(addr)) return;
                if (addr != null) connectedBleAddresses.add(addr);
                String name = result.getDevice().getName();
                final String label = (name != null && !name.isEmpty()) ? name : addr;
                midiManager.openBluetoothDevice(result.getDevice(), device -> {
                    if (device == null) return;
                    bindMidiDevice(device);
                    notifyWebStatus("ble_connected", "藍牙 MIDI 已連線：" + label);
                }, mainHandler);
            }
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#07090E"));
        setContentView(webView);

        requestNeededPermissions();

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("file".equals(scheme) || "about".equals(scheme) || "blob".equals(scheme) || "data".equals(scheme)) {
                    return false;
                }
                String host = uri.getHost() != null ? uri.getHost() : "";
                if (host.contains("huggingface.co") || host.contains("hf.space")) {
                    return false;
                }
                Intent intent = new Intent(Intent.ACTION_VIEW, uri);
                startActivity(intent);
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;

                List<Intent> extraIntents = new ArrayList<>();
                Intent takePictureIntent = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                if (takePictureIntent.resolveActivity(getPackageManager()) != null) {
                    try {
                        File photoFile = createImageFile();
                        cameraPhotoUri = FileProvider.getUriForFile(
                                MainActivity.this,
                                getPackageName() + ".fileprovider",
                                photoFile
                        );
                        takePictureIntent.putExtra(MediaStore.EXTRA_OUTPUT, cameraPhotoUri);
                        extraIntents.add(takePictureIntent);
                    } catch (IOException ignored) {
                        cameraPhotoUri = null;
                    }
                }

                Intent contentIntent = new Intent(Intent.ACTION_GET_CONTENT);
                contentIntent.addCategory(Intent.CATEGORY_OPENABLE);
                contentIntent.setType("*/*");
                contentIntent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);

                Intent chooser = new Intent(Intent.ACTION_CHOOSER);
                chooser.putExtra(Intent.EXTRA_INTENT, contentIntent);
                chooser.putExtra(Intent.EXTRA_TITLE, "選擇樂譜照片、PDF 或 MIDI");
                if (!extraIntents.isEmpty()) {
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, extraIntents.toArray(new Intent[0]));
                }

                fileChooserLauncher.launch(chooser);
                return true;
            }
        });

        setupUsbMidi();
        webView.loadUrl("file:///android_asset/index.html");
    }

    private void setupUsbMidi() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        midiManager = (MidiManager) getSystemService(Context.MIDI_SERVICE);
        if (midiManager == null) return;

        for (MidiDeviceInfo info : midiManager.getDevices()) {
            midiManager.openDevice(info, this::bindMidiDevice, mainHandler);
        }
        midiManager.registerDeviceCallback(
        MidiManager.TRANSPORT_MIDI_BYTE_STREAM,
        cmd -> mainHandler.post(cmd),
        new MidiManager.DeviceCallback() {
            @Override
            public void onDeviceAdded(MidiDeviceInfo device) {
                midiManager.openDevice(device, MainActivity.this::bindMidiDevice, mainHandler);
                notifyWebStatus("usb_connected", "USB MIDI 已連線");
            }
        });
                new MidiManager.DeviceCallback() {
                    @Override
                    public void onDeviceAdded(MidiDeviceInfo device) {
                        midiManager.openDevice(device, MainActivity.this::bindMidiDevice, mainHandler);
                        notifyWebStatus("usb_connected", "USB MIDI 已連線");
                    }
                });
    }

    private void bindMidiDevice(MidiDevice device) {
        if (device == null) return;
        MidiDeviceInfo info = device.getInfo();
        for (int port = 0; port < info.getOutputPortCount(); port++) {
            MidiOutputPort out = device.openOutputPort(port);
            if (out != null) {
                out.connect(noteReceiver);
            }
        }
    }

    private void sendNoteToWeb(int note, int vel, boolean isOn) {
        mainHandler.post(() -> {
            String js = "if(window.onNativeMidiNote){window.onNativeMidiNote(" + note + "," + vel + "," + isOn + ");}";
            webView.evaluateJavascript(js, null);
        });
    }

    private void notifyWebStatus(String code, String text) {
        mainHandler.post(() -> {
            String safe = text.replace("'", "\'");
            String js = "if(window.onNativeMidiStatus){window.onNativeMidiStatus('" + code + "','" + safe + "');}";
            webView.evaluateJavascript(js, null);
        });
    }

    private void requestNeededPermissions() {
        List<String> list = new ArrayList<>();
        String[] base = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                ? new String[]{
                        Manifest.permission.CAMERA,
                        Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT
                }
                : new String[]{
                        Manifest.permission.CAMERA,
                        Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.ACCESS_FINE_LOCATION
                };
        for (String p : base) {
            if (ContextCompat.checkSelfPermission(this, p) != PackageManager.PERMISSION_GRANTED) {
                list.add(p);
            }
        }
        if (!list.isEmpty()) permsLauncher.launch(list.toArray(new String[0]));
    }

    private File createImageFile() throws IOException {
        String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        File storageDir = getExternalCacheDir();
        return File.createTempFile("BY_SCORE_" + timeStamp + "_", ".jpg", storageDir);
    }

    public class Bridge {
        @JavascriptInterface
        public void openBleMidiPicker() {
            mainHandler.post(() -> {
                BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
                if (adapter == null || !adapter.isEnabled()) {
                    notifyWebStatus("ble_off", "請先開啟系統藍牙");
                    return;
                }
                bleScanner = adapter.getBluetoothLeScanner();
                if (bleScanner == null) return;
                ScanFilter filter = new ScanFilter.Builder().setServiceUuid(BLE_MIDI_UUID).build();
                ScanSettings settings = new ScanSettings.Builder()
                        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                notifyWebStatus("scanning", "搜尋藍牙 MIDI 中...");
                try {
                    bleScanner.startScan(Collections.singletonList(filter), settings, bleCallback);
                    mainHandler.postDelayed(() -> {
                        try { bleScanner.stopScan(bleCallback); } catch (Exception ignored) {}
                    }, 9000);
                } catch (SecurityException e) {
                    notifyWebStatus("perm_denied", "缺少藍牙權限");
                }
            });
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
