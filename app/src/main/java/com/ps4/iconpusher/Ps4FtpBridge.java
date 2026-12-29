package com.ps4.iconpusher;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class Ps4FtpBridge {
    private static final int MAX_THUMB_BYTES = 2 * 1024 * 1024;

    private final MainActivity activity;
    private final WebView webView;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile Uri pickedImageUri;

    public Ps4FtpBridge(MainActivity activity, WebView webView) {
        this.activity = activity;
        this.webView = webView;
    }

    @JavascriptInterface
    public void pickImage() {
        activity.runOnUiThread(activity::openImagePicker);
    }

    public void handlePickedImage(Uri uri) {
        if (uri == null) {
            sendToJsError("pickImage", "No image selected");
            return;
        }
        pickedImageUri = uri;
        io.execute(() -> {
            try {
                ContentResolver resolver = activity.getContentResolver();
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                try (InputStream boundsIn = resolver.openInputStream(uri)) {
                    if (boundsIn != null) {
                        BitmapFactory.decodeStream(boundsIn, null, opts);
                    }
                }

                Bitmap bitmap;
                try (InputStream rawIn = resolver.openInputStream(uri)) {
                    bitmap = BitmapFactory.decodeStream(rawIn);
                }
                if (bitmap == null) {
                    sendToJsError("pickImage", "Could not decode image");
                    return;
                }

                ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut);
                byte[] pngBytes = pngOut.toByteArray();

                File cachePng = new File(activity.getCacheDir(), "converted_icon0.png");
                try (FileOutputStream fos = new FileOutputStream(cachePng)) {
                    fos.write(pngBytes);
                }

                int w = opts.outWidth > 0 ? opts.outWidth : bitmap.getWidth();
                int h = opts.outHeight > 0 ? opts.outHeight : bitmap.getHeight();
                boolean is512 = (w == 512 && h == 512);

                // Downscale only for the UI preview data URL so evaluateJavascript stays snappy.
                Bitmap previewBmp = bitmap;
                if (bitmap.getWidth() > 256 || bitmap.getHeight() > 256) {
                    previewBmp = Bitmap.createScaledBitmap(bitmap, 256, 256, true);
                }
                ByteArrayOutputStream prevOut = new ByteArrayOutputStream();
                previewBmp.compress(Bitmap.CompressFormat.PNG, 85, prevOut);
                String previewBase64 = Base64.encodeToString(prevOut.toByteArray(), Base64.NO_WRAP);

                JSONObject info = new JSONObject();
                info.put("width", w);
                info.put("height", h);
                info.put("is512", is512);
                info.put("pngBytes", pngBytes.length);
                info.put("previewDataUrl", "data:image/png;base64," + previewBase64);

                sendToJs("onImageReady", info.toString(), is512 ? "512x512 PNG ready" : "Converted to PNG (NOT 512x512)");
            } catch (Exception e) {
                sendToJsError("pickImage", e.getMessage());
            }
        });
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
    public void fetchIconBase64(String host, int port, String remoteIconPath) {
        io.execute(() -> {
            FTPClient ftp = new FTPClient();
            try {
                ftp.setConnectTimeout(5000);
                ftp.connect(host.trim(), port);
                ftp.login("anonymous", "");
                ftp.enterLocalPassiveMode();
                ftp.setFileType(FTP.BINARY_FILE_TYPE);

                ByteArrayOutputStream out = new ByteArrayOutputStream();
                try (InputStream in = ftp.retrieveFileStream(remoteIconPath)) {
                    if (in == null) {
                        ftp.logout();
                        return;
                    }
                    byte[] buf = new byte[8192];
                    int read;
                    int total = 0;
                    while ((read = in.read(buf)) != -1) {
                        total += read;
                        if (total > MAX_THUMB_BYTES) {
                            ftp.completePendingCommand();
                            ftp.logout();
                            return;
                        }
                        out.write(buf, 0, read);
                    }
                }
                ftp.completePendingCommand();
                ftp.logout();

                byte[] bytes = out.toByteArray();
                if (bytes.length == 0) return;
                String b64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
                sendToJs("onFtpIconPreview", remoteIconPath, "data:image/png;base64," + b64);
            } catch (Exception ignored) {
                // Missing icon0.png in a subfolder is normal; leave placeholder.
            } finally {
                try { if (ftp.isConnected()) ftp.disconnect(); } catch (Exception ignored) {}
            }
        });
    }

    @JavascriptInterface
    public void uploadIcon(String host, int port, String remotePath, String ignoredUri) {
        io.execute(() -> {
            FTPClient ftp = new FTPClient();
            try {
                File cachePng = new File(activity.getCacheDir(), "converted_icon0.png");
                InputStream in;
                if (cachePng.exists() && cachePng.length() > 0) {
                    in = new FileInputStream(cachePng);
                } else if (pickedImageUri != null) {
                    Bitmap bitmap;
                    try (InputStream rawIn = activity.getContentResolver().openInputStream(pickedImageUri)) {
                        bitmap = BitmapFactory.decodeStream(rawIn);
                    }
                    if (bitmap == null) {
                        sendToJsError("uploadIcon", "Could not read selected image");
                        return;
                    }
                    ByteArrayOutputStream pngOut = new ByteArrayOutputStream();
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut);
                    in = new ByteArrayInputStream(pngOut.toByteArray());
                } else {
                    sendToJsError("uploadIcon", "Pick an image first");
                    return;
                }

                try (InputStream uploadStream = in) {
                    ftp.setConnectTimeout(6000);
                    ftp.connect(host.trim(), port);
                    ftp.login("anonymous", "");
                    ftp.enterLocalPassiveMode();
                    ftp.setFileType(FTP.BINARY_FILE_TYPE);

                    boolean ok = ftp.storeFile(remotePath, uploadStream);
                    ftp.logout();
                    if (ok) {
                        sendToJs("onFtpUploadDone", remotePath, "Uploaded PNG");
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
    @android.webkit.JavascriptInterface
    public void uploadPic1FromBase64(String host, int port, String titleId, String base64Image) {
        new Thread(() -> {
            org.apache.commons.net.ftp.FTPClient ftp = new org.apache.commons.net.ftp.FTPClient();
            String remoteDir = "/user/appmeta/" + titleId;
            try {
                byte[] raw = android.util.Base64.decode(base64Image, android.util.Base64.DEFAULT);
                java.io.File srcFile = new java.io.File(activity.getCacheDir(), "pic1_src.bin");
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(srcFile)) {
                    fos.write(raw);
                }

                Pic1Processor.Pic1Files pic1 =
                        Pic1Processor.preparePic1(activity, android.net.Uri.fromFile(srcFile));

                ftp.connect(host, port);
                ftp.login("anonymous", "");
                ftp.enterLocalPassiveMode();
                ftp.setFileType(org.apache.commons.net.ftp.FTP.BINARY_FILE_TYPE);

                boolean okPng;
                try (java.io.InputStream in = new java.io.FileInputStream(pic1.pngFile)) {
                    okPng = ftp.storeFile(remoteDir + "/pic1.png", in);
                }

                boolean okDds;
                try (java.io.InputStream in = new java.io.FileInputStream(pic1.ddsFile)) {
                    okDds = ftp.storeFile(remoteDir + "/pic1.dds", in);
                }

                ftp.logout();

                if (okPng && okDds) {
                    sendToJs("onFtpUploadDone", remoteDir, "Uploaded PIC1 PNG + DDS");
                } else {
                    sendToJsError("uploadPic1", ftp.getReplyString());
                }
            } catch (Exception e) {
                sendToJsError("uploadPic1", e.getMessage());
            } finally {
                try {
                    if (ftp.isConnected()) ftp.disconnect();
                } catch (Exception ignored) {}
            }
        }).start();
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
