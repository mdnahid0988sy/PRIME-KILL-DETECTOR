
package com.prime.killdetector;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.ValueEventListener;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DataSnapshot;

public class MainActivity extends Activity {

    private static final int CAPTURE_REQUEST = 1001;

    private static final String DB_URL =
        "https://vexoic-d3960-default-rtdb.asia-southeast1.firebasedatabase.app/";

    private MediaProjectionManager projectionManager;
    private FirebaseAuth auth;
    private DatabaseReference connectedRef;
    private ValueEventListener connectionListener;

    private EditText emailInput, passwordInput;
    private TextView status, logView;
    private Button loginButton, captureButton;

    private void addLog(String message) {
        String old = logView.getText().toString();
        logView.setText(old + "\n" + message);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        projectionManager = (MediaProjectionManager)
            getSystemService(MEDIA_PROJECTION_SERVICE);

        auth = FirebaseAuth.getInstance();

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(25, 30, 25, 25);
        layout.setBackgroundColor(0xFF101010);

        TextView title = new TextView(this);
        title.setText("PRIME KILL DETECTOR");
        title.setTextSize(24);
        title.setTextColor(0xFFFFFFFF);
        title.setGravity(Gravity.CENTER);

        status = new TextView(this);
        status.setTextColor(0xFF00DD88);
        status.setTextSize(16);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, 20, 0, 20);

        emailInput = new EditText(this);
        emailInput.setSingleLine(true);
        emailInput.setHint("VEXOIC Account Email");
        emailInput.setTextColor(0xFFFFFFFF);
        emailInput.setHintTextColor(0xFFAAAAAA);

        passwordInput = new EditText(this);
        passwordInput.setSingleLine(true);
        passwordInput.setHint("Password");
        passwordInput.setInputType(129);
        passwordInput.setTextColor(0xFFFFFFFF);
        passwordInput.setHintTextColor(0xFFAAAAAA);

        loginButton = new Button(this);
        loginButton.setText("LOGIN");

        captureButton = new Button(this);
        captureButton.setText("START SCREEN CAPTURE");

        TextView logTitle = new TextView(this);
        logTitle.setText("LIVE ACTIVITY LOG");
        logTitle.setTextColor(0xFFFFFFFF);
        logTitle.setTextSize(18);
        logTitle.setPadding(0, 20, 0, 10);

        logView = new TextView(this);
        logView.setTextColor(0xFF00DD88);
        logView.setTextSize(14);
        logView.setText("App started.");

        ScrollView scroll = new ScrollView(this);
        scroll.addView(logView);

        layout.addView(title);
        layout.addView(status);
        layout.addView(emailInput);
        layout.addView(passwordInput);
        layout.addView(loginButton);
        layout.addView(captureButton);
        layout.addView(logTitle);
        layout.addView(scroll);

        setContentView(layout);

        loginButton.setOnClickListener(v -> login());

        captureButton.setOnClickListener(v -> {
            if (auth.getCurrentUser() == null) {
                addLog("ERROR: Login required.");
                return;
            }

            addLog("Requesting screen capture permission...");

            startActivityForResult(
                projectionManager.createScreenCaptureIntent(),
                CAPTURE_REQUEST
            );
        });

        updateLoginUI();
    }

    private void login() {
        String email = emailInput.getText().toString().trim();
        String password = passwordInput.getText().toString();

        if (email.isEmpty() || password.isEmpty()) {
            Toast.makeText(this, "Enter email and password",
                Toast.LENGTH_SHORT).show();
            return;
        }

        loginButton.setEnabled(false);
        status.setText("Connecting to Firebase...");

        auth.signInWithEmailAndPassword(email, password)
            .addOnCompleteListener(this, task -> {
                loginButton.setEnabled(true);

                if (task.isSuccessful()) {
                    passwordInput.setText("");
                    addLog("Firebase Authentication: SUCCESS");
                    updateLoginUI();
                } else {
                    String error = task.getException() != null
                        ? task.getException().getMessage()
                        : "Login failed";

                    status.setText("LOGIN FAILED");
                    addLog("LOGIN ERROR: " + error);
                }
            });
    }

    private void updateLoginUI() {
        boolean loggedIn = auth.getCurrentUser() != null;

        emailInput.setVisibility(loggedIn ? View.GONE : View.VISIBLE);
        passwordInput.setVisibility(loggedIn ? View.GONE : View.VISIBLE);
        loginButton.setVisibility(loggedIn ? View.GONE : View.VISIBLE);

        captureButton.setEnabled(loggedIn);

        if (loggedIn) {
            status.setText("AUTHENTICATION: LOGGED IN");
            addLog("Account authenticated.");
            watchFirebaseConnection();
        } else {
            status.setText("LOGIN REQUIRED");
        }
    }

    private void watchFirebaseConnection() {
        if (connectionListener != null) return;

        FirebaseDatabase database =
            FirebaseDatabase.getInstance(DB_URL);

        connectedRef = database.getReference(".info/connected");

        connectionListener = new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snapshot) {
                Boolean connected = snapshot.getValue(Boolean.class);

                if (Boolean.TRUE.equals(connected)) {
                    status.setText("FIREBASE: CONNECTED");
                    addLog("Realtime Database: CONNECTED");
                } else {
                    status.setText("FIREBASE: DISCONNECTED");
                    addLog("Realtime Database: DISCONNECTED");
                }
            }

            @Override
            public void onCancelled(DatabaseError error) {
                status.setText("CONNECTION CHECK FAILED");
                addLog("Connection error: " + error.getMessage());
            }
        };

        connectedRef.addValueEventListener(connectionListener);
    }

    @Override
    protected void onActivityResult(
        int requestCode, int resultCode, Intent data) {

        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == CAPTURE_REQUEST) {
            if (resultCode == RESULT_OK && data != null) {

                Intent service = new Intent(this, CaptureService.class);
                service.putExtra("resultCode", resultCode);
                service.putExtra("data", data);

                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(service);
                    } else {
                        startService(service);
                    }

                    addLog("Capture service start requested.");
                    Toast.makeText(this, "Capture permission granted",
                        Toast.LENGTH_LONG).show();

                } catch (Exception e) {
                    addLog("Service start error: " + e.getMessage());
                }

            } else {
                addLog("Screen capture permission denied.");
            }
        }
    }

    @Override
    protected void onDestroy() {
        if (connectedRef != null && connectionListener != null) {
            connectedRef.removeEventListener(connectionListener);
        }
        super.onDestroy();
    }
}
