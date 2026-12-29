
package com.prime.killdetector;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.*;
import android.hardware.display.*;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.WindowManager;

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

    private DatabaseReference killFeedRef;
    private DatabaseReference statusRef;
    private DatabaseReference logsRef;

    private int screenWidth;
    private int screenHeight;
    private int screenDensity;

    private long lastOcrStartTime;
    private long lastUploadTime;
    private String lastEventKey = "";
    private String stopReason = "SERVICE_DESTROYED";

    private boolean projectionStopping = false;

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
            data.put("reason", stopReason);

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

        DatabaseReference root =
            FirebaseDatabase.getInstance(DB_URL)
                .getReference()
                .child("publicBroadcast")
                .child(uid);

        killFeedRef = root.child("killFeed");
        statusRef = root.child("detectorStatus");
        logsRef = root.child("detectorLogs");

        setStatus("SERVICE_CREATED");
        log("Firebase authenticated");
    }

    @Override
    public int onStartCommand(
        Intent intent, int flags, int startId) {

        if (intent == null ||
            FirebaseAuth.getInstance().getCurrentUser() == null) {

            stopReason = "MISSING_INTENT_OR_LOGIN";
            log("ERROR: Intent or login missing");
            stopSelf();

            return START_NOT_STICKY;
        }

        int resultCode =
            intent.getIntExtra("resultCode", 0);

        Intent data;

        if (Build.VERSION.SDK_INT >= 33) {
            data = intent.getParcelableExtra("data", Intent.class);
        } else {
            data = intent.getParcelableExtra("data");
        }

        if (data == null) {
            stopReason = "SCREEN_CAPTURE_DATA_MISSING";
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

            projection =
                manager.getMediaProjection(resultCode, data);

            if (projection == null) {
                stopReason = "PROJECTION_UNAVAILABLE";
                log("ERROR: Projection unavailable");
                stopSelf();

                return START_NOT_STICKY;
            }

            startCapture();

        } catch (Exception e) {
            stopReason = "CAPTURE_START_ERROR";

            log("CAPTURE ERROR: " + e.getMessage());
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

                    if (!projectionStopping) {
                        stopReason = "MEDIA_PROJECTION_STOPPED";

                        log("Screen capture session stopped");
                        setStatus("CAPTURE_STOPPED");

                        stopSelf();
                    }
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
        log("Screen capture started");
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
                padded,
                0,
                0,
                screenWidth,
                screenHeight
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
            int left =
                (int) (bitmap.getWidth() * 0.15);

            int top =
                (int) (bitmap.getHeight() * 0.60);

            int width =
                (int) (bitmap.getWidth() * 0.70);

            int height =
                (int) (bitmap.getHeight() * 0.22);

            width = Math.min(
                width,
                bitmap.getWidth() - left
            );

            height = Math.min(
                height,
                bitmap.getHeight() - top
            );

            crop = Bitmap.createBitmap(
                bitmap,
                left,
                top,
                width,
                height
            );

        } catch (Exception e) {

            bitmap.recycle();
            processing.set(false);

            log("OCR CROP ERROR: " + e.getMessage());

            return;
        }

        bitmap.recycle();

        InputImage input =
            InputImage.fromBitmap(crop, 0);

        recognizer.process(input)

            .addOnSuccessListener(result -> {

                for (Text.TextBlock block :
                    result.getTextBlocks()) {

                    for (Text.Line line :
                        block.getLines()) {

                        String text =
                            line.getText().trim();

                        if (!text.isEmpty()) {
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
            return;
        }

        Pattern pattern = Pattern.compile(
            "^(.{2,40}?)\\s+" +
            "(Headshot|Knocked\\s*Down|Eliminated)\\s+" +
            "(.{2,40}?)\\s*\\(([^()]{2,35})\\)\\s*$",
            Pattern.CASE_INSENSITIVE
        );

        Matcher matcher =
            pattern.matcher(line.trim());

        if (!matcher.matches()) {
            return;
        }

        String killer = cleanName(matcher.group(1));
        String killType = matcher.group(2).trim();
        String victim = cleanName(matcher.group(3));
        String weapon = matcher.group(4).trim();

        if (killer.isEmpty() ||
            victim.isEmpty() ||
            weapon.isEmpty()) {
            return;
        }

        if (isBlockedName(killer) ||
            isBlockedName(victim)) {

            log("REJECTED: App/system text");
            return;
        }

        String eventStatus;

        if (killType.equalsIgnoreCase("Knocked Down")) {
            eventStatus = "DOWNED";
        } else {
            eventStatus = "FINISHED";
        }

        String eventKey =
            killer + "|" + victim + "|" +
            killType + "|" + weapon;

        long now = System.currentTimeMillis();

        if (eventKey.equals(lastEventKey) &&
            now - lastUploadTime < DUPLICATE_INTERVAL_MS) {
            return;
        }

        lastEventKey = eventKey;
        lastUploadTime = now;

        Map<String, Object> event = new HashMap<>();

        event.put("killer", killer);
        event.put("victim", victim);
        event.put("weapon", weapon);
        event.put("killType", killType);
        event.put("status", eventStatus);
        event.put("createdAt", now);
        event.put("source", "PRIME_KILL_DETECTOR");

        log("VALID EVENT: " +
            killer + " -> " + victim +
            " | " + eventStatus);

        final String uploadedKiller = killer;
        final String uploadedVictim = victim;

        killFeedRef.push().setValue(event)

            .addOnSuccessListener(unused -> {

                log("UPLOAD SUCCESS: " +
                    uploadedKiller + " -> " +
                    uploadedVictim);

                setStatus("UPLOAD_SUCCESS");
            })

            .addOnFailureListener(error -> {

                log("UPLOAD FAILED: " + error.getMessage());

                setStatus("UPLOAD_FAILED");
            });
    }

    private boolean isBlockedName(String name) {

        String value = name.toUpperCase(Locale.ROOT)
            .replaceAll("[^A-Z0-9]", "");

        return value.equals("PRIME") ||
            value.equals("DETECTOR") ||
            value.equals("OCR") ||
            value.equals("KILL") ||
            value.equals("PRIMEKILLDETECTOR");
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

        log("SERVICE DESTROYED: " + stopReason);

        projectionStopping = true;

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
