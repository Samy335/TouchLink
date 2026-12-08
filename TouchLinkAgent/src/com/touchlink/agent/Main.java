package com.touchlink.agent;

import android.graphics.Point;
import android.hardware.input.InputManager;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Lightweight on-device multitouch & key injector executed via:
 *   CLASSPATH=/data/local/tmp/touchlink-agent.dex app_process /system/bin com.touchlink.agent.Main <port>
 *
 * Uses Android's hidden InputManager.injectInputEvent() (permitted for the ADB shell user)
 * to inject true 10-finger MotionEvents directly into the emulator or phone.
 *
 * Binary protocol (big-endian, fixed 16 bytes per packet):
 *   byte  type       : 1 = TOUCH, 2 = KEY, 3 = PING
 *   byte  action     : TOUCH: 0=DOWN, 1=UP, 2=MOVE, 3=CANCEL | KEY: 0=DOWN, 1=UP, 2=PRESS
 *   short idOrCode   : TOUCH: pointerId (0..9) | KEY: Android KeyEvent keycode
 *   float normX      : normalized X [0.0 .. 1.0] (TOUCH only)
 *   float normY      : normalized Y [0.0 .. 1.0] (TOUCH only)
 *   float pressure   : pressure [0.0 .. 1.0] (TOUCH only)
 */
public final class Main {

    private static final int MAX_POINTERS = 10;
    private static final int PACKET_TOUCH = 1;
    private static final int PACKET_KEY = 2;
    private static final int PACKET_PING = 3;

    private static final int TOUCH_DOWN = 0;
    private static final int TOUCH_UP = 1;
    private static final int TOUCH_MOVE = 2;
    private static final int TOUCH_CANCEL = 3;

    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;

    private static Object inputManager;
    private static Method injectInputEventMethod;

    private static Object windowManager;
    private static Method getInitialDisplaySizeMethod;
    private static Method getBaseDisplaySizeMethod;
    private static Method getDefaultDisplayRotationMethod;

    private static final class PointerState {
        int id;
        float x;
        float y;
        float pressure;
        boolean active;
    }

    private static final PointerState[] pointers = new PointerState[MAX_POINTERS];
    private static long downTime = 0L;

    static {
        for (int i = 0; i < MAX_POINTERS; i++) {
            pointers[i] = new PointerState();
        }
    }

    public static void main(String[] args) {
        int port = 27190;
        if (args.length > 0) {
            try {
                port = Integer.parseInt(args[0]);
            } catch (NumberFormatException ignored) {
            }
        }

        try {
            initReflection();
            System.out.println("TOUCHLINK_AGENT_READY port=" + port);
            System.out.flush();
            runServer(port);
        } catch (Throwable t) {
            System.err.println("TOUCHLINK_AGENT_FATAL: " + t);
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void initReflection() throws Exception {
        // Android 14+ moved InputManager.getInstance() to InputManagerGlobal.getInstance()
        try {
            Class<?> imgClass = Class.forName("android.hardware.input.InputManagerGlobal");
            Method getInstance = imgClass.getDeclaredMethod("getInstance");
            inputManager = getInstance.invoke(null);
            injectInputEventMethod = imgClass.getMethod("injectInputEvent", InputEvent.class, int.class);
        } catch (Throwable ignored) {
            Method getInstance = InputManager.class.getDeclaredMethod("getInstance");
            inputManager = getInstance.invoke(null);
            injectInputEventMethod = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
        }

        // WindowManager for querying live display dimensions & rotation
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            Method getService = serviceManager.getDeclaredMethod("getService", String.class);
            IBinder binder = (IBinder) getService.invoke(null, "window");
            Class<?> stub = Class.forName("android.view.IWindowManager$Stub");
            Method asInterface = stub.getDeclaredMethod("asInterface", IBinder.class);
            windowManager = asInterface.invoke(null, binder);
            try {
                getBaseDisplaySizeMethod = windowManager.getClass().getMethod("getBaseDisplaySize", int.class, Point.class);
            } catch (NoSuchMethodException ignored) {
            }
            try {
                getInitialDisplaySizeMethod = windowManager.getClass().getMethod("getInitialDisplaySize", int.class, Point.class);
            } catch (NoSuchMethodException ignored) {
            }
            try {
                getDefaultDisplayRotationMethod = windowManager.getClass().getMethod("getDefaultDisplayRotation");
            } catch (NoSuchMethodException ignored) {
            }
        } catch (Throwable t) {
            System.err.println("Warning: IWindowManager reflection fallback: " + t);
        }
    }

    private static Point getDisplaySize() {
        Point p = new Point(1920, 1080);
        if (windowManager != null) {
            try {
                if (getBaseDisplaySizeMethod != null) {
                    getBaseDisplaySizeMethod.invoke(windowManager, 0, p);
                } else if (getInitialDisplaySizeMethod != null) {
                    getInitialDisplaySizeMethod.invoke(windowManager, 0, p);
                }
                if (getDefaultDisplayRotationMethod != null) {
                    int rotation = (Integer) getDefaultDisplayRotationMethod.invoke(windowManager);
                    // Rotation 1 (90 deg) or 3 (270 deg) swaps width and height relative to natural orientation
                    if (rotation == 1 || rotation == 3) {
                        int tmp = p.x;
                        p.x = p.y;
                        p.y = tmp;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return p;
    }

    private static void runServer(int port) throws IOException {
        try (ServerSocket server = new ServerSocket(port, 4, InetAddress.getByName("127.0.0.1"))) {
            server.setReuseAddress(true);
            while (true) {
                try (Socket client = server.accept()) {
                    client.setTcpNoDelay(true);
                    handleClient(client);
                } catch (IOException e) {
                    releaseAllPointers();
                }
            }
        }
    }

    private static void handleClient(Socket client) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream(), 4096));
        while (true) {
            int type;
            try {
                type = in.readUnsignedByte();
            } catch (EOFException eof) {
                releaseAllPointers();
                return;
            }
            int action = in.readUnsignedByte();
            int idOrCode = in.readShort() & 0xFFFF;
            float normX = in.readFloat();
            float normY = in.readFloat();
            float pressure = in.readFloat();

            if (type == PACKET_TOUCH) {
                handleTouch(action, idOrCode, normX, normY, pressure);
            } else if (type == PACKET_KEY) {
                handleKey(action, idOrCode);
            } else if (type == PACKET_PING) {
                // Keep-alive no-op
            }
        }
    }

    private static void handleTouch(int action, int pointerId, float normX, float normY, float pressure) {
        Point size = getDisplaySize();
        float x = clamp(normX, 0f, 1f) * size.x;
        float y = clamp(normY, 0f, 1f) * size.y;
        float p = pressure <= 0f ? 1.0f : clamp(pressure, 0.01f, 1.0f);

        long now = SystemClock.uptimeMillis();

        if (action == TOUCH_CANCEL) {
            releaseAllPointers();
            return;
        }

        if (action == TOUCH_DOWN) {
            int slot = findPointerSlot(pointerId);
            if (slot < 0) {
                slot = findFreeSlot();
            }
            if (slot < 0) {
                return; // Max 10 pointers already active
            }
            int activeBefore = countActivePointers();
            pointers[slot].active = true;
            pointers[slot].id = pointerId;
            pointers[slot].x = x;
            pointers[slot].y = y;
            pointers[slot].pressure = p;

            if (activeBefore == 0) {
                downTime = now;
                injectMotionEvent(MotionEvent.ACTION_DOWN, slot, now);
            } else {
                int packedIndex = getActiveIndexForSlot(slot);
                int motionAction = MotionEvent.ACTION_POINTER_DOWN | (packedIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                injectMotionEvent(motionAction, slot, now);
            }
        } else if (action == TOUCH_MOVE) {
            int slot = findPointerSlot(pointerId);
            if (slot < 0) {
                return;
            }
            pointers[slot].x = x;
            pointers[slot].y = y;
            pointers[slot].pressure = p;
            injectMotionEvent(MotionEvent.ACTION_MOVE, slot, now);
        } else if (action == TOUCH_UP) {
            int slot = findPointerSlot(pointerId);
            if (slot < 0) {
                return;
            }
            pointers[slot].x = x;
            pointers[slot].y = y;
            pointers[slot].pressure = 0f;

            int activeCount = countActivePointers();
            if (activeCount <= 1) {
                injectMotionEvent(MotionEvent.ACTION_UP, slot, now);
            } else {
                int packedIndex = getActiveIndexForSlot(slot);
                int motionAction = MotionEvent.ACTION_POINTER_UP | (packedIndex << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
                injectMotionEvent(motionAction, slot, now);
            }
            pointers[slot].active = false;
        }
    }

    private static void injectMotionEvent(int action, int targetSlot, long eventTime) {
        int count = countActivePointers();
        if (count == 0) {
            return;
        }

        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];

        int idx = 0;
        for (int i = 0; i < MAX_POINTERS; i++) {
            PointerState ps = pointers[i];
            if (!ps.active) {
                continue;
            }
            MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
            pp.id = ps.id;
            pp.toolType = MotionEvent.TOOL_TYPE_FINGER;
            props[idx] = pp;

            MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
            pc.x = ps.x;
            pc.y = ps.y;
            pc.pressure = ps.pressure;
            pc.size = 0.05f;
            coords[idx] = pc;
            idx++;
        }

        MotionEvent event = MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                count,
                props,
                coords,
                0,
                0,
                1.0f,
                1.0f,
                0,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0
        );

        try {
            injectInputEventMethod.invoke(inputManager, event, INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Throwable ignored) {
        } finally {
            event.recycle();
        }
    }

    private static void releaseAllPointers() {
        if (countActivePointers() == 0) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        injectMotionEvent(MotionEvent.ACTION_CANCEL, 0, now);
        for (int i = 0; i < MAX_POINTERS; i++) {
            pointers[i].active = false;
        }
    }

    private static void handleKey(int action, int keyCode) {
        long now = SystemClock.uptimeMillis();
        if (action == 0 || action == 2) {
            injectKeyEvent(KeyEvent.ACTION_DOWN, keyCode, now);
        }
        if (action == 1 || action == 2) {
            injectKeyEvent(KeyEvent.ACTION_UP, keyCode, now);
        }
    }

    private static void injectKeyEvent(int action, int keyCode, long now) {
        KeyEvent ev = new KeyEvent(
                now,
                now,
                action,
                keyCode,
                0,
                0,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                0,
                InputDevice.SOURCE_KEYBOARD
        );
        try {
            injectInputEventMethod.invoke(inputManager, ev, INJECT_INPUT_EVENT_MODE_ASYNC);
        } catch (Throwable ignored) {
        }
    }

    private static int findPointerSlot(int pointerId) {
        for (int i = 0; i < MAX_POINTERS; i++) {
            if (pointers[i].active && pointers[i].id == pointerId) {
                return i;
            }
        }
        return -1;
    }

    private static int findFreeSlot() {
        for (int i = 0; i < MAX_POINTERS; i++) {
            if (!pointers[i].active) {
                return i;
            }
        }
        return -1;
    }

    private static int countActivePointers() {
        int c = 0;
        for (int i = 0; i < MAX_POINTERS; i++) {
            if (pointers[i].active) {
                c++;
            }
        }
        return c;
    }

    private static int getActiveIndexForSlot(int slot) {
        int idx = 0;
        for (int i = 0; i < MAX_POINTERS; i++) {
            if (i == slot) {
                return idx;
            }
            if (pointers[i].active) {
                idx++;
            }
        }
        return 0;
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
