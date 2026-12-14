package app.polaroidcam.offline;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

/**
 * Fetches ONE position per shot, for the sole purpose of stamping it into the
 * photo's metadata.
 *
 * The fix starts when the camera app is launched and is picked up when the
 * photo comes back. The system camera needs a few seconds, so a fix usually
 * arrives while it is open; if the device is slow (first GPS fix after a cold
 * boot can take a minute) a recent last-known position is used instead. After
 * that the listener is removed again - there is no continuous tracking, so this
 * costs no battery while the app just sits there.
 *
 * If the location permission is not granted, start() is a no-op and take()
 * returns null, so taking photos keeps working exactly as before - just without
 * coordinates.
 */
final class OneShotLocation implements LocationListener {

    /** How long to keep listening while the camera app is open. */
    private static final long TIMEOUT_MS = 60000L;
    /** A cached last-known fix older than this belongs to a different place. */
    private static final long MAX_LAST_KNOWN_AGE_MS = 10 * 60 * 1000L;

    private final Activity activity;
    private final LocationManager manager;
    private final Handler handler;
    private final Runnable timeout = new Runnable() {
        public void run() {
            stop();
        }
    };

    private Location best;

    OneShotLocation(Activity activity) {
        this.activity = activity;
        this.manager = (LocationManager) activity.getSystemService(Context.LOCATION_SERVICE);
        this.handler = new Handler(Looper.getMainLooper());
    }

    boolean canLocate() {
        return granted(Manifest.permission.ACCESS_FINE_LOCATION)
                || granted(Manifest.permission.ACCESS_COARSE_LOCATION);
    }

    private boolean granted(String permission) {
        return activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** Begins a fresh fix. Safe to call repeatedly; without permission it does nothing. */
    void start() {
        stop();
        best = null;
        if (manager == null || !canLocate()) return;
        try {
            for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                if (!manager.isProviderEnabled(provider)) continue;
                manager.requestLocationUpdates(provider, 0L, 0f, this, Looper.getMainLooper());
            }
        } catch (SecurityException ignored) {
            // Permission was revoked in between: take() will fall back to last-known.
        }
        handler.postDelayed(timeout, TIMEOUT_MS);
    }

    /** Stops listening. */
    void stop() {
        handler.removeCallbacks(timeout);
        if (manager == null) return;
        try {
            manager.removeUpdates(this);
        } catch (Exception ignored) {
        }
    }

    /**
     * Returns {latitude, longitude, timeMillis} for the shot that just came back
     * and clears the state, or null when no usable position exists.
     */
    double[] take() {
        Location fix = best;
        if (fix == null) fix = lastKnown();
        stop();
        best = null;
        if (fix == null) return null;
        return new double[]{fix.getLatitude(), fix.getLongitude(), fix.getTime()};
    }

    private Location lastKnown() {
        if (manager == null || !canLocate()) return null;
        Location newest = null;
        try {
            for (String provider : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
                Location l = manager.getLastKnownLocation(provider);
                if (l == null) continue;
                if (newest == null || l.getTime() > newest.getTime()) newest = l;
            }
        } catch (Exception ignored) {
            return null;
        }
        if (newest == null) return null;
        if (System.currentTimeMillis() - newest.getTime() > MAX_LAST_KNOWN_AGE_MS) return null;
        return newest;
    }

    // ------------------------------------------------------------ LocationListener

    @Override
    public void onLocationChanged(Location location) {
        if (location == null) return;
        if (best == null || location.getTime() >= best.getTime()) best = location;
    }

    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
    }

    @Override
    public void onProviderEnabled(String provider) {
    }

    @Override
    public void onProviderDisabled(String provider) {
    }
}
