package com.fajar.chessagent;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.view.accessibility.AccessibilityEvent;

/** Eksekutor input: tap/drag bidak tanpa root lewat gesture aksesibilitas. */
public final class AgentAccessibilityService extends AccessibilityService {
    private static volatile AgentAccessibilityService instance;

    public static boolean isEnabled() {
        return instance != null;
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override
    public void onInterrupt() { }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    public static boolean performDrag(float x1, float y1, float x2, float y2) {
        AgentAccessibilityService s = instance;
        if (s == null) return false;
        Path path = new Path();
        path.moveTo(x1, y1);
        path.lineTo(x2, y2);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 240);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
        return s.dispatchGesture(gesture, null, null);
    }

    public static boolean performTap(float x, float y) {
        AgentAccessibilityService s = instance;
        if (s == null) return false;
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.StrokeDescription stroke =
                new GestureDescription.StrokeDescription(path, 0, 60);
        GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
        return s.dispatchGesture(gesture, null, null);
    }
}
