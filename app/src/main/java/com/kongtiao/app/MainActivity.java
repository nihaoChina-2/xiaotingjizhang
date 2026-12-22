package com.kongtiao.app;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.DocumentsContract;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.webkit.WebViewAssetLoader;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;

/**
 * 把 assets 里的单文件网页当成本地 App 跑：
 * 通过 https://appassets.androidplatform.net/assets/ 加载，localStorage 稳定可用，
 * 同时提供一个原生桥 ACAndroid.saveFile()，让「导出 CSV / 备份 JSON」能真正存到手机。
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1001;
    /* 1.18.137：选「Excel 存到哪个文件夹」用的系统文件夹选择器 */
    private static final int REQ_PICK_DIR = 1003;
    private static final String START_URL = "https://appassets.androidplatform.net/assets/index.html";

    private WebView web;
    private ValueCallback<Uri[]> pendingPicker;
    private volatile String pickDirCb = "";   // 等结果的 JS 回调号
    // 云备份请求走后台线程，避免在 UI 线程阻塞（同步 JS 桥会把界面卡死）
    private final java.util.concurrent.ExecutorService netPool =
            java.util.concurrent.Executors.newFixedThreadPool(2);
    private long lastCrashAt = 0L;   // 渲染进程崩溃时间，用于防止无限重启
    /* 1.18.130：从通知点进来的目标页（cloud/bak/health/update/list/add/stats），页面加载完后执行 */
    private volatile String pendingJump = "";

    /* ===== 事件通知：只在真发生事情时提醒一次，不做闹钟、不做每日提醒 ===== */
    private static final String CH_ID = "ac_events";
    private static final int REQ_NOTIF = 1002;
    private boolean isForeground = true;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        web = new WebView(this);
        web.setBackgroundColor(0xFFF5F7FA);
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        setContentView(web);

        final WebViewAssetLoader assetLoader = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        /* 1.18.155：不再死锁 100% —— 跟随系统字号，但最多放到 115%，防止把底栏和卡片挤变形 */
        int zoomPct = 100;
        try {
            float fs = getResources().getConfiguration().fontScale;
            zoomPct = Math.round(Math.min(1.15f, Math.max(1f, fs)) * 100);
        } catch (Throwable ignore) {}
        s.setTextZoom(zoomPct);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);

        web.addJavascriptInterface(new Bridge(), "ACAndroid");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handleAnyUrl(request.getUrl().toString());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return handleAnyUrl(url);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                applyPendingJump();
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // 渲染进程被系统回收（内存紧张时常见）：把旧 WebView 彻底丢掉，重建界面
                try{
                    if(view != null){
                        ViewGroup parent = (ViewGroup) view.getParent();
                        if(parent != null) parent.removeView(view);
                        view.destroy();
                    }
                }catch(Throwable ignored){}
                web = null;
                long now = System.currentTimeMillis();
                if(now - lastCrashAt < 15000L){   // 15 秒内又崩 → 不再重启，避免死循环
                    toast("页面反复异常，请重新打开应用");
                    finish();
                    return true;
                }
                lastCrashAt = now;
                toast("页面异常，正在自动恢复…");
                runOnUiThread(() -> {
                    try{ recreate(); }catch(Throwable t){ finish(); }
                });
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assetLoader.shouldInterceptRequest(request.getUrl());
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (pendingPicker != null) {
                    pendingPicker.onReceiveValue(null);
                }
                pendingPicker = callback;
                try {
                    Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(Intent.createChooser(intent, "选择备份文件"), REQ_PICK);
                    return true;
                } catch (Exception e) {
                    pendingPicker = null;
                    return false;
                }
            }
        });

        try{ ensureChannel(); }catch(Throwable ignore){}
        new android.os.Handler(Looper.getMainLooper()).postDelayed(() -> {
            try{ askNotifPerm(); }catch(Throwable ignore){}
        }, 1500L);

        readJumpFrom(getIntent());
        web.loadUrl(START_URL);
    }

    /* ===== 1.18.130：通知点击 → 直接打开对应功能 ===== */
    private void readJumpFrom(Intent it) {
        try {
            if (it == null) return;
            String j = it.getStringExtra("ac_jump");
            if (j != null && !j.trim().isEmpty()) pendingJump = j.trim();
        } catch (Throwable ignore) {}
    }

    private void applyPendingJump() {
        if (web == null) return;
        if (pendingJump == null || pendingJump.isEmpty()) return;
        web.postDelayed(new Runnable() {
            @Override public void run() {
                String cur = pendingJump;
                if (cur == null || cur.isEmpty()) return;
                pendingJump = "";
                try {
                    web.evaluateJavascript("window.acJump&&window.acJump(" + JSONObject.quote(cur) + ")", null);
                } catch (Throwable ignore) {}
            }
        }, 350L);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        readJumpFrom(intent);
        applyPendingJump();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_PICK) {
            if (pendingPicker == null) return;
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                result = new Uri[]{ data.getData() };
            }
            pendingPicker.onReceiveValue(result);
            pendingPicker = null;
            return;
        }
        if (requestCode == REQ_PICK_DIR) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                finishPickDir("cancel", "", "");
                return;
            }
            Uri u = data.getData();
            // 授权一次长期有效：App 重启后不用再选
            try {
                getContentResolver().takePersistableUriPermission(u,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (Throwable ignore) {}
            finishPickDir("ok", u.toString(), folderLabel(u));
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    protected void onResume() {
        super.onResume();
        isForeground = true;
    }

    /** 把选目录结果交回网页 */
    private void finishPickDir(final String code, final String uri, final String name) {
        final String cb = pickDirCb;
        pickDirCb = "";
        final String js = "window.__acFolderPicked&&window.__acFolderPicked("
                + JSONObject.quote(cb) + "," + JSONObject.quote(code) + ","
                + JSONObject.quote(uri) + "," + JSONObject.quote(name) + ")";
        runOnUiThread(new Runnable() {
            @Override public void run() {
                try { if (web != null) web.evaluateJavascript(js, null); } catch (Throwable ignore) {}
            }
        });
    }

    /** primary:Download → Download（下载）；选的是存储根 → 内部存储 */
    private String folderLabel(Uri tree) {
        try {
            String id = DocumentsContract.getTreeDocumentId(tree);
            String path = id.contains(":") ? id.substring(id.indexOf(':') + 1) : id;
            if (path == null || path.isEmpty()) return "内部存储";
            String last = path.substring(path.lastIndexOf('/') + 1);
            if (last.equalsIgnoreCase("Download")) return "Download（下载）";
            if (last.equalsIgnoreCase("Documents")) return "Documents（文档）";
            return last;
        } catch (Throwable t) {
            return "已选文件夹";
        }
    }

    @Override
    protected void onPause() {
        isForeground = false;
        // 切后台/退出前尽早给网页一次机会：先同步写 Excel，再试云备份（onStop 时进程可能已快被回收）
        if (web != null) {
            try {
                web.evaluateJavascript("window.acBeforeExit&&window.acBeforeExit();", null);
            } catch (Exception ignored) {}
        }
        super.onPause();
    }

    /** 系统返回键 / 边缘返回手势：先问网页要不要自己处理 */
    private void handleBack() {
        if (web == null) { finish(); return; }
        web.evaluateJavascript(
            "(function(){try{return window.acHandleBack?window.acHandleBack():false}catch(e){return false}})()",
            value -> {
                boolean handled = "true".equals(value);
                if (handled) return;
                if (web != null && web.canGoBack()) { web.goBack(); return; }
                moveTaskToBack(true);   // 已在首页：退到桌面，不杀进程
            });
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            handleBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    /** 通知渠道：静音、震动一次，级别默认，不打断干活 */
    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CH_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CH_ID, "记账事件提醒", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("云备份失败、账本没读全、存储快满、导入跳过等，只在发生时才提醒一次");
        ch.enableVibration(true);
        ch.setSound(null, null);
        ch.setShowBadge(true);
        nm.createNotificationChannel(ch);
    }

    private boolean notifGranted() {
        if (Build.VERSION.SDK_INT < 33) return true;
        try {
            return checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) { return true; }
    }

    private void askNotifPerm() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (notifGranted()) return;
        try {
            requestPermissions(new String[]{ "android.permission.POST_NOTIFICATIONS" }, REQ_NOTIF);
        } catch (Throwable ignore) {}
    }

    /**
     * 1.18.155 安全加固：只有本 App 自己的页面留在 WebView 里。
     * 以前点开外部 https 链接会在 WebView 内打开，而外部页面同样能用 ACAndroid 这座桥
     * （能触发下载安装 APK、往下载目录写文件、劫持剪贴板）。现在一律交给系统浏览器，
     * 外部页面就再也碰不到原生接口。
     */
    private boolean isAppHost(String url) {
        try {
            Uri u = Uri.parse(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase();
            return "appassets.androidplatform.net".equals(host);
        } catch (Throwable t) { return false; }
    }

    private boolean handleAnyUrl(String url) {
        if (url == null) return false;
        if (handleSpecialUrl(url)) return true;
        if (isAppHost(url)) return false;              // 自己的页面：照常在 WebView 里走
        try {
            Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim()));
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable t) {
            toast("没有能打开这个链接的应用");
        }
        return true;
    }

    /** tel: / sms: / mailto: 这类交给系统应用，不要塞进 WebView */
    private boolean handleSpecialUrl(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase();
        if (u.startsWith("tel:") || u.startsWith("sms:") || u.startsWith("mailto:")
                || u.startsWith("weixin:") || u.startsWith("alipays:") || u.startsWith("intent:")) {
            try {
                Intent it;
                if (u.startsWith("tel:")) {
                    it = new Intent(Intent.ACTION_DIAL, Uri.parse(url.trim()));
                } else {
                    it = new Intent(Intent.ACTION_VIEW, Uri.parse(url.trim()));
                }
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
            } catch (Exception e) {
                toast("没有可用的拨号应用");
            }
            return true;
        }
        return false;
    }

    /** 提供给网页调用的原生方法 */
    public class Bridge {

        /* ===== 1.18.137：让用户自己选「Excel 存到哪个文件夹」 ===== */

        /** 打开系统文件夹选择器；结果通过 window.__acFolderPicked(cb, code, uri, name) 回传 */
        @JavascriptInterface
        public void pickFolder(final String cb) { pickFolder(cb, ""); }
        @JavascriptInterface
        public void pickFolder(final String cb, final String mode) {
            pickDirCb = (cb == null) ? "" : cb;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                        // 先把选择器停在该停的地方，少翻两层
                        if (Build.VERSION.SDK_INT >= 26) {
                            try {
                                Uri start;
                                if ("doc".equals(mode)) {
                                    start = DocumentsContract.buildDocumentUri(
                                            "com.android.externalstorage.documents", "primary:Documents");
                                } else if ("download".equals(mode)) {
                                    start = DocumentsContract.buildDocumentUri(
                                            "com.android.externalstorage.documents", "primary:Download");
                                } else {
                                    start = Uri.parse("content://com.android.externalstorage.documents/root/primary");
                                }
                                i.putExtra("android.provider.extra.INITIAL_URI", start);
                            } catch (Throwable ignore) {}
                        }
                        startActivityForResult(i, REQ_PICK_DIR);
                    } catch (Throwable t) {
                        finishPickDir("err:" + t.getMessage(), "", "");
                    }
                }
            });
        }

        /** 目录名：primary:Download → Download；选的是存储根 → 内部存储 */
        @JavascriptInterface
        public String folderLabelOf(String uriStr) {
            try { return folderLabel(Uri.parse(uriStr)); } catch (Throwable t) { return "文件夹"; }
        }

        /** 同名覆盖写到用户选的目录（自动 Excel 用），返回值跟 saveFileReplace 一致 */
        @JavascriptInterface
        public String saveFileReplaceToFolder(String treeUri, String name, String base64, String mime) {
            return writeToFolder(treeUri, name, base64, mime, true);
        }

        /** 普通导出写到用户选的目录，重名就自动加 (2)(3) 不覆盖旧文件 */
        @JavascriptInterface
        public String saveFileToFolder(String treeUri, String name, String base64, String mime) {
            return writeToFolder(treeUri, name, base64, mime, false);
        }

        private String writeToFolder(String treeUri, String name, String base64, String mime, boolean replace) {
            try {
                if (name == null || name.trim().isEmpty()) name = "空调记账.xlsx";
                if (treeUri == null || treeUri.trim().isEmpty()) return "err:no-dir";
                Uri tree = Uri.parse(treeUri);
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                final String safeMime = (mime == null || mime.isEmpty())
                        ? "application/octet-stream" : mime.split(";")[0].trim();
                String rootId = DocumentsContract.getTreeDocumentId(tree);

                Uri existing = findChild(tree, rootId, name);
                if (existing != null) {
                    if (!replace) {
                        // 导出不覆盖：换个新名字
                        String base = name, ext = "";
                        int dot = name.lastIndexOf('.');
                        if (dot > 0) { base = name.substring(0, dot); ext = name.substring(dot); }
                        int n = 2;
                        while (existing != null && n < 500) {
                            existing = findChild(tree, rootId, base + "(" + n + ")" + ext);
                            if (existing == null) name = base + "(" + n + ")" + ext;
                            else n++;
                        }
                    }
                }
                OutputStream os;
                String res;
                if (existing != null) {
                    os = getContentResolver().openOutputStream(existing, "wt");
                    res = "ok:updated";
                } else {
                    Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId);
                    ContentValues cv = new ContentValues();
                    cv.put(DocumentsContract.Document.COLUMN_DISPLAY_NAME, name);
                    cv.put(DocumentsContract.Document.COLUMN_MIME_TYPE, safeMime);
                    Uri created = getContentResolver().insert(children, cv);
                    if (created == null) return "err:create";
                    os = getContentResolver().openOutputStream(created, "wt");
                    res = "ok:created";
                }
                if (os == null) return "err:stream";
                os.write(bytes);
                os.flush();
                os.close();
                if (!replace) toast("已保存到「" + folderLabel(tree) + "」：" + name);
                return res;
            } catch (SecurityException se) {
                return "err:perm";      // 授权失效（换了手机 / 撤了权限），页面会提示重选
            } catch (Throwable t) {
                return "err:" + (t.getMessage() == null ? "write" : t.getMessage());
            }
        }

        private Uri findChild(Uri tree, String parentDocId, String name) {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId);
            android.database.Cursor c = null;
            try {
                c = getContentResolver().query(children, new String[]{
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null);
                while (c != null && c.moveToNext()) {
                    if (name.equals(c.getString(1))) {
                        return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0));
                    }
                }
            } catch (Throwable ignore) {
            } finally {
                try { if (c != null) c.close(); } catch (Throwable ignore) {}
            }
            return null;
        }

        /** 异步版：写文件放到后台线程，界面不卡（结果通过 window.__acFileDone 回调） */
        @JavascriptInterface
        public void saveFileReplaceAsync(final String rid, final String name,
                                         final String base64, final String mime) {
            netPool.execute(new Runnable() {
                @Override public void run() {
                    String res;
                    try { res = saveFileReplace(name, base64, mime); }
                    catch (Throwable t) { res = "err:" + t.getMessage(); }
                    final String js = "window.__acFileDone&&window.__acFileDone("
                            + JSONObject.quote(rid) + "," + JSONObject.quote(res) + ")";
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            try { if (web != null) web.evaluateJavascript(js, null); } catch (Throwable ignore) {}
                        }
                    });
                }
            });
        }

        /** 1.18.169：本地备份统一文件夹 —— Excel / JSON / CSV 都落到「下载/空调记账/」，
         *  不再散在下载目录根上，用文件管理器一眼能找到。 */
        private static final String SUB_DIR = "空调记账";

        /** 1.18.169：再按格式分子文件夹，Excel / JSON / CSV 各一格，找起来不混 */
        private static String typeSub(String name){
            String n = (name == null) ? "" : name.toLowerCase();
            if (n.endsWith(".xlsx") || n.endsWith(".xls")) return "Excel";
            if (n.endsWith(".json")) return "JSON";
            if (n.endsWith(".csv"))  return "CSV";
            return "其他";
        }
        private static String relPathFor(String name){
            return Environment.DIRECTORY_DOWNLOADS + "/" + SUB_DIR + "/" + typeSub(name);
        }
        /** 打开「下载/空调记账」，让用户自己去翻三个子文件夹。
         *  1.18.183：以前在 WebView 的 JS 线程里直接 startActivity，会抛
         *  「Calling startActivity() from outside of an Activity context」被吞掉，
         *  表现为点了「打开」毫无反应。现在切主线程执行，并且先问有没有应用能接，
         *  没有就直接用 Toast 把路径说清楚。 */
        @JavascriptInterface
        public String openFolder(String sub){
            try{
                String rel = Environment.DIRECTORY_DOWNLOADS + "/" + SUB_DIR;
                if (sub != null && !sub.isEmpty()) rel = rel + "/" + sub;
                final Uri uri = DocumentsContract
                        .buildDocumentUri("com.android.externalstorage.documents", "primary:" + rel);
                final String finalRel = rel;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        try {
                            Intent i = new Intent(Intent.ACTION_VIEW);
                            i.setDataAndType(uri, "vnd.android.document/directory");
                            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            if (i.resolveActivity(getPackageManager()) != null) {
                                startActivity(i);
                                return;
                            }
                            Intent t = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                            t.putExtra("android.provider.extra.INITIAL_URI", uri);
                            if (t.resolveActivity(getPackageManager()) != null) {
                                startActivity(t);
                                return;
                            }
                            Toast.makeText(MainActivity.this,
                                    "没有能打开文件夹的应用，请到文件管理里找 " + finalRel,
                                    Toast.LENGTH_LONG).show();
                        } catch (Throwable t) {
                            try {
                                Toast.makeText(MainActivity.this,
                                        "打开文件夹失败，请到文件管理里找 " + finalRel,
                                        Toast.LENGTH_LONG).show();
                            } catch (Throwable ignore) {}
                        }
                    }
                });
                return "ok";
            }catch(Exception e){ return "err:" + e.getMessage(); }
        }

        /** 同名覆盖式保存（自动 Excel 备份用）：不弹提示、不留重复文件 */
        @JavascriptInterface
        public String saveFileReplace(String name, String base64, String mime) {
            try {
                if (name == null || name.trim().isEmpty()) name = "空调记账.xlsx";
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                final String safeMime = (mime == null || mime.isEmpty())
                        ? "application/octet-stream" : mime.split(";")[0].trim();

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    final String rel = relPathFor(name);
                    Uri existing = findDownload(name, rel);
                    if (existing != null) {
                        OutputStream os = getContentResolver().openOutputStream(existing, "wt");
                        if (os != null) {
                            os.write(bytes); os.flush(); os.close();
                            return "ok:updated";
                        }
                    }
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    cv.put(MediaStore.Downloads.MIME_TYPE, safeMime);
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, rel);
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) return "err:insert";
                    OutputStream os2 = getContentResolver().openOutputStream(uri);
                    if (os2 == null) return "err:stream";
                    os2.write(bytes); os2.flush(); os2.close();
                    return "ok:created";
                }

                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir != null) dir = new File(dir, SUB_DIR);
                if (dir != null && !dir.exists()) dir.mkdirs();
                File f = new File(dir, name);
                FileOutputStream fos = new FileOutputStream(f);   // 同名直接覆盖
                fos.write(bytes); fos.flush(); fos.close();
                return "ok:updated";
            } catch (Exception e) {
                return "err:" + e.getMessage();
            }
        }

        private Uri findDownload(String name, String rel) {
            try {
                Uri collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                String[] proj = new String[]{ MediaStore.Downloads._ID };
                String sel = MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                        + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?";
                String[] args = new String[]{ name, rel + "%" };
                try (android.database.Cursor c = getContentResolver()
                        .query(collection, proj, sel, args, null)) {
                    if (c != null && c.moveToFirst()) {
                        long id = c.getLong(0);
                        return android.content.ContentUris.withAppendedId(collection, id);
                    }
                }
            } catch (Exception ignored) {}
            return null;
        }

        public String saveFile(String name, String base64, String mime) {
            try {
                if (name == null || name.trim().isEmpty()) name = "export.txt";
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                final String safeMime = (mime == null || mime.isEmpty())
                        ? "application/octet-stream"
                        : mime.split(";")[0].trim();

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                    cv.put(MediaStore.Downloads.MIME_TYPE, safeMime);
                    cv.put(MediaStore.Downloads.RELATIVE_PATH, relPathFor(name));
                    Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) return "err:insert";
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) return "err:stream";
                    os.write(bytes);
                    os.flush();
                    os.close();
                    toast("已保存到「下载/空调记账/" + typeSub(name) + "」：" + name);
                    return "ok";
                }

                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir != null) dir = new File(new File(dir, SUB_DIR), typeSub(name));
                if (dir != null && !dir.exists()) dir.mkdirs();
                File f = new File(dir, name);
                FileOutputStream fos = new FileOutputStream(f);
                fos.write(bytes);
                fos.flush();
                fos.close();
                toast("已保存：" + f.getAbsolutePath());
                return "ok";
            } catch (Exception e) {
                return "err:" + e.getMessage();
            }
        }

        /**
         * 1.18.143：把窗口/WebView 的焦点拉回来再写剪贴板。
         * 安卓 10+ 起，应用窗口没拿到焦点时写剪贴板会被系统静默丢弃（读回也返回空），
         * 这就是以前"点了复制没反应、切一下后台再回来就能复制"的根因。
         */
        private void focusForClipboard() {
            try {
                if (!hasWindowFocus()) {
                    getWindow().getDecorView().requestFocus();
                }
                if (web != null && !web.hasFocus()) {
                    web.requestFocus();
                }
            } catch (Throwable ignore) {}
        }

        /** 只写不校验：写入这一步没抛异常就算成功（读回校验交给稍后的异步复查） */
        private String writeClipOnly(String val) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm == null) return "err:clip";
                cm.setPrimaryClip(ClipData.newPlainText("空调记账", val));
                return "ok";
            } catch (Throwable t) {
                return "err:" + (t.getMessage() == null ? "clip" : t.getMessage());
            }
        }

        /** 写入后延迟复查：读不到或内容不一致就再补写一次；只做补救，不改变已回调给页面的结果 */
        private void verifyAndRewrite(final String val) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm == null) return;
                boolean same = false;
                try {
                    ClipData back = cm.getPrimaryClip();
                    if (back != null && back.getItemCount() > 0) {
                        CharSequence got = back.getItemAt(0).coerceToText(MainActivity.this);
                        same = got != null && val.contentEquals(got.toString());
                    }
                } catch (Throwable ignore) { same = false; }
                if (same) return;
                focusForClipboard();
                cm.setPrimaryClip(ClipData.newPlainText("空调记账", val));
            } catch (Throwable ignore) {}
        }

        /** 保留旧方法名，行为改为"写入即成功"，避免再因读回失败骗用户说复制失败 */
        private String setClipAndVerify(String val) {
            focusForClipboard();
            String r = writeClipOnly(val);
            if ("ok".equals(r)) {
                new android.os.Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                    @Override public void run() { verifyAndRewrite(val); }
                }, 260L);
            }
            return r;
        }

        /**
         * 1.18.143：异步复制。主线程写剪贴板，写完回调页面 window.acCopyDone(rid, "ok"/"err:...")。
         * 不再在 JS 线程里 latch 等主线程，页面不会顿一下，也不会因为等超时误判失败。
         */
        @JavascriptInterface
        public void copyTextAsync(final String rid, final String text) {
            final String val = text == null ? "" : text;
            final String id = rid == null ? "" : rid;
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    String r;
                    if (val.isEmpty()) {
                        r = "err:empty";
                    } else {
                        focusForClipboard();
                        r = writeClipOnly(val);
                        if ("ok".equals(r)) {
                            final String v2 = val;
                            new android.os.Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                                @Override public void run() { verifyAndRewrite(v2); }
                            }, 260L);
                        }
                    }
                    final String res = r;
                    try {
                        if (web != null) {
                            final String js = "window.acCopyDone&&window.acCopyDone("
                                    + jsQuote(id) + "," + jsQuote(res) + ")";
                            web.post(new Runnable() {
                                @Override public void run() {
                                    try { web.evaluateJavascript(js, null); } catch (Throwable ignore) {}
                                }
                            });
                        }
                    } catch (Throwable ignore) {}
                }
            });
        }

        /** JS 字符串字面量：把 ' " \\ \n 都转义掉，避免注入/截断 */
        private String jsQuote(String s) {
            if (s == null) return "''";
            StringBuilder b = new StringBuilder("'");
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '\\': b.append("\\\\"); break;
                    case '\'': b.append("\\'"); break;
                    case '"': b.append("\\\""); break;
                    case '\n': b.append("\\n"); break;
                    case '\r': b.append("\\r"); break;
                    default: b.append(c);
                }
            }
            return b.append("'").toString();
        }

        /** 写系统剪贴板：WebView 里 navigator.clipboard / execCommand 常被限制，交给原生最稳 */
        @JavascriptInterface
        public String copyText(final String text) {
            try {
                final String val = text == null ? "" : text;
                if (val.isEmpty()) return "err:empty";
                if (Looper.myLooper() == Looper.getMainLooper()) return setClipAndVerify(val);
                final String[] res = { "err:clip" };
                final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        res[0] = setClipAndVerify(val);
                        latch.countDown();
                    }
                });
                latch.await(1800, java.util.concurrent.TimeUnit.MILLISECONDS);
                return res[0];
            } catch (Exception e) {
                return "err:" + e.getMessage();
            }
        }

        /** 拨号：直接调起系统拨号盘 */
        @JavascriptInterface
        public String dial(String number) {
            try {
                String n = number == null ? "" : number.replaceAll("[^0-9+]", "");
                if (n.isEmpty()) return "err:empty";
                Intent it = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + n));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
                return "ok";
            } catch (Exception e) {
                return "err:" + e.getMessage();
            }
        }

        @JavascriptInterface
        public String platform() {
            return "android";
        }

        /**
         * 事件通知：网页侧判断该不该提醒，这里只负责真发。
         * 返回 ok / no_perm / err:...
         */
        @JavascriptInterface
        public String notifyEvent(String title, String text, String target) {
            try {
                if (!notifGranted()) return "no_perm";
                ensureChannel();
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm == null) return "err:no_nm";
                final String t = (title == null || title.trim().isEmpty()) ? "记账提醒" : title.trim();
                final String c = (text == null) ? "" : text.trim();
                Intent it = new Intent(MainActivity.this, MainActivity.class);
                it.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                /* 1.18.130：把「该跳到哪个功能」带过去，点通知直接落到那一页 */
                if (target != null && !target.trim().isEmpty()) it.putExtra("ac_jump", target.trim());
                int piFlag = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) piFlag |= PendingIntent.FLAG_IMMUTABLE;
                int reqCode = 7 + Math.abs((target == null ? "" : target.trim()).hashCode() % 900);
                PendingIntent pi = PendingIntent.getActivity(MainActivity.this, reqCode, it, piFlag);
                Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                        ? new Notification.Builder(MainActivity.this, CH_ID)
                        : new Notification.Builder(MainActivity.this);
                b.setSmallIcon(android.R.drawable.stat_notify_chat)
                        .setContentTitle(t)
                        .setContentText(c)
                        .setStyle(new Notification.BigTextStyle().bigText(c))
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(true)
                        .setDefaults(Notification.DEFAULT_VIBRATE)
                        .setContentIntent(pi);
                nm.notify((int) (System.currentTimeMillis() % 100000), b.build());
                return "ok";
            } catch (Throwable t) {
                return "err:" + t.getMessage();
            }
        }

        /** 通知自检：权限 / 渠道 / 系统版本 / 是否在前台 */
        @JavascriptInterface
        public String notifState() {
            try {
                JSONObject o = new JSONObject();
                o.put("perm", notifGranted() ? "granted" : "denied");
                String ch = "legacy";
                if (Build.VERSION.SDK_INT >= 26) {
                    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                    NotificationChannel c = (nm == null) ? null : nm.getNotificationChannel(CH_ID);
                    ch = (c == null) ? "none" : (c.getImportance() == NotificationManager.IMPORTANCE_NONE ? "off" : "on");
                }
                o.put("channel", ch);
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("fg", isForeground);
                return o.toString();
            } catch (Throwable t) {
                return "{}";
            }
        }

        @JavascriptInterface
        public boolean isForeground() {
            return isForeground;
        }

        /** 直接跳到本 App 的通知设置，方便手动放行（iQOO 常要自己开） */
        @JavascriptInterface
        public String openNotifSettings() {
            try {
                Intent it;
                if (Build.VERSION.SDK_INT >= 26) {
                    it = new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                    it.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName());
                } else {
                    it = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    it.setData(Uri.parse("package:" + getPackageName()));
                }
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
                return "ok";
            } catch (Throwable t) {
                return "err:" + t.getMessage();
            }
        }

        /**
         * 云备份专用的 HTTP 代理：WebView 里受同源策略限制连不上坚果云 WebDAV，
         * 交给原生去发请求。method 支持 GET / PUT / DELETE。
         * 返回 {"status":200,"body":"..."}，失败返回 status = -1。
         */
        @JavascriptInterface
        public String doRequest(String method, String url, String user, String pass, String body) {
            return doRequestSync(method, url, user, pass, body);
        }

        /** 异步版：结果通过 window.__acReqDone(rid, 结果字符串) 回调，不阻塞界面 */
        @JavascriptInterface
        public void doRequestAsync(final String rid, final String method, final String url,
                                   final String user, final String pass, final String body) {
            netPool.execute(new Runnable() {
                @Override public void run() {
                    String res;
                    try { res = doRequestSync(method, url, user, pass, body); }
                    catch (Throwable t) { res = "{\"status\":-1,\"body\":\"request failed\"}"; }
                    final String js = "window.__acReqDone&&window.__acReqDone("
                            + JSONObject.quote(rid) + "," + JSONObject.quote(res) + ")";
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            try { if (web != null) web.evaluateJavascript(js, null); } catch (Throwable ignore) {}
                        }
                    });
                }
            });
        }

        /**
         * 应用内升级：后台下载最新 APK，下完调起系统安装界面。
         * 进度/结果通过 window.__acUpd(kind, pct, extra) 回调 JS。
         * kind = prog / done / err
         */
        @JavascriptInterface
        public void installUpdate(final String rid, final String url) {
            if (url == null || !url.startsWith("http")) { emitUpd("err", 0, "地址无效"); return; }
            if (!updHostOk(url)) { emitUpd("err", 0, "来源不受信任"); return; }   // 1.18.155
            netPool.execute(new Runnable() {
                @Override public void run() {
                    java.net.HttpURLConnection conn = null;
                    java.io.File apk = new java.io.File(getCacheDir(), "update.apk");
                    try {
                        if (apk.exists() && !apk.delete()) { /* 删不掉就覆盖写 */ }
                        conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                        conn.setInstanceFollowRedirects(true);
                        conn.setConnectTimeout(10000);
                        conn.setReadTimeout(30000);
                        conn.setRequestProperty("Accept", "*/*");
                        conn.setRequestProperty("User-Agent", "liting-kongtiao-updater");
                        int code = conn.getResponseCode();
                        if (code != 200 && code != 206) throw new Exception("服务器返回 " + code);
                        long total = conn.getContentLength();
                        InputStream is = conn.getInputStream();
                        FileOutputStream fos = new FileOutputStream(apk);
                        byte[] buf = new byte[8192];
                        long done = 0; int n, lastPct = -1;
                        while ((n = is.read(buf)) > 0) {
                            fos.write(buf, 0, n);
                            done += n;
                            if (total > 0) {
                                int pct = (int) (done * 100 / total);
                                if (pct >= lastPct + 10) { lastPct = pct; emitUpd("prog", pct, ""); }
                            }
                        }
                        fos.flush(); fos.close(); is.close();
                        if (apk.length() < 30000) throw new Exception("安装包不完整");
                        emitUpd("done", 100, "");
                        final java.io.File f = apk;
                        runOnUiThread(new Runnable() { @Override public void run() { launchInstall(f); } });
                    } catch (Throwable t) {
                        emitUpd("err", 0, String.valueOf(t.getMessage()));
                    } finally {
                        if (conn != null) conn.disconnect();
                    }
                }
            });
        }

        @JavascriptInterface
        public void setChrome(final String barHex, final boolean darkOnBar,
                              final String navHex, final boolean darkOnNav) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        android.view.Window w = getWindow();
                        if (barHex != null && barHex.startsWith("#")) {
                            w.setStatusBarColor(Color.parseColor(barHex));
                        }
                        if (navHex != null && navHex.startsWith("#")) {
                            w.setNavigationBarColor(Color.parseColor(navHex));
                        }
                        View dv = w.getDecorView();
                        int f = dv.getSystemUiVisibility();
                        if (darkOnBar) f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        else f &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                        if (Build.VERSION.SDK_INT >= 26) {
                            if (darkOnNav) f |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                            else f &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                        }
                        dv.setSystemUiVisibility(f);
                    } catch (Throwable ignored) {}
                }
            });
        }

        @JavascriptInterface
        public String doRequestSync(String method, String url, String user, String pass, String body) {
            java.net.HttpURLConnection conn = null;
            try {
                conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                conn.setRequestMethod(method == null ? "GET" : method.toUpperCase());
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(25000);
                conn.setRequestProperty("Authorization", "Basic " + Base64.encodeToString(
                        ((user == null ? "" : user) + ":" + (pass == null ? "" : pass)).getBytes("UTF-8"),
                        Base64.NO_WRAP));
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setRequestProperty("Accept", "*/*");

                if (body != null && body.length() > 0 && !"GET".equalsIgnoreCase(method)) {
                    conn.setDoOutput(true);
                    byte[] raw = body.getBytes("UTF-8");
                    conn.setFixedLengthStreamingMode(raw.length);
                    OutputStream os = conn.getOutputStream();
                    os.write(raw);
                    os.flush();
                    os.close();
                }

                int code = conn.getResponseCode();
                InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String text = "";
                if (is != null) {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                    is.close();
                    text = new String(bos.toByteArray(), "UTF-8");
                }
                JSONObject out = new JSONObject();
                out.put("status", code);
                out.put("body", text);
                return out.toString();
            } catch (Exception e) {
                try {
                    JSONObject out = new JSONObject();
                    out.put("status", -1);
                    out.put("body", String.valueOf(e.getMessage()));
                    return out.toString();
                } catch (Exception e2) {
                    return "{\"status\":-1,\"body\":\"request failed\"}";
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
    }

    /** 1.18.155：只允许从我们自己的分发域名下载升级包，防止被别的链接诱导装木马 */
    private static final String[] UPD_HOST_SUFFIX = {
            "doubaocdn.com", "doubao.com", "doubao.link", "byteimg.com", "bytecdn.cn", "bytedance.com"
    };
    private boolean updHostOk(String url) {
        try {
            String host = Uri.parse(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase();
            for (String suf : UPD_HOST_SUFFIX) {
                if (host.equals(suf) || host.endsWith("." + suf)) return true;
            }
        } catch (Throwable ignore) {}
        return false;
    }

    /** 更新进度回调到网页 */
    private void emitUpd(final String kind, final int pct, final String extra) {
        final String js = "window.__acUpd&&window.__acUpd(" + org.json.JSONObject.quote(kind) + ","
                + pct + "," + org.json.JSONObject.quote(extra == null ? "" : extra) + ")";
        runOnUiThread(new Runnable() {
            @Override public void run() {
                try { if (web != null) web.evaluateJavascript(js, null); } catch (Throwable ignore) {}
            }
        });
    }

    /** 调起系统安装界面（首次需用户在系统里允许「安装未知应用」） */
    private void launchInstall(java.io.File apk) {
        try {
            if (Build.VERSION.SDK_INT >= 26
                    && !getPackageManager().canRequestPackageInstalls()) {
                toast("请先允许「安装未知应用」，再点一次升级");
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + getPackageName())));
                } catch (Throwable ignore) {}
                return;
            }
            Uri uri = androidx.core.content.FileProvider.getUriForFile(
                    this, getPackageName() + ".fileprovider", apk);
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(uri, "application/vnd.android.package-archive");
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable t) {
            toast("打开安装界面失败：" + t.getMessage());
        }
    }

    private void toast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }
}
