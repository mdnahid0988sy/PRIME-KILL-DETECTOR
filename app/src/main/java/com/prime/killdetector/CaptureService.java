
package com.prime.killdetector;

import android.app.Service;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;
import android.content.pm.ServiceInfo;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

public class CaptureService extends Service {

    private static final String TAG = "PRIME_CAPTURE";
    private static final String CHANNEL_ID = "prime_capture";
    private static final long OCR_INTERVAL_MS = 250L;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private TextRecognizer recognizer;

    private int screenWidth;
    private int screenHeight;
    private int screenDensity;

    private long lastOcrStartTime = 0L;
    private final AtomicBoolean processing = new AtomicBoolean(false);

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();

        recognizer = TextRecognition.getClient(
                TextRecognizerOptions.DEFAULT_OPTIONS
        );
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {

        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        int resultCode = intent.getIntExtra("resultCode", 0);

        Intent data;
        if (Build.VERSION.SDK_INT >= 33) {
            data = intent.getParcelableExtra("data", Intent.class);
        } else {
            data = intent.getParcelableExtra("data");
        }

        if (data == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification notification = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("PRIME KILL DETECTOR")
                .setContentText("Kill Feed scanning is running")
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                    101,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            );
        } else {
            startForeground(101, notification);
        }

        try {
            MediaProjectionManager manager =
                    (MediaProjectionManager)
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE);

            projection = manager.getMediaProjection(resultCode, data);

            if (projection == null) {
                stopSelf();
                return START_NOT_STICKY;
            }

            startCapture();

        } catch (Exception e) {
            Log.e(TAG, "Capture start failed", e);
            stopSelf();
        }

        return START_NOT_STICKY;
    }

    private void startCapture() {

        WindowManager windowManager =
                (WindowManager) getSystemService(WINDOW_SERVICE);

        DisplayMetrics metrics = new DisplayMetrics();
        windowManager.getDefaultDisplay().getRealMetrics(metrics);

        screenWidth = metrics.widthPixels;
        screenHeight = metrics.heightPixels;
        screenDensity = metrics.densityDpi;

        imageReader = ImageReader.newInstance(
                screenWidth,
                screenHeight,
                PixelFormat.RGBA_8888,
                2
        );

        projection.registerCallback(
                new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        Log.d(TAG, "Screen capture stopped");
                        stopSelf();
                    }
                },
                null
        );

        imageReader.setOnImageAvailableListener(
                this::processScreen,
                null
        );

        virtualDisplay = projection.createVirtualDisplay(
                "PRIME_SCREEN_CAPTURE",
                screenWidth,
                screenHeight,
                screenDensity,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(),
                null,
                null
        );

        Log.d(TAG, "Screen capture started");
    }

    private void processScreen(ImageReader reader) {

        long now = SystemClock.elapsedRealtime();

        if (now - lastOcrStartTime < OCR_INTERVAL_MS) {
            Image skipped = reader.acquireLatestImage();
            if (skipped != null) skipped.close();
            return;
        }

        if (!processing.compareAndSet(false, true)) {
            Image skipped = reader.acquireLatestImage();
            if (skipped != null) skipped.close();
            return;
        }

        Image image = null;

        try {
            image = reader.acquireLatestImage();

            if (image == null) {
                processing.set(false);
                return;
            }

            lastOcrStartTime = SystemClock.elapsedRealtime();

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();

            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int paddedWidth = rowStride / pixelStride;

            Bitmap paddedBitmap = Bitmap.createBitmap(
                    paddedWidth,
                    screenHeight,
                    Bitmap.Config.ARGB_8888
            );

            paddedBitmap.copyPixelsFromBuffer(buffer);

            Bitmap bitmap = Bitmap.createBitmap(
                    paddedBitmap,
                    0,
                    0,
                    screenWidth,
                    screenHeight
            );

            paddedBitmap.recycle();

            image.close();
            image = null;

            recognizeKillFeed(bitmap);

        } catch (Exception e) {
            Log.e(TAG, "Screen processing error", e);

            if (image != null) {
                image.close();
            }

            processing.set(false);
        }
    }

    private void recognizeKillFeed(Bitmap bitmap) {

        Bitmap crop = null;

        try {
            // নিচের মাঝামাঝি Kill Feed অঞ্চল
            int left = (int) (bitmap.getWidth() * 0.15);
            int top = (int) (bitmap.getHeight() * 0.60);
            int width = (int) (bitmap.getWidth() * 0.70);
            int height = (int) (bitmap.getHeight() * 0.22);

            width = Math.min(width, bitmap.getWidth() - left);
            height = Math.min(height, bitmap.getHeight() - top);

            crop = Bitmap.createBitmap(
                    bitmap,
                    left,
                    top,
                    width,
                    height
            );

        } catch (Exception e) {
            Log.e(TAG, "Kill Feed crop failed", e);
            bitmap.recycle();
            processing.set(false);
            return;
        }

        bitmap.recycle();

        InputImage inputImage = InputImage.fromBitmap(crop, 0);
        final Bitmap cropToRecycle = crop;

        recognizer.process(inputImage)
                .addOnSuccessListener(result -> {

                    StringBuilder detectedText = new StringBuilder();

                    for (Text.TextBlock block : result.getTextBlocks()) {
                        detectedText.append(block.getText())
                                .append("\n");
                    }

                    if (detectedText.length() > 0) {
                        Log.d(
                                TAG,
                                "KILL FEED TEXT:\n" + detectedText
                        );
                    }

                })
                .addOnFailureListener(e ->
                        Log.e(TAG, "Kill Feed OCR failed", e)
                )
                .addOnCompleteListener(task -> {
                    cropToRecycle.recycle();
                    processing.set(false);
                });
    }

    private void createNotificationChannel() {

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "PRIME Screen Capture",
                    NotificationManager.IMPORTANCE_LOW
            );

            NotificationManager manager =
                    getSystemService(NotificationManager.class);

            manager.createNotificationChannel(channel);
        }
    }

    @Override
    public void onDestroy() {

        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }

        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }

        if (projection != null) {
            projection.stop();
            projection = null;
        }

        if (recognizer != null) {
            recognizer.close();
        }

        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
