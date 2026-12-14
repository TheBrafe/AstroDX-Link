package com.adxlink;

import android.app.Activity;
import android.app.AppComponentFactory;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/** Sets the Unity graphics flag before the Android 9 activity starts. */
public final class LinkComponentFactory extends AppComponentFactory {
    @Override
    public Activity instantiateActivity(ClassLoader loader, String className, Intent intent)
            throws InstantiationException, IllegalAccessException, ClassNotFoundException {
        if (Build.VERSION.SDK_INT == 28 && intent != null
                && "com.unity3d.player.UnityPlayerActivity".equals(className)) {
            String flags = intent.getStringExtra("unity");
            if (flags == null || !flags.contains("-force-gles30")) {
                intent.putExtra("unity", flags == null ? "-force-gles30" : flags + " -force-gles30");
            }
            Log.i("ADXLINK", "Android 9 compatibility: OpenGL ES 3");
        }
        return super.instantiateActivity(loader, className, intent);
    }
}
