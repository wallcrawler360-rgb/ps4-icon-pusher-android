package com.ps4.iconpusher;

import android.content.ContentResolver;
import android.net.Uri;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class Ps4FtpBridge {
    private final MainActivity activity;
    private final WebView webView;
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    public Ps4FtpBridge(MainActivity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
    }

    @JavascriptInterface
    public void listDir(String host, int port, String path) {
        io.execute(() -> {
            FTPClient ftp = new FTPClient();
            try {
                ftp.setConnectTimeout(6000);
                ftp.connect(host.trim(), port);
                ftp.login("anonymous", "");
                ftp.enterLocalPassiveMode();

                String target = (path == null || path.isEmpty()) ? "/" : path;
                FTPFile[] files = ftp.listFiles(target);
                JSONArray arr = new JSONArray();
                for (FTPFile f : files) {
                    JSONObject obj = new JSONObject();
                    obj.put("name", f.getName());
                    obj.put("isDir", f.isDirectory());
                    obj.put("size", f.getSize());
                    arr.put(obj);
                }
                ftp.logout();
                sendToJs("onFtpList", target, arr.toString());
            } catch (Exception e) {
                sendToJsError("listDir", e.getMessage());
            } finally {
                try { if (ftp.isConnected()) ftp.disconnect(); } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface
    public void uploadIcon(String host, int port, String remotePath, String uriString) {
        io.execute(() -> {
            FTPClient ftp = new FTPClient();
            try {
                Uri uri = Uri.parse(uriString);
                ContentResolver resolver = activity.getContentResolver();
                try (InputStream in = resolver.openInputStream(uri)) {
                    if (in == null) {
                        sendToJsError("uploadIcon", "Could not open selected PNG");
                        return;
                    }
                    ftp.setConnectTimeout(6000);
                    ftp.connect(host.trim(), port);
                    ftp.login("anonymous", "");
                    ftp.enterLocalPassiveMode();
                    ftp.setFileType(FTP.BINARY_FILE_TYPE);

                    boolean ok = ftp.storeFile(remotePath, in);
                    ftp.logout();
                    if (ok) {
                        sendToJs("onFtpUploadDone", remotePath, "Uploaded");
                    } else {
                        sendToJsError("uploadIcon", ftp.getReplyString());
                    }
                }
            } catch (Exception e) {
                sendToJsError("uploadIcon", e.getMessage());
            } finally {
                try { if (ftp.isConnected()) ftp.disconnect(); } catch (Exception ignored) {}
            }
        });
    }

    private void sendToJs(String fn, String arg1, String arg2) {
        String js = String.format(
            "window.%s && window.%s(%s, %s);",
            fn, fn, JSONObject.quote(arg1), JSONObject.quote(arg2)
        );
        activity.runOnUiThread(() -> webView.evaluateJavascript(js, null));
    }

    private void sendToJsError(String fn, String msg) {
        String js = String.format(
            "window.onFtpError && window.onFtpError(%s, %s);",
            JSONObject.quote(fn), JSONObject.quote(msg == null ? "Unknown error" : msg)
        );
        activity.runOnUiThread(() -> webView.evaluateJavascript(js, null));
    }
}
