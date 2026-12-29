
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
import android.widget.TextView;
import android.widget.Toast;

import com.google.firebase.auth.FirebaseAuth;

public class MainActivity extends Activity {

    private static final int CAPTURE_REQUEST = 1001;

    private MediaProjectionManager projectionManager;
    private FirebaseAuth auth;

    private EditText emailInput;
    private EditText passwordInput;
    private TextView status;
    private Button loginButton;
    private Button captureButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        projectionManager = (MediaProjectionManager)
                getSystemService(MEDIA_PROJECTION_SERVICE);

        auth = FirebaseAuth.getInstance();

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setGravity(Gravity.CENTER);
        layout.setPadding(30, 30, 30, 30);
        layout.setBackgroundColor(0xFF101010);

        TextView title = new TextView(this);
        title.setText("PRIME KILL DETECTOR");
        title.setTextSize(25);
        title.setTextColor(0xFFFFFFFF);
        title.setGravity(Gravity.CENTER);

        status = new TextView(this);
        status.setTextColor(0xFF00DD88);
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, 25, 0, 25);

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

        layout.addView(title);
        layout.addView(status);
        layout.addView(emailInput);
        layout.addView(passwordInput);
        layout.addView(loginButton);
        layout.addView(captureButton);

        setContentView(layout);

        loginButton.setOnClickListener(v -> login());

        captureButton.setOnClickListener(v -> {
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
                        updateLoginUI();
                        Toast.makeText(this, "Login successful",
                                Toast.LENGTH_LONG).show();
                    } else {
                        status.setText("LOGIN FAILED");
                        Toast.makeText(this,
                                task.getException() != null
                                ? task.getException().getMessage()
                                : "Login failed",
                                Toast.LENGTH_LONG).show();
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
            status.setText("FIREBASE CONNECTED\nREADY TO CAPTURE");
        } else {
            status.setText("LOGIN REQUIRED");
        }
    }

    @Override
    protected void onActivityResult(int requestCode,
                                    int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == CAPTURE_REQUEST) {
            if (resultCode == RESULT_OK && data != null) {
                Intent service = new Intent(this, CaptureService.class);
                service.putExtra("resultCode", resultCode);
                service.putExtra("data", data);

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(service);
                } else {
                    startService(service);
                }

                Toast.makeText(this, "Capture permission granted",
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "Capture permission denied",
                        Toast.LENGTH_SHORT).show();
            }
        }
    }
}
