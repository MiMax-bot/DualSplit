package com.geminisplit.app;

import android.view.MotionEvent;
import android.view.Surface;

interface IVirtualDisplayService {
    int createOrUpdateDisplay(in Surface surface, int width, int height, int dpi) = 1;
    void resizeDisplay(int width, int height, int dpi) = 2;
    void updateSurface(in Surface surface) = 3;
    void releaseDisplay() = 4;
    int getDisplayId() = 5;
    String launchApp(String packageName, String componentName) = 6;
    boolean injectMotionEvent(in MotionEvent event) = 7;
    boolean injectKeyEvent(int keyCode, int action) = 8;
    String execShell(String command) = 9;
    String getLastError() = 10;

    // Required Shizuku UserService destroy transaction code
    void destroy() = 16777114;
}
