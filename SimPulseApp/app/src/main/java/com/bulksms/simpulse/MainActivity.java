package com.bulksms.simpulse;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.telephony.SmsManager;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_PERMISSIONS = 1001;
    private static final String ACTION_SMS_SENT = "com.bulksms.simpulse.SMS_SENT";

    private WebView webView;
    private ValueCallback<Uri[]> fileUploadCallback;
    private String pendingExportContent = "";
    private final AtomicInteger smsRequestCounter = new AtomicInteger(100);
    private final ExecutorService httpExecutor = Executors.newCachedThreadPool();

    private ActivityResultLauncher<String[]> filePickerLauncher;
    private ActivityResultLauncher<Intent> createDocumentLauncher;

    private final BroadcastReceiver smsSentReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String logId = intent.getStringExtra("logId");
            String simLabel = intent.getStringExtra("simLabel");
            boolean isLastPart = intent.getBooleanExtra("isLastPart", true);
            if (logId == null) return;

            int resultCode = getResultCode();
            if (resultCode == Activity.RESULT_OK) {
                if (isLastPart) {
                    notifyJsSmsStatus(logId, "Sent", (simLabel != null ? simLabel : "SIM") + " • Sent");
                }
            } else {
                String reason = switch (resultCode) {
                    case SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "Generic failure";
                    case SmsManager.RESULT_ERROR_NO_SERVICE -> "No cellular service";
                    case SmsManager.RESULT_ERROR_NULL_PDU -> "Null PDU error";
                    case SmsManager.RESULT_ERROR_RADIO_OFF -> "Radio/SIM off";
                    default -> "Error code " + resultCode;
                };
                notifyJsSmsStatus(logId, "Failed", reason);
            }
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "UnspecifiedRegisterReceiverFlag"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        setContentView(webView);

        filePickerLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocument(),
                uri -> {
                    if (fileUploadCallback != null) {
                        fileUploadCallback.onReceiveValue(uri != null ? new Uri[]{uri} : null);
                        fileUploadCallback = null;
                    }
                }
        );

        createDocumentLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> {
                    if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                        Uri uri = result.getData().getData();
                        if (uri != null) {
                            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                                if (os != null) {
                                    os.write(pendingExportContent.getBytes(StandardCharsets.UTF_8));
                                    os.flush();
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    pendingExportContent = "";
                }
        );

        IntentFilter filter = new IntentFilter(ACTION_SMS_SENT);
        filter.addDataScheme("simpulse");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(smsSentReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(smsSentReceiver, filter);
        }

        WebSettings settings = webView.getSettings();
        settings.setDefaultTextEncodingName("UTF-8");
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> filePathCallback, FileChooserParams fileChooserParams) {
                if (fileUploadCallback != null) {
                    fileUploadCallback.onReceiveValue(null);
                }
                fileUploadCallback = filePathCallback;
                try {
                    filePickerLauncher.launch(new String[]{"text/plain", "text/csv", "*/*"});
                } catch (Exception e) {
                    fileUploadCallback = null;
                    return false;
                }
                return true;
            }
        });

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        webView.loadUrl("file:///android_asset/index.html");

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
            }
        });

        if (!hasRequiredPermissions()) {
            requestRequiredPermissions();
        }
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(smsSentReceiver);
        } catch (Exception ignored) {
        }
        httpExecutor.shutdownNow();
        super.onDestroy();
    }

    private boolean hasRequiredPermissions() {
        boolean sendSms = ContextCompat.checkSelfPermission(this, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED;
        boolean phoneState = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED;
        return sendSms && phoneState;
    }

    private void requestRequiredPermissions() {
        List<String> perms = new ArrayList<>();
        perms.add(Manifest.permission.SEND_SMS);
        perms.add(Manifest.permission.READ_PHONE_STATE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            perms.add(Manifest.permission.READ_PHONE_NUMBERS);
        }
        ActivityCompat.requestPermissions(this, perms.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            boolean granted = hasRequiredPermissions();
            webView.post(() -> webView.evaluateJavascript(
                    "window.onNativePermissionsResult && window.onNativePermissionsResult(" + granted + ")",
                    null
            ));
        }
    }

    private void notifyJsSmsStatus(String logId, String status, String note) {
        String js = "window.onNativeSmsStatus && window.onNativeSmsStatus("
                + JSONObject.quote(logId) + ","
                + JSONObject.quote(status) + ","
                + JSONObject.quote(note) + ")";
        webView.post(() -> webView.evaluateJavascript(js, null));
    }

    public class AndroidBridge {

        @JavascriptInterface
        public boolean hasPermissions() {
            return hasRequiredPermissions();
        }

        @JavascriptInterface
        public void requestPermissions() {
            runOnUiThread(MainActivity.this::requestRequiredPermissions);
        }

        @JavascriptInterface
        public String getSimCards() {
            JSONArray list = new JSONArray();
            if (ActivityCompat.checkSelfPermission(MainActivity.this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                return list.toString();
            }

            try {
                SubscriptionManager sm = (SubscriptionManager) getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                if (sm == null) return list.toString();
                List<SubscriptionInfo> infos = sm.getActiveSubscriptionInfoList();
                if (infos == null) return list.toString();

                for (SubscriptionInfo info : infos) {
                    JSONObject obj = new JSONObject();
                    int subId = info.getSubscriptionId();
                    int slotIdx = info.getSimSlotIndex();
                    CharSequence carrier = info.getCarrierName();
                    CharSequence display = info.getDisplayName();
                    String carrierStr = (carrier != null && carrier.length() > 0)
                            ? carrier.toString()
                            : (display != null ? display.toString() : "SIM " + (slotIdx + 1));

                    String phoneNum = "";
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            phoneNum = sm.getPhoneNumber(subId);
                        } else {
                            phoneNum = info.getNumber();
                        }
                    } catch (SecurityException ignored) {
                    }

                    obj.put("subId", subId);
                    obj.put("slotIndex", slotIdx);
                    obj.put("slotNumber", slotIdx + 1);
                    obj.put("carrierName", carrierStr);
                    obj.put("number", phoneNum != null ? phoneNum : "");
                    list.put(obj);
                }
            } catch (Exception ignored) {
            }
            return list.toString();
        }

        @JavascriptInterface
        public boolean sendSms(String logId, int subId, String destination, String message) {
            if (ActivityCompat.checkSelfPermission(MainActivity.this, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            try {
                SmsManager smsManager;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SmsManager base = getSystemService(SmsManager.class);
                    smsManager = (subId > 0) ? base.createForSubscriptionId(subId) : base;
                } else {
                    smsManager = (subId > 0)
                            ? SmsManager.getSmsManagerForSubscriptionId(subId)
                            : SmsManager.getDefault();
                }

                String simLabel = "SIM";
                try {
                    SubscriptionManager sm = (SubscriptionManager) getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                    if (sm != null && ActivityCompat.checkSelfPermission(MainActivity.this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
                        SubscriptionInfo info = sm.getActiveSubscriptionInfo(subId);
                        if (info != null) {
                            simLabel = "SIM " + (info.getSimSlotIndex() + 1) + " (" + info.getCarrierName() + ")";
                        }
                    }
                } catch (Exception ignored) {
                }

                ArrayList<String> parts = smsManager.divideMessage(message);
                if (parts.size() > 1) {
                    ArrayList<PendingIntent> sentIntents = new ArrayList<>();
                    for (int i = 0; i < parts.size(); i++) {
                        int reqCode = smsRequestCounter.incrementAndGet();
                        Intent intent = new Intent(ACTION_SMS_SENT);
                        intent.setPackage(getPackageName());
                        intent.setData(Uri.parse("simpulse://sms/" + reqCode));
                        intent.putExtra("logId", logId);
                        intent.putExtra("simLabel", simLabel);
                        intent.putExtra("isLastPart", i == parts.size() - 1);
                        PendingIntent pi = PendingIntent.getBroadcast(
                                MainActivity.this,
                                reqCode,
                                intent,
                                PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE
                        );
                        sentIntents.add(pi);
                    }
                    smsManager.sendMultipartTextMessage(destination, null, parts, sentIntents, null);
                } else {
                    int reqCode = smsRequestCounter.incrementAndGet();
                    Intent intent = new Intent(ACTION_SMS_SENT);
                    intent.setPackage(getPackageName());
                    intent.setData(Uri.parse("simpulse://sms/" + reqCode));
                    intent.putExtra("logId", logId);
                    intent.putExtra("simLabel", simLabel);
                    intent.putExtra("isLastPart", true);
                    PendingIntent pi = PendingIntent.getBroadcast(
                            MainActivity.this,
                            reqCode,
                            intent,
                            PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE
                    );
                    smsManager.sendTextMessage(destination, null, message, pi, null);
                }
                return true;
            } catch (Exception e) {
                notifyJsSmsStatus(logId, "Failed", e.getMessage() != null ? e.getMessage() : "Send exception");
                return false;
            }
        }

        @JavascriptInterface
        public void exportFile(String filename, String content, String mimeType) {
            runOnUiThread(() -> {
                pendingExportContent = content != null ? content : "";
                Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType(mimeType != null ? mimeType : "text/plain");
                intent.putExtra(Intent.EXTRA_TITLE, filename != null ? filename : "export.txt");
                createDocumentLauncher.launch(intent);
            });
        }

        @JavascriptInterface
        public void httpGetAsync(String reqId, String urlStr) {
            executeHttpRequest(reqId, "GET", urlStr, null);
        }

        @JavascriptInterface
        public void httpPostJsonAsync(String reqId, String urlStr, String jsonBody) {
            executeHttpRequest(reqId, "POST", urlStr, jsonBody != null ? jsonBody : "{}");
        }

        private void executeHttpRequest(String reqId, String method, String urlStr, String jsonBody) {
            httpExecutor.execute(() -> {
                int statusCode = 0;
                boolean ok = false;
                String responseBody = "";
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(urlStr);
                    conn = (HttpURLConnection) url.openConnection();
                    conn.setRequestMethod(method);
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(15000);
                    conn.setUseCaches(false);
                    conn.setRequestProperty("User-Agent", "SimPulse-Android/1.0");
                    conn.setRequestProperty("Accept", "application/json, text/plain, */*");

                    if (jsonBody != null && "POST".equalsIgnoreCase(method)) {
                        conn.setDoOutput(true);
                        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                        try (OutputStream os = conn.getOutputStream()) {
                            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
                            os.flush();
                        }
                    }

                    statusCode = conn.getResponseCode();
                    ok = statusCode >= 200 && statusCode < 300;
                    InputStream is = ok ? conn.getInputStream() : conn.getErrorStream();
                    if (is != null) {
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                            StringBuilder sb = new StringBuilder();
                            String line;
                            while ((line = br.readLine()) != null) {
                                sb.append(line).append('\n');
                            }
                            responseBody = sb.toString();
                        }
                    }
                } catch (Exception e) {
                    responseBody = e.getMessage() != null ? e.getMessage() : "Network error";
                } finally {
                    if (conn != null) {
                        conn.disconnect();
                    }
                }

                final int finalStatus = statusCode;
                final boolean finalOk = ok;
                final String finalBody = responseBody;
                String js = "window.onNativeHttpResult && window.onNativeHttpResult("
                        + JSONObject.quote(reqId) + ","
                        + finalOk + ","
                        + finalStatus + ","
                        + JSONObject.quote(finalBody) + ")";
                webView.post(() -> webView.evaluateJavascript(js, null));
            });
        }
    }
}
