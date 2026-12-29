
package com.prime.killdetector;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private static final int CAPTURE_REQUEST = 1001;
    private MediaProjectionManager projectionManager;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        projectionManager = (MediaProjectionManager)
                getSystemService(MEDIA_PROJECTION_SERVICE);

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

        TextView status = new TextView(this);
        status.setText("\nREADY TO CAPTURE GAME SCREEN");
        status.setTextColor(0xFF00DD88);
        status.setGravity(Gravity.CENTER);

        Button start = new Button(this);
        start.setText("START SCREEN CAPTURE");

        start.setOnClickListener(v -> {
            startActivityForResult(
                    projectionManager.createScreenCaptureIntent(),
                    CAPTURE_REQUEST
            );
        });

        layout.addView(title);
        layout.addView(status);
        layout.addView(start);

        setContentView(layout);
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
                startForegroundService(service);
                Toast.makeText(this, "Capture permission granted",
                        Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "Capture permission denied",
                        Toast.LENGTH_SHORT).show();
            }
        }
    }
}
