package com.yi360.remote;

import android.app.Application;

import com.google.android.material.color.DynamicColors;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class RemoteApplication extends Application {
    static final ExecutorService CAMERA_CONTROL = Executors.newSingleThreadExecutor();

    @Override public void onCreate() {
        super.onCreate();
        DynamicColors.applyToActivitiesIfAvailable(this);
    }
}
