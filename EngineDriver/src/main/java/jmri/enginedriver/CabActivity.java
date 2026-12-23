/*
This program is free software; you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation; either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program; if not, write to the Free Software
Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
*/

package jmri.enginedriver;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.SystemClock;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.exifinterface.media.ExifInterface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import jmri.enginedriver.type.Consist;
import jmri.enginedriver.type.activity_id_type;
import jmri.enginedriver.type.alert_bundle_tag_type;
import jmri.enginedriver.type.direction_type;
import jmri.enginedriver.type.message_type;
import jmri.enginedriver.util.CabPanelView;
import jmri.enginedriver.util.CabPhysics;
import jmri.enginedriver.util.LocaleHelper;

/**
 * Drive a loco from a photo of a locomotive desk. Opened from a throttle screen it drives
 * that throttle's loco; opened from the settings (no extras) it only simulates.
 */
public class CabActivity extends AppCompatActivity implements CabPanelView.Listener {
    static final String activityName = "CabActivity";

    public static final String EXTRA_THROTTLE = "cabThrottle";
    public static final String EXTRA_SPEED = "cabSpeed";
    public static final String EXTRA_DIRECTION = "cabDirection";
    public static final String EXTRA_IMPORT_PHOTO = "cabImportPhoto";
    public static final String EXTRA_EDIT_ZONES = "cabEditZones";

    private static final String PHOTO_FILE = "cab_photo.jpg";
    private static final String PREF_ZONES = "prefCabZones";
    private static final int PHOTO_MAX_PIXELS = 2048;
    private static final long TICK_MS = 50;
    private static final long SEND_INTERVAL_MS = 200;
    private static final long ECHO_WINDOW_MS = 1500;

    private threaded_application mainapp;
    private SharedPreferences prefs;
    private final CabPhysics physics = new CabPhysics();
    private final Handler tickHandler = new Handler(Looper.getMainLooper());

    private CabPanelView panel;
    private TextView status;
    private int throttle = -1; // -1: simulation, nothing is sent
    private int sentSpeed = 0;
    private long sentTime = 0;
    private long tickTime = 0;
    private boolean photoWanted = false; // open the gallery as soon as the screen is up

    private final ActivityResultLauncher<String> photoPicker = registerForActivityResult(
            new ActivityResultContracts.GetContent(), uri -> {
                if (uri != null) importPhoto(uri);
            });

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.elapsedRealtime();
            physics.step(Math.min(now - tickTime, 200) / 1000.0);
            tickTime = now;
            sendSpeed(false);
            showState();
            tickHandler.postDelayed(this, TICK_MS);
        }
    };

    private class BundleMessageHandler extends Handler {
        BundleMessageHandler(Looper looper) {
            super(looper);
        }

        @Override
        public void handleMessage(Message msg) {
            Bundle bundle = msg.getData();
            boolean ours = throttle >= 0 && bundle.getInt(alert_bundle_tag_type.THROTTLE, -1) == throttle;

            switch (msg.what) {
                case message_type.RECEIVED_THROTTLE_SET_SPEED: {
                    // ignore the echo of our own commands; anything else is another controller
                    int speed = Math.max(0, bundle.getInt(alert_bundle_tag_type.SPEED));
                    if (ours && SystemClock.elapsedRealtime() - sentTime > ECHO_WINDOW_MS
                            && Math.abs(speed - sentSpeed) > 1) {
                        physics.reset(speed, physics.getDirection());
                        sentSpeed = speed;
                    }
                    break;
                }
                case message_type.ESTOP:
                case message_type.ESTOP_ONE_THROTTLE:
                    if (ours) {
                        physics.emergencyStop();
                        sentSpeed = 0;
                    }
                    break;

                case message_type.WIT_CON_RETRY: {
                    Intent in = new Intent().setClass(CabActivity.this, ReconnectActivity.class);
                    in.putExtra("status", bundle.getString(alert_bundle_tag_type.MESSAGE));
                    startActivity(in);
                    break;
                }
                case message_type.DISCONNECT:
                case message_type.LOW_MEMORY:
                case message_type.TERMINATE_ALL_ACTIVITIES_BAR_CONNECTION:
                case message_type.RESTART_APP:
                case message_type.RELAUNCH_APP:
                case message_type.SHUTDOWN:
                    throttle = -1;
                    finish();
                    break;
            }
        }
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mainapp = (threaded_application) getApplication();
        if (mainapp.isForcingFinish()) return;

        mainapp.applyTheme(this);
        prefs = getSharedPreferences("jmri.enginedriver_preferences", 0);
        setContentView(R.layout.cab_page);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        if (mainapp.activityBundleMessageHandlers[activity_id_type.CAB] == null)
            mainapp.activityBundleMessageHandlers[activity_id_type.CAB] = new BundleMessageHandler(Looper.getMainLooper());

        Bundle state = (savedInstanceState != null) ? savedInstanceState : getIntent().getExtras();
        int speed = 0;
        int direction = direction_type.NEUTRAL;
        if (state != null) {
            throttle = state.getInt(EXTRA_THROTTLE, -1);
            speed = state.getInt(EXTRA_SPEED, 0);
            direction = state.getInt(EXTRA_DIRECTION, direction_type.NEUTRAL);
        }
        physics.reset(speed, direction);
        sentSpeed = speed;

        status = findViewById(R.id.cab_status);
        panel = findViewById(R.id.cab_panel);
        panel.setListener(this);
        panel.setZones(prefs.getString(PREF_ZONES, null));
        panel.setZoneTexts(CabPanelView.BRAKE, getString(R.string.cabBrake),
                getString(R.string.cabBrakeMore), getString(R.string.cabNeutralShort), getString(R.string.cabBrakeLess));
        panel.setZoneTexts(CabPanelView.REVERSER, getString(R.string.cabReverser),
                getString(R.string.cabForward), getString(R.string.cabNeutralShort), getString(R.string.cabReverse));
        panel.setZoneTexts(CabPanelView.TRACTION, getString(R.string.cabTraction),
                getString(R.string.cabTractionMore), getString(R.string.cabNeutralShort), getString(R.string.cabTractionLess));
        showPhoto();

        findViewById(R.id.cab_button_close).setOnClickListener(v -> finish());
        findViewById(R.id.cab_button_photo).setOnClickListener(v -> pickPhoto());
        findViewById(R.id.cab_button_zones).setOnClickListener(v -> editZone(CabPanelView.BRAKE));
        findViewById(R.id.cab_edit_brake).setOnClickListener(v -> editZone(CabPanelView.BRAKE));
        findViewById(R.id.cab_edit_reverser).setOnClickListener(v -> editZone(CabPanelView.REVERSER));
        findViewById(R.id.cab_edit_traction).setOnClickListener(v -> editZone(CabPanelView.TRACTION));
        findViewById(R.id.cab_edit_done).setOnClickListener(v -> editZone(-1));
        findViewById(R.id.cab_button_stop).setOnClickListener(v -> emergencyStop());

        // shortcuts from the settings, not to be repeated if the screen is recreated
        if (savedInstanceState == null) {
            photoWanted = getIntent().getBooleanExtra(EXTRA_IMPORT_PHOTO, false);
            if (getIntent().getBooleanExtra(EXTRA_EDIT_ZONES, false)) editZone(CabPanelView.BRAKE);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (mainapp.isForcingFinish()) {
            finish();
            return;
        }
        threaded_application.activityResumed(activityName);
        threaded_application.inBackgroundForImageOrPermission = false;
        mainapp.removeNotification();
        //noinspection AssignmentToStaticFieldFromInstanceMethod
        threaded_application.currentActivity = activity_id_type.CAB;

        if (throttle >= 0 && getActiveConsist() == null) throttle = -1; // loco was released

        physics.setInertia(
                threaded_application.getIntPrefValue(prefs, "prefCabAccelerationInertia",
                        getString(R.string.prefCabAccelerationInertiaDefaultValue)),
                threaded_application.getIntPrefValue(prefs, "prefCabBrakingInertia",
                        getString(R.string.prefCabBrakingInertiaDefaultValue)));
        int maxPercent = threaded_application.getIntPrefValue(prefs, "prefMaximumThrottle",
                getString(R.string.prefMaximumThrottleDefaultValue));
        physics.setMaxSpeed(Math.max(126 * maxPercent / 100.0, physics.getSpeed()));

        tickTime = SystemClock.elapsedRealtime();
        tickHandler.post(tick);
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        if (photoWanted) {
            photoWanted = false;
            pickPhoto();
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        tickHandler.removeCallbacks(tick);
        if (mainapp.isForcingFinish()) return;
        physics.releaseLevers(); // the loco keeps the speed it has reached
        sendSpeed(true);
        threaded_application.activityPaused(activityName);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(EXTRA_THROTTLE, throttle);
        outState.putInt(EXTRA_SPEED, physics.getSpeedStep());
        outState.putInt(EXTRA_DIRECTION, physics.getDirection());
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        mainapp.clearActivityBundleMessageHandler(activity_id_type.CAB);
    }

    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(LocaleHelper.onAttach(base));
    }

    // - - - levers - - -

    @Override
    public void onLever(int zone, int position) {
        switch (zone) {
            case CabPanelView.BRAKE:
                if (position != physics.getBrakeLever()) mainapp.buttonVibration();
                physics.setBrakeLever(position);
                break;
            case CabPanelView.TRACTION:
                if (position != physics.getTractionLever()) {
                    mainapp.buttonVibration();
                    if (position > 0 && physics.getBrake() > 0) toast(R.string.cabReleaseBrakeFirst);
                    else if (position > 0 && physics.getDirection() == direction_type.NEUTRAL) toast(R.string.cabSelectDirectionFirst);
                }
                physics.setTractionLever(position);
                break;
            case CabPanelView.REVERSER:
                changeDirection(position > 0 ? direction_type.FORWARD
                        : (position < 0 ? direction_type.REVERSE : direction_type.NEUTRAL));
                break;
        }
        showState();
    }

    @Override
    public void onLeverReleased(int zone) {
        if (zone == CabPanelView.BRAKE) physics.setBrakeLever(0);
        else if (zone == CabPanelView.TRACTION) physics.setTractionLever(0);
        showState(); // the reverser stays where it was put
    }

    @Override
    public void onZonesChanged(String zones) {
        prefs.edit().putString(PREF_ZONES, zones).apply();
    }

    private void editZone(int zone) {
        if (zone >= 0) physics.reset(physics.getSpeed(), physics.getDirection()); // coast while editing
        panel.setEditingZone(zone);
        findViewById(R.id.cab_edit_line).setVisibility(zone >= 0 ? View.VISIBLE : View.GONE);
        findViewById(R.id.cab_edit_brake).setAlpha(zone == CabPanelView.BRAKE ? 1f : 0.5f);
        findViewById(R.id.cab_edit_reverser).setAlpha(zone == CabPanelView.REVERSER ? 1f : 0.5f);
        findViewById(R.id.cab_edit_traction).setAlpha(zone == CabPanelView.TRACTION ? 1f : 0.5f);
        if (zone >= 0) toast(R.string.cabDrawZone);
    }

    private void changeDirection(int direction) {
        if (direction == physics.getDirection()) return;
        if (!physics.setDirection(direction)) {
            toast(R.string.cabStopBeforeReversing);
            return;
        }
        mainapp.buttonVibration();
        if (direction != direction_type.NEUTRAL) sendDirection(direction);
    }

    // - - - commands - - -

    private Consist getActiveConsist() {
        if (throttle < 0 || mainapp.consists == null || throttle >= mainapp.consists.length) return null;
        Consist consist = mainapp.consists[throttle];
        return (consist != null && consist.isActive()) ? consist : null;
    }

    private void sendSpeed(boolean now) {
        int speed = physics.getSpeedStep();
        if (speed == sentSpeed || getActiveConsist() == null) return;
        if (!now && SystemClock.elapsedRealtime() - sentTime < SEND_INTERVAL_MS) return;
        sentSpeed = speed;
        sentTime = SystemClock.elapsedRealtime();

        Bundle bundle = new Bundle();
        bundle.putInt(alert_bundle_tag_type.THROTTLE, throttle);
        bundle.putInt(alert_bundle_tag_type.SPEED, speed);
        mainapp.alertCommHandlerWithBundle(message_type.VELOCITY, bundle);
        // keep the throttle screen underneath in step
        mainapp.alertActivitiesWithBundle(message_type.RECEIVED_THROTTLE_SET_SPEED,
                new Bundle(bundle), activity_id_type.THROTTLE);
    }

    private void sendDirection(int direction) {
        Consist consist = getActiveConsist();
        if (consist == null) return;
        for (String address : consist.getList()) {
            int locoDirection = direction;
            if (Boolean.TRUE.equals(consist.isReverseOfLead(address))) locoDirection ^= 1;
            Bundle bundle = new Bundle();
            bundle.putString(alert_bundle_tag_type.LOCO_TEXT, address);
            bundle.putInt(alert_bundle_tag_type.THROTTLE, throttle);
            bundle.putInt(alert_bundle_tag_type.DIRECTION, locoDirection);
            mainapp.alertCommHandlerWithBundle(message_type.DIRECTION, bundle);
        }
        Bundle bundle = new Bundle();
        bundle.putString(alert_bundle_tag_type.LOCO, consist.getLeadAddr());
        bundle.putInt(alert_bundle_tag_type.THROTTLE, throttle);
        bundle.putInt(alert_bundle_tag_type.DIRECTION, direction);
        mainapp.alertActivitiesWithBundle(message_type.RECEIVED_THROTTLE_SET_DIRECTION,
                bundle, activity_id_type.THROTTLE);
    }

    private void emergencyStop() {
        physics.emergencyStop();
        sentSpeed = 0;
        sentTime = SystemClock.elapsedRealtime();
        if (getActiveConsist() != null) {
            Bundle bundle = new Bundle();
            bundle.putInt(alert_bundle_tag_type.THROTTLE, throttle);
            mainapp.alertCommHandlerWithBundle(message_type.ESTOP_ONE_THROTTLE, bundle);
        }
        mainapp.buttonVibration();
        showState();
    }

    // - - - display - - -

    private void showState() {
        int direction = physics.getDirection();
        panel.setZoneState(CabPanelView.BRAKE, physics.getBrakeLever(), percent(physics.getBrake()));
        panel.setZoneState(CabPanelView.TRACTION, physics.getTractionLever(), percent(physics.getTraction()));
        panel.setZoneState(CabPanelView.REVERSER,
                direction == direction_type.FORWARD ? 1 : (direction == direction_type.REVERSE ? -1 : 0), "");
        Consist consist = getActiveConsist();
        String loco = (consist != null) ? consist.toString() : getString(R.string.cabSimulation);
        status.setText(getString(R.string.cabStatus, loco, physics.getSpeedStep()));
    }

    private static String percent(double level) {
        return Math.round(level * 100) + " %";
    }

    private void toast(int resourceId) {
        mainapp.safeToast(resourceId, Toast.LENGTH_SHORT);
    }

    // - - - photo - - -

    private void pickPhoto() {
        // not a real trip to the background: no warning, no stopping of trains
        threaded_application.inBackgroundForImageOrPermission = true;
        threaded_application.activityInTransition(activityName);
        photoPicker.launch("image/*");
    }

    private void showPhoto() {
        File file = new File(getFilesDir(), PHOTO_FILE);
        Bitmap photo = file.exists() ? BitmapFactory.decodeFile(file.getPath()) : null;
        panel.setPhoto(photo);
        // turn the screen the way the photo was taken, so it is shown as large as possible
        setRequestedOrientation(photo == null ? ActivityInfo.SCREEN_ORIENTATION_FULL_USER
                : (photo.getWidth() > photo.getHeight() ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT));
    }

    // copy the picked image into the app, scaled down and upright
    private void importPhoto(Uri uri) {
        new Thread(() -> {
            File source = new File(getCacheDir(), "cab_import");
            File scaled = new File(getCacheDir(), "cab_scaled.jpg");
            boolean done = false;
            try {
                try (InputStream in = getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(source)) {
                    if (in == null) throw new IOException("cannot open " + uri);
                    byte[] buffer = new byte[65536];
                    for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
                }
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(source.getPath(), options);
                options.inSampleSize = 1;
                while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > PHOTO_MAX_PIXELS) {
                    options.inSampleSize *= 2;
                }
                options.inJustDecodeBounds = false;
                Bitmap bitmap = BitmapFactory.decodeFile(source.getPath(), options);
                if (bitmap != null) {
                    int degrees = new ExifInterface(source.getPath()).getRotationDegrees();
                    if (degrees != 0) {
                        Matrix matrix = new Matrix();
                        matrix.postRotate(degrees);
                        bitmap = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
                    }
                    try (OutputStream out = new FileOutputStream(scaled)) {
                        done = bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out);
                    }
                    done = done && scaled.renameTo(new File(getFilesDir(), PHOTO_FILE));
                }
            } catch (IOException | RuntimeException e) {
                threaded_application.logging('e', activityName + ": importPhoto(): " + e.getMessage());
            }
            //noinspection ResultOfMethodCallIgnored
            source.delete();
            boolean imported = done;
            runOnUiThread(() -> {
                if (imported) {
                    showPhoto();
                    editZone(CabPanelView.BRAKE); // new photo: place the zones on it
                } else {
                    toast(R.string.cabPhotoFailed);
                }
            });
        }).start();
    }
}
