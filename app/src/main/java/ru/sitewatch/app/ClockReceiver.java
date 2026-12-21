package ru.sitewatch.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class ClockReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String action = i.getAction();
        if (Scheduler.WAKE.equals(action)) {
            Scheduler.wake(c, i);
            return;
        }
        Scheduler.sync(c, Intent.ACTION_TIME_CHANGED.equals(action) || Intent.ACTION_TIMEZONE_CHANGED.equals(action));
    }
}
