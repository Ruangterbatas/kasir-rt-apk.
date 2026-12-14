package com.ruangterbatas.kasir;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintManager;
import android.util.Base64;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final String APP_URL = "https://ruang-terbatas.web.app";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");
    private static final int REQ_BT_PERMS = 1001;
    private static final int REQ_FILE_CHOOSER = 1002;
    private static final int REQ_SAVE_CSV = 1003;

    private WebView webView;
    private WebView activePrintWebView;
    private ValueCallback<Uri[]> fileUploadCallback;
    private String pendingCsvContent = null;
    private final ExecutorService btExecutor = Executors.newSingleThreadExecutor();

    private BluetoothSocket btSocket;
    private OutputStream btOut;
    private String connectedAddress = "";
    private String connectedName = "";

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            w.setStatusBarColor(Color.parseColor("#0D1017"));
            w.setNavigationBarColor(Color.parseColor("#0D1017"));
        }

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#0D1017"));
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.addJavascriptInterface(new AndroidPrinterBridge(), "AndroidPrinter");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    if (url.contains("ruang-terbatas.web.app") || url.contains("firebaseapp.com") || url.contains("accounts.google.com")) {
                        return false;
                    }
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                        return true;
                    } catch (Exception ignored) {}
                }
                return false;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (fileUploadCallback != null) {
                    fileUploadCallback.onReceiveValue(null);
                }
                fileUploadCallback = filePathCallback;
                try {
                    Intent intent = fileChooserParams.createIntent();
                    startActivityForResult(intent, REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    fileUploadCallback = null;
                    return false;
                }
            }
        });

        requestBtPermissionsIfNeeded();
        webView.loadUrl(APP_URL);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE_CHOOSER) {
            if (fileUploadCallback != null) {
                Uri[] results = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                fileUploadCallback.onReceiveValue(results);
                fileUploadCallback = null;
            }
            return;
        }
        if (requestCode == REQ_SAVE_CSV) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null && pendingCsvContent != null) {
                try (OutputStream os = getContentResolver().openOutputStream(data.getData())) {
                    if (os != null) {
                        os.write(pendingCsvContent.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                } catch (Exception ignored) {}
            }
            pendingCsvContent = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        closeSocketQuiet();
        btExecutor.shutdownNow();
        super.onDestroy();
    }

    private boolean hasBtPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestBtPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!hasBtPermissions()) {
                requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_CONNECT,
                        Manifest.permission.BLUETOOTH_SCAN
                }, REQ_BT_PERMS);
            }
        }
    }

    private void closeSocketQuiet() {
        try { if (btOut != null) btOut.close(); } catch (Exception ignored) {}
        try { if (btSocket != null) btSocket.close(); } catch (Exception ignored) {}
        btOut = null;
        btSocket = null;
    }

    private void evalJs(final String js) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (webView != null) {
                    webView.evaluateJavascript(js, null);
                }
            }
        });
    }

    private boolean connectInternal(String addressOrName) throws IOException {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) throw new IOException("Perangkat tidak memiliki Bluetooth");
        if (!adapter.isEnabled()) throw new IOException("Bluetooth HP/Tablet belum dinyalakan");
        if (!hasBtPermissions()) throw new IOException("Izin Bluetooth belum diberikan");

        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        BluetoothDevice target = null;
        if (bonded != null) {
            for (BluetoothDevice d : bonded) {
                if (d.getAddress().equalsIgnoreCase(addressOrName) ||
                        (d.getName() != null && d.getName().equalsIgnoreCase(addressOrName))) {
                    target = d;
                    break;
                }
            }
        }
        if (target == null) {
            throw new IOException("Printer belum dipasangkan di Setelan Bluetooth Android");
        }

        try { adapter.cancelDiscovery(); } catch (Exception ignored) {}
        closeSocketQuiet();

        BluetoothSocket sock = null;
        try {
            sock = target.createRfcommSocketToServiceRecord(SPP_UUID);
            sock.connect();
        } catch (Exception primaryErr) {
            try { if (sock != null) sock.close(); } catch (Exception ignored) {}
            try {
                Method m = target.getClass().getMethod("createRfcommSocket", int.class);
                sock = (BluetoothSocket) m.invoke(target, 1);
                sock.connect();
            } catch (Exception fallbackErr) {
                try { if (sock != null) sock.close(); } catch (Exception ignored) {}
                throw new IOException("Gagal menyambung ke " + (target.getName() != null ? target.getName() : target.getAddress()));
            }
        }

        btSocket = sock;
        btOut = sock.getOutputStream();
        connectedAddress = target.getAddress();
        connectedName = target.getName() != null ? target.getName() : target.getAddress();
        return true;
    }

    public class AndroidPrinterBridge {
        @JavascriptInterface
        public boolean isAvailable() {
            return true;
        }

        @JavascriptInterface
        public void printPage(final String jobName) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        PrintManager pm = (PrintManager) MainActivity.this.getSystemService(Context.PRINT_SERVICE);
                        if (pm != null && webView != null) {
                            String name = (jobName != null && !jobName.isEmpty()) ? jobName : "Laporan Kasir RT";
                            PrintDocumentAdapter adapter = webView.createPrintDocumentAdapter(name);
                            pm.print(name, adapter, new PrintAttributes.Builder().build());
                        }
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void printHtmlDocument(final String fullHtml, final String jobName) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        final String name = (jobName != null && !jobName.isEmpty()) ? jobName : "Laporan Kasir RT";
                        WebView pv = new WebView(MainActivity.this);
                        pv.setBackgroundColor(Color.WHITE);
                        WebSettings pws = pv.getSettings();
                        pws.setJavaScriptEnabled(false);
                        pws.setAllowFileAccess(false);
                        pv.setWebViewClient(new WebViewClient() {
                            @Override
                            public void onPageFinished(WebView view, String url) {
                                try {
                                    PrintManager pm = (PrintManager) MainActivity.this.getSystemService(Context.PRINT_SERVICE);
                                    if (pm != null) {
                                        PrintDocumentAdapter adapter = view.createPrintDocumentAdapter(name);
                                        PrintAttributes attrs = new PrintAttributes.Builder()
                                                .setMediaSize(PrintAttributes.MediaSize.ISO_A4)
                                                .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                                                .build();
                                        pm.print(name, adapter, attrs);
                                    }
                                } catch (Exception ignored) {}
                            }
                        });
                        activePrintWebView = pv;
                        pv.loadDataWithBaseURL(null, fullHtml != null ? fullHtml : "", "text/html", "UTF-8", null);
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void saveCsvFile(final String filename, final String csvContent) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        pendingCsvContent = csvContent != null ? csvContent : "";
                        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("text/csv");
                        intent.putExtra(Intent.EXTRA_TITLE, (filename != null && !filename.isEmpty()) ? filename : "laporan.csv");
                        startActivityForResult(intent, REQ_SAVE_CSV);
                    } catch (Exception e) {
                        pendingCsvContent = null;
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean isConnected() {
            return btSocket != null && btSocket.isConnected() && btOut != null;
        }

        @JavascriptInterface
        public String getConnectedName() {
            return connectedName;
        }

        @JavascriptInterface
        public String getConnectedAddress() {
            return connectedAddress;
        }

        @JavascriptInterface
        public void requestPermission() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    requestBtPermissionsIfNeeded();
                }
            });
        }

        @JavascriptInterface
        public String getPairedPrinters() {
            JSONArray arr = new JSONArray();
            try {
                if (!hasBtPermissions()) {
                    requestPermission();
                    return arr.toString();
                }
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter != null && adapter.isEnabled()) {
                    Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                    if (bonded != null) {
                        for (BluetoothDevice d : bonded) {
                            JSONObject obj = new JSONObject();
                            obj.put("name", d.getName() != null ? d.getName() : d.getAddress());
                            obj.put("address", d.getAddress());
                            arr.put(obj);
                        }
                    }
                }
            } catch (Exception ignored) {}
            return arr.toString();
        }

        @JavascriptInterface
        public void connect(final String addressOrName) {
            btExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        connectInternal(addressOrName);
                        evalJs("window.onAndroidBtResult && window.onAndroidBtResult(true, " +
                                JSONObject.quote(connectedName) + ", " +
                                JSONObject.quote(connectedAddress) + ", '')");
                    } catch (Exception e) {
                        String msg = e.getMessage() != null ? e.getMessage() : "Gagal konek Bluetooth";
                        evalJs("window.onAndroidBtResult && window.onAndroidBtResult(false, '', '', " + JSONObject.quote(msg) + ")");
                    }
                }
            });
        }

        @JavascriptInterface
        public void disconnect() {
            btExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    closeSocketQuiet();
                    connectedAddress = "";
                    connectedName = "";
                    evalJs("window.onAndroidBtDisconnected && window.onAndroidBtDisconnected()");
                }
            });
        }

        @JavascriptInterface
        public void printBase64(final String base64Payload) {
            btExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!isConnected()) {
                            if (connectedAddress != null && !connectedAddress.isEmpty()) {
                                connectInternal(connectedAddress);
                            } else {
                                throw new IOException("Printer Bluetooth belum terhubung");
                            }
                        }
                        byte[] raw = Base64.decode(base64Payload, Base64.DEFAULT);
                        int offset = 0;
                        int chunk = 512;
                        while (offset < raw.length) {
                            int len = Math.min(chunk, raw.length - offset);
                            btOut.write(raw, offset, len);
                            btOut.flush();
                            offset += len;
                            try { Thread.sleep(20); } catch (InterruptedException ignored) {}
                        }
                        evalJs("window.onAndroidPrintResult && window.onAndroidPrintResult(true, '')");
                    } catch (Exception e) {
                        closeSocketQuiet();
                        String msg = e.getMessage() != null ? e.getMessage() : "Gagal mencetak ke Bluetooth";
                        evalJs("window.onAndroidPrintResult && window.onAndroidPrintResult(false, " + JSONObject.quote(msg) + ")");
                    }
                }
            });
        }
    }
}
