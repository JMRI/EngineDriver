package jmri.enginedriver.util;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * Photo of a locomotive desk with three touch zones, each split in three positions (+1, 0, -1).
 * A zone taller than wide is a vertical lever (+1 at the top), otherwise a horizontal one
 * (+1 on the right). Zones are stored relative to the photo, so they stay on the same levers
 * whatever the screen size or orientation.
 */
public class CabPanelView extends View {
    public static final int BRAKE = 0;
    public static final int REVERSER = 1;
    public static final int TRACTION = 2;
    private static final int ZONE_COUNT = 3;

    public interface Listener {
        /** A finger is on position +1, 0 or -1 of a zone. */
        void onLever(int zone, int position);
        /** The finger left a zone. */
        void onLeverReleased(int zone);
        void onZonesChanged(String zones);
    }

    private final RectF[] zones = new RectF[ZONE_COUNT];
    private final String[] titles = {"", "", ""};
    private final String[][] labels = {{"+", "N", "−"}, {"+", "N", "−"}, {"+", "N", "−"}};
    private final int[] positions = {0, 0, 0};
    private final String[] values = {"", "", ""};
    private final int[] pointerZone = new int[32];

    private final Paint fill = new Paint();
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density = getResources().getDisplayMetrics().density;

    private Bitmap photo;
    private Listener listener;
    private int editingZone = -1;
    private float startX, startY;
    private RectF drawing;

    public CabPanelView(Context context, AttributeSet attrs) {
        super(context, attrs);
        line.setStyle(Paint.Style.STROKE);
        line.setColor(Color.WHITE);
        line.setStrokeWidth(2 * density);
        text.setColor(Color.WHITE);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(15 * density);
        text.setShadowLayer(4 * density, 0, 0, Color.BLACK);
        setZones(null);
        clearPointers();
    }

    public void setListener(Listener newListener) { listener = newListener; }

    public void setPhoto(Bitmap bitmap) {
        photo = bitmap;
        invalidate();
    }

    public void setZoneTexts(int zone, String title, String plus, String neutral, String minus) {
        titles[zone] = title;
        labels[zone] = new String[]{plus, neutral, minus};
    }

    public void setZoneState(int zone, int position, String value) {
        positions[zone] = position;
        values[zone] = value;
        invalidate();
    }

    /** Index of the zone being drawn, or -1 for normal driving. */
    public void setEditingZone(int zone) {
        editingZone = zone;
        drawing = null;
        releaseAll();
        invalidate();
    }

    public void setZones(String stored) {
        for (int i = 0; i < ZONE_COUNT; i++) { // default: three levers side by side
            float left = 0.08f + i * 0.31f;
            zones[i] = new RectF(left, 0.25f, left + 0.22f, 0.92f);
        }
        if (stored != null) {
            String[] parts = stored.split(";");
            try {
                for (int i = 0; i < ZONE_COUNT && i < parts.length; i++) {
                    String[] v = parts[i].split(",");
                    zones[i] = new RectF(Float.parseFloat(v[0]), Float.parseFloat(v[1]),
                            Float.parseFloat(v[2]), Float.parseFloat(v[3]));
                }
            } catch (RuntimeException ignored) { // damaged preference: keep what could be read
            }
        }
        invalidate();
    }

    private String storedZones() {
        StringBuilder out = new StringBuilder();
        for (RectF z : zones) {
            out.append(z.left).append(',').append(z.top).append(',')
                    .append(z.right).append(',').append(z.bottom).append(';');
        }
        return out.toString();
    }

    /** Area covered by the photo (fit center), or the whole view without a photo. */
    private RectF imageArea() {
        float w = getWidth(), h = getHeight();
        if (photo == null) return new RectF(0, 0, w, h);
        float scale = Math.min(w / photo.getWidth(), h / photo.getHeight());
        float pw = photo.getWidth() * scale, ph = photo.getHeight() * scale;
        return new RectF((w - pw) / 2, (h - ph) / 2, (w + pw) / 2, (h + ph) / 2);
    }

    private RectF onScreen(int zone) {
        RectF a = imageArea(), z = zones[zone];
        return new RectF(a.left + z.left * a.width(), a.top + z.top * a.height(),
                a.left + z.right * a.width(), a.top + z.bottom * a.height());
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (photo != null) canvas.drawBitmap(photo, null, imageArea(), null);
        for (int i = 0; i < ZONE_COUNT; i++) drawZone(canvas, i);
        if (drawing != null) canvas.drawRect(drawing, line);
    }

    private void drawZone(Canvas canvas, int zone) {
        RectF r = onScreen(zone);
        boolean vertical = r.height() >= r.width();
        float textOffset = -(text.ascent() + text.descent()) / 2;
        for (int band = 0; band < 3; band++) { // band 0 is +1
            int position = 1 - band;
            RectF b = new RectF(r);
            if (vertical) {
                b.top = r.top + band * r.height() / 3;
                b.bottom = b.top + r.height() / 3;
            } else {
                b.left = r.left + (2 - band) * r.width() / 3;
                b.right = b.left + r.width() / 3;
            }
            fill.setColor(position == positions[zone] ? 0xB0FF9800 : 0x50000000);
            canvas.drawRect(b, fill);
            canvas.drawRect(b, line);
            canvas.drawText(labels[zone][band], b.centerX(), b.centerY() + textOffset, text);
        }
        float above = Math.max(r.top - 6 * density, 2 * text.getTextSize());
        canvas.drawText(titles[zone], r.centerX(), above - text.getTextSize() * 1.2f, text);
        canvas.drawText(values[zone], r.centerX(), above, text);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (editingZone >= 0) return drawZoneTouch(event);

        int action = event.getActionMasked();
        int index = event.getActionIndex();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                int id = event.getPointerId(index);
                if (id < pointerZone.length) {
                    pointerZone[id] = zoneAt(event.getX(index), event.getY(index));
                    move(pointerZone[id], event.getX(index), event.getY(index));
                }
                break;
            }
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < event.getPointerCount(); i++) {
                    int id = event.getPointerId(i);
                    if (id < pointerZone.length) move(pointerZone[id], event.getX(i), event.getY(i));
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int id = event.getPointerId(index);
                if (id < pointerZone.length) release(id);
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                releaseAll();
                break;
        }
        return true;
    }

    private int zoneAt(float x, float y) {
        for (int i = 0; i < ZONE_COUNT; i++) {
            if (onScreen(i).contains(x, y)) return i;
        }
        return -1;
    }

    // a finger sliding past the end of a zone stays on the end position
    private void move(int zone, float x, float y) {
        if (zone < 0 || listener == null) return;
        RectF r = onScreen(zone);
        float fraction = (r.height() >= r.width())
                ? (r.bottom - y) / r.height()
                : (x - r.left) / r.width();
        int position = fraction > 2f / 3 ? 1 : (fraction < 1f / 3 ? -1 : 0);
        listener.onLever(zone, position);
    }

    private void release(int pointerId) {
        int zone = pointerZone[pointerId];
        pointerZone[pointerId] = -1;
        if (zone >= 0 && listener != null) listener.onLeverReleased(zone);
    }

    private void releaseAll() {
        for (int id = 0; id < pointerZone.length; id++) release(id);
    }

    private void clearPointers() {
        for (int id = 0; id < pointerZone.length; id++) pointerZone[id] = -1;
    }

    private boolean drawZoneTouch(MotionEvent event) {
        RectF area = imageArea();
        float x = Math.max(area.left, Math.min(area.right, event.getX()));
        float y = Math.max(area.top, Math.min(area.bottom, event.getY()));
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startX = x;
                startY = y;
                break;
            case MotionEvent.ACTION_MOVE:
                drawing = new RectF(Math.min(startX, x), Math.min(startY, y),
                        Math.max(startX, x), Math.max(startY, y));
                break;
            case MotionEvent.ACTION_UP:
                // too small to hold three positions: ignore, probably an accidental tap
                if (drawing != null && Math.min(drawing.width(), drawing.height()) >= 32 * density
                        && Math.max(drawing.width(), drawing.height()) >= 96 * density) {
                    zones[editingZone] = new RectF(
                            (drawing.left - area.left) / area.width(), (drawing.top - area.top) / area.height(),
                            (drawing.right - area.left) / area.width(), (drawing.bottom - area.top) / area.height());
                    if (listener != null) listener.onZonesChanged(storedZones());
                }
                drawing = null;
                break;
            case MotionEvent.ACTION_CANCEL:
                drawing = null;
                break;
        }
        invalidate();
        return true;
    }
}
