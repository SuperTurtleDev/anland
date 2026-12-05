package com.anlandnext.awl;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.Button;
import android.widget.LinearLayout;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/** App-owned legacy-style bottom extra keys. No preferences or implicit layout. */
final class AwlExtraKeys extends LinearLayout {
    interface Output {
        void key(int code, int[] modifiers);
        void text(String text, int modifiers);
        void customKey(int id);
        void keyboard();
    }
    private static final class Modifier {
        boolean active, locked;
        final ArrayList<Button> buttons = new ArrayList<>();
    }
    private final Output output;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<Integer, Modifier> modifiers = new LinkedHashMap<>();
    private final ArrayList<KeyButton> keys = new ArrayList<>();
    final boolean overlay;
    final int desiredHeight;

    AwlExtraKeys(Context context, JSONObject config, Output output) throws JSONException {
        super(context); this.output = output;
        overlay = config.getString("mode").equals("overlay");
        setOrientation(VERTICAL);
        setBackgroundColor(overlay ? 0x99000000 : 0xcc000000);
        setMotionEventSplittingEnabled(false);
        int rowHeight = Math.round(config.optInt("row_height_dp", 40) * getResources().getDisplayMetrics().density);
        JSONArray rows = config.getJSONArray("rows"); desiredHeight = rowHeight * rows.length();
        for (int r=0; r<rows.length(); r++) {
            LinearLayout row = new LinearLayout(context); row.setMotionEventSplittingEnabled(false);
            JSONArray items = rows.getJSONArray(r);
            for (int c=0; c<items.length(); c++) {
                KeyButton key = new KeyButton(items.getJSONObject(c)); keys.add(key);
                row.addView(key, new LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
            }
            addView(row, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, rowHeight));
        }
    }
    private static int mask(int c) {
        switch(c) { case 29:case 97:return 1;case 56:case 100:return 2;case 42:case 54:return 4;case 125:case 126:return 8;default:return 0; }
    }
    private Modifier modifier(int code) {
        Modifier m=modifiers.get(code);
        if(m==null){m=new Modifier();modifiers.put(code,m);}return m;
    }
    private void paint() {
        for(Modifier m:modifiers.values())for(Button b:m.buttons){
            b.setTextColor(m.active?0xff80deea:Color.WHITE);
            b.setBackgroundColor(m.active?(m.locked?0xff607d8b:0xff7f7f7f):Color.TRANSPARENT);
        }
    }
    private void consume() {
        for(Modifier m:modifiers.values())if(!m.locked)m.active=false;
        paint();
    }
    private void fire(JSONObject key) {
        String type=key.optString("type");int code=key.optInt("code");
        switch(type) {
        case "modifier": {
            Modifier m=modifier(code); m.active=!m.active;m.locked=false;paint();break;
        }
        case "key": {
            int n=0;for(Modifier m:modifiers.values())if(m.active)n++;
            int[] codes=new int[n];int i=0;
            for(java.util.Map.Entry<Integer,Modifier> e:modifiers.entrySet())if(e.getValue().active)codes[i++]=e.getKey();
            output.key(code,codes);consume();break;
        }
        case "text": {
            int bits=0;for(java.util.Map.Entry<Integer,Modifier> e:modifiers.entrySet())if(e.getValue().active)bits|=mask(e.getKey());
            output.text(key.optString("text"),bits);consume();break;
        }
        case "keyboard": output.keyboard();break;
        case "customkey": output.customKey((int)key.optLong("id"));break;
        }
    }
    void cancel() {
        for(KeyButton k:keys)k.cancel();
        for(Modifier m:modifiers.values()){m.active=false;m.locked=false;}paint();
    }
    @Override protected void onDetachedFromWindow(){cancel();super.onDetachedFromWindow();}

    private final class KeyButton extends Button {
        final JSONObject key, popup;
        final String label;
        boolean held, repeated, longHeld, alternate;
        float downY;
        int pointerId;
        KeyButton(JSONObject key) throws JSONException {
            super(AwlExtraKeys.this.getContext());this.key=key;popup=key.optJSONObject("popup");
            label=key.getString("label");setText(label);setTextColor(Color.WHITE);setTextSize(12);
            setPadding(0,0,0,0);setMinWidth(0);setMinimumWidth(0);setMinHeight(0);setMinimumHeight(0);
            setAllCaps(false);setBackgroundColor(Color.TRANSPARENT);setFocusable(false);
            setContentDescription("AWL key " + label);
            if(key.getString("type").equals("modifier"))modifier(key.getInt("code")).buttons.add(this);
        }
        final Runnable repeat = new Runnable(){public void run(){
            if(!held||alternate)return;repeated=true;fire(key);handler.postDelayed(this,80);
        }};
        final Runnable longPress = new Runnable(){public void run(){
            if(!held||alternate)return;
            if(key.optString("type").equals("modifier")){
                Modifier m=modifier(key.optInt("code"));m.active=true;m.locked=true;longHeld=true;paint();
            } else if(key.optBoolean("repeat")) repeat.run();
        }};
        void cancel(){held=false;handler.removeCallbacks(repeat);handler.removeCallbacks(longPress);setPressed(false);setText(label);}
        @Override public boolean performClick(){super.performClick();fire(key);return true;}
        @Override public boolean onTouchEvent(MotionEvent e){
            switch(e.getActionMasked()){
            case MotionEvent.ACTION_DOWN:
                cancel();held=true;repeated=false;longHeld=false;alternate=false;downY=e.getY();pointerId=e.getPointerId(0);
                setPressed(true);handler.postDelayed(longPress,ViewConfiguration.getLongPressTimeout());return true;
            case MotionEvent.ACTION_MOVE: {
                int i=e.findPointerIndex(pointerId);if(!held||i<0)return true;
                if(!repeated&&!longHeld&&popup!=null&&downY-e.getY(i)>ViewConfiguration.get(getContext()).getScaledTouchSlop()){
                    alternate=true;handler.removeCallbacks(longPress);setText(popup.optString("label"));
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if(e.getPointerId(e.getActionIndex())==pointerId)cancel();return true;
            case MotionEvent.ACTION_CANCEL: cancel();return true;
            case MotionEvent.ACTION_UP:
                boolean click=held&&!repeated&&!longHeld;boolean alt=alternate;cancel();
                if(click){if(alt)fire(popup);else performClick();}return true;
            default:return true;
            }
        }
    }
}
