package com.example.offlineai;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;

public class OfflineAIBridge {

    private final Context context;
    private final WebView webView;
    private final Activity activity;
    private File modelsDirectory;
    private HashMap<String, DownloadTask> activeDownloads = new HashMap<>();

    private static final String ACTION_PAUSE = "com.example.offlineai.PAUSE";
    private static final String ACTION_RESUME = "com.example.offlineai.RESUME";
    private static final String ACTION_CANCEL = "com.example.offlineai.CANCEL";
    private static final String EXTRA_MODEL_NAME = "modelName";
    private static final String CHANNEL_ID = "download_channel";
    private DownloadReceiver downloadReceiver;

    public OfflineAIBridge(Activity activity, Context context, WebView webView) {
        this.activity = activity;
        this.context = context;
        this.webView = webView;
        
        // Default models directory in external files (scoped storage)
        this.modelsDirectory = new File(context.getExternalFilesDir(null), "ai_models");
        if (!this.modelsDirectory.exists()) {
            this.modelsDirectory.mkdirs();
        }

        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
        }

        downloadReceiver = new DownloadReceiver();
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_PAUSE);
        filter.addAction(ACTION_RESUME);
        filter.addAction(ACTION_CANCEL);
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(downloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(downloadReceiver, filter);
        }
    }

    private class DownloadReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            String modelName = intent.getStringExtra(EXTRA_MODEL_NAME);
            if (modelName == null) return;

            if (ACTION_PAUSE.equals(action)) {
                pauseDownload(modelName);
            } else if (ACTION_RESUME.equals(action)) {
                resumeDownload(modelName);
            } else if (ACTION_CANCEL.equals(action)) {
                cancelDownload(modelName);
            }
        }
    }

    public void updateModelsDirectory(Uri treeUri) {
        String path = treeUri.getPath(); 
        String displayPath = "Custom Directory";
        
        // Convert SAF URI (like primary:Download/Models) to an absolute path for C++ AI engines
        if (path != null && path.contains("primary:")) {
            String relativePath = path.substring(path.indexOf("primary:") + 8);
            String absolutePath = Environment.getExternalStorageDirectory() + "/" + relativePath;
            this.modelsDirectory = new File(absolutePath);
            if (!this.modelsDirectory.exists()) {
                this.modelsDirectory.mkdirs();
            }
            displayPath = absolutePath;
        } else {
            displayPath = treeUri.toString();
        }
        
        final String finalPath = displayPath.replace("\\", "\\\\").replace("'", "\\'");
        webView.post(() -> {
            webView.evaluateJavascript("if(window.onStorageDirectorySelected) { window.onStorageDirectorySelected('" + finalPath + "'); }", null);
        });
    }

    @JavascriptInterface
    public void setStorageDirectory() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        activity.startActivityForResult(intent, 9999);
    }

    @JavascriptInterface
    public String getAvailableModels() {
        JSONArray modelsArray = new JSONArray();
        if (modelsDirectory != null && modelsDirectory.exists()) {
            File[] files = modelsDirectory.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.isFile() && (file.getName().endsWith(".bin") || file.getName().endsWith(".gguf"))) {
                        try {
                            JSONObject modelObj = new JSONObject();
                            modelObj.put("name", file.getName());
                            modelObj.put("path", file.getAbsolutePath());
                            modelObj.put("sizeBytes", file.length());
                            modelsArray.put(modelObj);
                        } catch (JSONException e) {
                            e.printStackTrace();
                        }
                    }
                }
            }
        }
        return modelsArray.toString();
    }

    @JavascriptInterface
    public void downloadModel(String customUrl, String modelName) {
        Toast.makeText(context, "Starting download: " + modelName, Toast.LENGTH_SHORT).show();
        DownloadTask task = new DownloadTask(modelName, customUrl);
        activeDownloads.put(modelName, task);
        task.start();
    }

    @JavascriptInterface
    public void cancelDownload(String modelName) {
        DownloadTask task = activeDownloads.get(modelName);
        if (task != null) {
            task.cancel();
        }
    }

    @JavascriptInterface
    public void pauseDownload(String modelName) {
        DownloadTask task = activeDownloads.get(modelName);
        if (task != null) {
            task.pause();
        }
    }

    @JavascriptInterface
    public void resumeDownload(String modelName) {
        DownloadTask task = activeDownloads.get(modelName);
        if (task != null) {
            task.resume();
        }
    }

    @JavascriptInterface
    public String processOfflineInference(String prompt, String modelFilename) {
        File modelFile = new File(modelsDirectory, modelFilename);
        if (!modelFile.exists()) {
            return "Error: Model file not found in local storage.";
        }
        
        try {
            return LocalInferenceEngine.generateText(modelFile.getAbsolutePath(), prompt);
        } catch (Exception e) {
            e.printStackTrace();
            return "Error during local inference: " + e.getMessage();
        }
    }

    @JavascriptInterface
    public boolean deleteModel(String modelFilename) {
        File modelFile = new File(modelsDirectory, modelFilename);
        if (modelFile.exists()) {
            return modelFile.delete();
        }
        return false;
    }

    @JavascriptInterface
    public String extractTextNatively(String localFileUri) {
        try {
            if (localFileUri.startsWith("data:application/pdf")) {
                return OfflineOcrEngine.extractTextFromBase64Pdf(context, localFileUri);
            } else if (localFileUri.startsWith("data:image/")) {
                return OfflineOcrEngine.extractTextFromBase64Image(context, localFileUri);
            } else {
                Uri uri = Uri.parse(localFileUri);
                String mimeType = context.getContentResolver().getType(uri);
                if (mimeType != null && mimeType.equals("application/pdf")) {
                    return OfflineOcrEngine.extractTextFromPdfUri(context, uri);
                } else {
                    return OfflineOcrEngine.extractTextFromImageUri(context, uri);
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
            return "Error extracting text offline: " + e.getMessage();
        }
    }

    private class DownloadTask {
        String modelName;
        String url;
        File targetFile;
        long downloadedBytes = 0;
        long totalBytes = 0;
        int notificationId;
        
        volatile int state = 0; // 0: IDLE, 1: DOWNLOADING, 2: PAUSED, 3: CANCELLED, 4: COMPLETED, 5: FAILED
        Thread thread;

        DownloadTask(String modelName, String url) {
            this.modelName = modelName;
            this.url = url;
            this.targetFile = new File(modelsDirectory, modelName);
            this.notificationId = modelName.hashCode();
        }

        void start() {
            if (targetFile.exists()) {
                targetFile.delete();
            }
            state = 1;
            thread = new Thread(this::downloadLoop);
            thread.start();
            updateNotification();
        }

        void pause() {
            if (state == 1) {
                state = 2;
                updateNotification();
            }
        }

        void resume() {
            if (state == 2 || state == 5) {
                state = 1;
                thread = new Thread(this::downloadLoop);
                thread.start();
                updateNotification();
            }
        }

        void cancel() {
            state = 3;
            if (thread != null && thread.isAlive()) {
                thread.interrupt();
            }
            if (targetFile.exists()) {
                targetFile.delete();
            }
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.cancel(notificationId);
            activeDownloads.remove(modelName);
            
            activity.runOnUiThread(() -> {
                webView.evaluateJavascript("if(window.onModelDownloadProgress) { window.onModelDownloadProgress('" + modelName + "', -2); }", null);
            });
        }

        private void downloadLoop() {
            try {
                URL downloadUrl = new URL(url);
                HttpURLConnection conn = (HttpURLConnection) downloadUrl.openConnection();
                if (targetFile.exists() && downloadedBytes == 0) {
                    downloadedBytes = targetFile.length();
                }
                if (downloadedBytes > 0) {
                    conn.setRequestProperty("Range", "bytes=" + downloadedBytes + "-");
                }
                conn.connect();
                
                int responseCode = conn.getResponseCode();
                if (responseCode >= 200 && responseCode < 300) {
                    if (totalBytes == 0) {
                        String contentLength = conn.getHeaderField("Content-Length");
                        if (contentLength != null) {
                            totalBytes = Long.parseLong(contentLength) + downloadedBytes;
                        }
                    }
                    
                    InputStream in = conn.getInputStream();
                    RandomAccessFile out = new RandomAccessFile(targetFile, "rw");
                    out.seek(downloadedBytes);
                    
                    byte[] buffer = new byte[8192];
                    int bytesRead;
                    long lastUpdate = System.currentTimeMillis();
                    
                    while ((bytesRead = in.read(buffer)) != -1) {
                        if (state != 1) {
                            break;
                        }
                        
                        out.write(buffer, 0, bytesRead);
                        downloadedBytes += bytesRead;
                        
                        long now = System.currentTimeMillis();
                        if (now - lastUpdate > 1000) {
                            lastUpdate = now;
                            updateProgress();
                            updateNotification();
                        }
                    }
                    
                    out.close();
                    in.close();
                    
                    if (state == 1) {
                        state = 4;
                        updateProgress();
                        updateNotification();
                        activeDownloads.remove(modelName);
                    }
                } else {
                    throw new Exception("HTTP " + responseCode);
                }
            } catch (Exception e) {
                if (state == 1) {
                    state = 5;
                    updateProgress();
                    updateNotification();
                }
            }
        }

        private void updateProgress() {
            int progress = 0;
            if (totalBytes > 0) {
                progress = (int) ((downloadedBytes * 100L) / totalBytes);
            }
            if (state == 4) progress = 100;
            else if (state == 5) progress = -1;
            
            final int finalProgress = progress;
            activity.runOnUiThread(() -> {
                webView.evaluateJavascript("if(window.onModelDownloadProgress) { window.onModelDownloadProgress('" + modelName + "', " + finalProgress + "); }", null);
            });
        }

        private void updateNotification() {
            if (state == 3) return; // Cancelled

            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder = new Notification.Builder(context, CHANNEL_ID);
            } else {
                builder = new Notification.Builder(context);
            }

            builder.setContentTitle(modelName)
                   .setSmallIcon(android.R.drawable.stat_sys_download)
                   .setOnlyAlertOnce(true);

            int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
            }

            Intent cancelIntent = new Intent(ACTION_CANCEL);
            cancelIntent.putExtra(EXTRA_MODEL_NAME, modelName);
            cancelIntent.setPackage(context.getPackageName());
            PendingIntent cancelPendingIntent = PendingIntent.getBroadcast(context, notificationId, cancelIntent, pendingFlags);
            
            Notification.Action cancelAction;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cancelAction = new Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPendingIntent).build();
            } else {
                cancelAction = new Notification.Action.Builder(
                    0, "Cancel", cancelPendingIntent).build(); // Removed icon res for old versions or use 0
            }

            if (state == 1) { // DOWNLOADING
                builder.setContentText("Downloading...");
                if (totalBytes > 0) {
                    builder.setProgress(100, (int) ((downloadedBytes * 100L) / totalBytes), false);
                } else {
                    builder.setProgress(0, 0, true);
                }

                Intent pauseIntent = new Intent(ACTION_PAUSE);
                pauseIntent.putExtra(EXTRA_MODEL_NAME, modelName);
                pauseIntent.setPackage(context.getPackageName());
                PendingIntent pausePendingIntent = PendingIntent.getBroadcast(context, notificationId + 1, pauseIntent, pendingFlags);
                
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "Pause", pausePendingIntent).build());
                } else {
                    builder.addAction(new Notification.Action.Builder(
                        0, "Pause", pausePendingIntent).build());
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    builder.addAction(cancelAction);
                }
                builder.setOngoing(true);
            } else if (state == 2) { // PAUSED
                builder.setContentText("Paused");
                if (totalBytes > 0) {
                    builder.setProgress(100, (int) ((downloadedBytes * 100L) / totalBytes), false);
                }
                
                Intent resumeIntent = new Intent(ACTION_RESUME);
                resumeIntent.putExtra(EXTRA_MODEL_NAME, modelName);
                resumeIntent.setPackage(context.getPackageName());
                PendingIntent resumePendingIntent = PendingIntent.getBroadcast(context, notificationId + 2, resumeIntent, pendingFlags);
                
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_play, "Resume", resumePendingIntent).build());
                    builder.addAction(cancelAction);
                }
                builder.setOngoing(true);
            } else if (state == 4) { // COMPLETED
                builder.setContentText("Download Complete")
                       .setSmallIcon(android.R.drawable.stat_sys_download_done)
                       .setProgress(0, 0, false)
                       .setOngoing(false);
            } else if (state == 5) { // FAILED
                builder.setContentText("Download Failed")
                       .setProgress(0, 0, false)
                       .setOngoing(false);
                
                Intent retryIntent = new Intent(ACTION_RESUME);
                retryIntent.putExtra(EXTRA_MODEL_NAME, modelName);
                retryIntent.setPackage(context.getPackageName());
                PendingIntent retryPendingIntent = PendingIntent.getBroadcast(context, notificationId + 3, retryIntent, pendingFlags);
                
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    builder.addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_revert, "Retry", retryPendingIntent).build());
                    builder.addAction(cancelAction);
                }
            }

            nm.notify(notificationId, builder.build());
        }
    }
}
