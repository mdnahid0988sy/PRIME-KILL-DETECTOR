
package com.prime.killdetector;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.*;
import android.hardware.display.*;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import android.util.*;
import android.view.*;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.*;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.*;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;

public class CaptureService extends Service {

    private static final String TAG = "PRIME_CAPTURE";
    private static final String CHANNEL_ID = "prime_capture";

    private static final String DB_URL =
        "https://vexoic-d3960-default-rtdb.asia-southeast1.firebasedatabase.app/";

    private static final long OCR_INTERVAL_MS = 500;
    private static final long DUPLICATE_INTERVAL_MS = 3000;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private TextRecognizer recognizer;

    private DatabaseReference rootRef;
    private DatabaseReference killFeedRef;
    private DatabaseReference statusRef;
    private DatabaseReference logsRef;

    private int screenWidth;
    private int screenHeight;
    private int screenDensity;

    private long lastOcrStartTime;
    private long lastUploadTime;
    private String lastEventKey = "";

    private final AtomicBoolean processing =
        new AtomicBoolean(false);

    private void log(String message) {
        Log.d(TAG, message);

        if (logsRef != null) {
            Map<String, Object> entry = new HashMap<>();
            entry.put("message", message);
            entry.put("createdAt", System.currentTimeMillis());

            logsRef.push().setValue(entry);
        }
    }

    private void setStatus(String value) {
        Log.d(TAG, "STATUS: " + value);

        if (statusRef != null) {
            Map<String, Object> data = new HashMap<>();
            data.put("status", value);
            data.put("updatedAt", System.currentTimeMillis());

            statusRef.updateChildren(data);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();

        createNotificationChannel();

        recognizer = TextRecognition.getClient(
            TextRecognizerOptions.DEFAULT_OPTIONS
        );

        FirebaseAuth auth = FirebaseAuth.getInstance();

        if (auth.getCurrentUser() == null) {
            Log.e(TAG, "Firebase login required");
            stopSelf();
            return;
        }

        String uid = auth.getCurrentUser().getUid();

        rootRef = FirebaseDatabase.getInstance(DB_URL)
            .getReference()
            .child("publicBroadcast")
            .child(uid);

        killFeedRef = rootRef.child("killFeed");
        statusRef = rootRef.child("detectorStatus");
        logsRef = rootRef.child("detectorLogs");

        setStatus("SERVICE_CREATED");
        log("Firebase account authenticated");
    }

    @Override
    public int onStartCommand(
        Intent intent, int flags, int startId) {

        if (intent == null ||
            FirebaseAuth.getInstance().getCurrentUser() == null) {
            log("ERROR: Intent or Firebase login missing");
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
            log("ERROR: Screen capture data missing");
            stopSelf();
            return START_NOT_STICKY;
        }

        Notification notification =
            new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("PRIME KILL DETECTOR")
                .setContentText("Kill Feed detection running")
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
                getSystemService(MEDIA_PROJECTION_SERVICE);

            projection = manager.getMediaProjection(resultCode, data);

            if (projection == null) {
                log("ERROR: MediaProjection unavailable");
                stopSelf();
                return START_NOT_STICKY;
            }

            startCapture();

        } catch (Exception e) {
            log("CAPTURE START ERROR: " + e.getMessage());
            setStatus("CAPTURE_ERROR");
            stopSelf();
        }

        return START_NOT_STICKY;
    }

    private void startCapture() {

        WindowManager wm =
            (WindowManager) getSystemService(WINDOW_SERVICE);

        DisplayMetrics metrics = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(metrics);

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
                    log("Screen capture stopped");
                    setStatus("CAPTURE_STOPPED");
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

        setStatus("CAPTURE_RUNNING");
        log("Screen capture started successfully");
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

            lastOcrStartTime = now;

            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();

            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int paddedWidth = rowStride / pixelStride;

            Bitmap padded = Bitmap.createBitmap(
                paddedWidth,
                screenHeight,
                Bitmap.Config.ARGB_8888
            );

            padded.copyPixelsFromBuffer(buffer);

            Bitmap bitmap = Bitmap.createBitmap(
                padded, 0, 0, screenWidth, screenHeight
            );

            padded.recycle();
            image.close();
            image = null;

            recognizeKillFeed(bitmap);

        } catch (Exception e) {
            log("SCREEN PROCESS ERROR: " + e.getMessage());

            if (image != null) image.close();

            processing.set(false);
        }
    }

    private void recognizeKillFeed(Bitmap bitmap) {

        Bitmap crop;

        try {
            int left = (int) (bitmap.getWidth() * 0.15);
            int top = (int) (bitmap.getHeight() * 0.60);
            int width = (int) (bitmap.getWidth() * 0.70);
            int height = (int) (bitmap.getHeight() * 0.22);

            width = Math.min(width, bitmap.getWidth() - left);
            height = Math.min(height, bitmap.getHeight() - top);

            crop = Bitmap.createBitmap(
                bitmap, left, top, width, height
            );

        } catch (Exception e) {
            bitmap.recycle();
            processing.set(false);
            log("OCR CROP ERROR: " + e.getMessage());
            return;
        }

        bitmap.recycle();

        InputImage input = InputImage.fromBitmap(crop, 0);

        recognizer.process(input)
            .addOnSuccessListener(result -> {

                for (Text.TextBlock block : result.getTextBlocks()) {
                    for (Text.Line line : block.getLines()) {

                        String text = line.getText().trim();

                        if (!text.isEmpty()) {
                            log("OCR DETECTED: " + text);
                            parseAndUpload(text);
                        }
                    }
                }
            })
            .addOnFailureListener(error -> {
                log("OCR FAILED: " + error.getMessage());
            })
            .addOnCompleteListener(task -> {
                crop.recycle();
                processing.set(false);
            });
    }

    private void parseAndUpload(String line) {

        if (killFeedRef == null ||
            FirebaseAuth.getInstance().getCurrentUser() == null) {
            log("UPLOAD SKIPPED: Firebase unavailable");
            return;
        }

        Pattern typePattern = Pattern.compile(
            "(?i)\\b(headshot|knocked\\s*down|eliminated|kill)\\b"
        );

        Matcher typeMatcher = typePattern.matcher(line);

        if (!typeMatcher.find()) return;

        String killer =
            line.substring(0, typeMatcher.start()).trim();

        String victim =
            line.substring(typeMatcher.end()).trim();

        String weapon = "";

        Matcher weaponMatcher =
            Pattern.compile("\\(([^)]*)\\)").matcher(victim);

        if (weaponMatcher.find()) {
            weapon = weaponMatcher.group(1).trim();
            victim = victim.substring(0, weaponMatcher.start()).trim();
        }

        killer = cleanName(killer);
        victim = cleanName(victim);

        if (killer.isEmpty() || victim.isEmpty()) {
            log("PARSE FAILED: Incomplete names");
            return;
        }

        if (killer.length() > 40 || victim.length() > 40) {
            log("PARSE FAILED: Name too long");
            return;
        }

        String killType = typeMatcher.group(1);

        String eventKey =
            killer + "|" + victim + "|" + killType + "|" + weapon;

        long now = System.currentTimeMillis();

        if (eventKey.equals(lastEventKey) &&
            now - lastUploadTime < DUPLICATE_INTERVAL_MS) {
            return;
        }

        lastEventKey = eventKey;
        lastUploadTime = now;

        log("KILL DETECTED: " + killer + " -> " + victim);

        Map<String, Object> event = new HashMap<>();

        event.put("killer", killer);
        event.put("victim", victim);
        event.put("weapon", weapon);
        event.put("killType", killType);
        event.put("createdAt", now);
        event.put("source", "PRIME_KILL_DETECTOR");

        final String finalKiller = killer;
        final String finalVictim = victim;

        killFeedRef.push().setValue(event)
            .addOnSuccessListener(unused -> {
                log("UPLOAD SUCCESS: " +
                    finalKiller + " -> " + finalVictim);
                setStatus("UPLOAD_SUCCESS");
            })
            .addOnFailureListener(error -> {
                log("UPLOAD FAILED: " + error.getMessage());
                setStatus("UPLOAD_FAILED");
            });
    }

    private String cleanName(String name) {
        return name
            .replaceAll("[\\[\\]{}]", "")
            .replaceAll("\\s+", " ")
            .trim();
    }

    private void createNotificationChannel() {

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            NotificationChannel channel =
                new NotificationChannel(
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

        setStatus("SERVICE_STOPPED");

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
