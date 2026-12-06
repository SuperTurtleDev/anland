package com.anlandnext.plugin;

import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import com.anlandnext.awl.plugin.AwlPlugin;
import java.util.Locale;
import org.json.JSONObject;

/** Separately installed dex: the host does not know touchpad or nested-service IDs. */
public final class Entry implements AwlPlugin {
    public String id(){return "touchpad";}
    public String title(android.content.Context context){return Strings.get(context,"name");}
    public void register(Registration r){
        r.value("awl:touchpad:version",()->"1.0");
        r.settings("awl:touchpad:settings",Strings.get(r.context(),"name"),Entry::settings);
        r.service("awl:touchpad",TouchpadService::new);
        if(r.preferences().getBoolean("touchpad_mode",false))
            r.dependsOn("awl:nested-compsitor-services","awl:touchpad");
    }
    private static final class TouchpadService implements Service {
        final Session host; PadView view; Handle mounted;
        TouchpadService(Session host){this.host=host;}
        public void start(JSONObject args){
            view=new PadView(host);
            // Ordinary Android View: full-screen here by choice, not an API constraint.
            mounted=host.view(view,new FrameLayout.LayoutParams(-1,-1));
        }
        public void stop(){if(view!=null)view.cancel();if(mounted!=null)mounted.close();view=null;mounted=null;}
    }
    private static final class PadView extends View implements Touchpad.Output {
        final Session host;final Touchpad pad;final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        float x=Float.NaN,y=Float.NaN;boolean scrolling;
        PadView(Session host){
            super(host.activity());this.host=host;setContentDescription(Strings.get(getContext(),"control_description"));
            pad=new Touchpad(getContext(),this,true);
            SharedPreferences p=host.preferences();
            pad.setTapFilter(p.getBoolean("tap",true),p.getInt("scroll_guard",0),p.getBoolean("debug",false));
            pad.setAccelStrength(p.getFloat("sensitivity",1));
            pad.setScrollSpeed(p.getFloat("scroll_speed",.5f));
            pad.setScrollReversed(p.getBoolean("scroll_reverse",false));
            pad.setMultiFingerGesturesDisabled(p.getBoolean("disable_multi_finger",false));
            pad.setGestureThresholds(p.getFloat("scroll_threshold",.5f),p.getFloat("move_threshold",2.35f));
            pad.setGestureScale(p.getFloat("gesture_scale",800));
        }
        private void position(){if(Float.isNaN(x)){x=host.width()/2f;y=host.height()/2f;}x=Math.max(0,Math.min(Math.max(0,host.width()-1),x));y=Math.max(0,Math.min(Math.max(0,host.height()-1),y));}
        @Override public boolean onTouchEvent(MotionEvent event){
            if((event.getSource()&InputDevice.SOURCE_TOUCHSCREEN)!=InputDevice.SOURCE_TOUCHSCREEN)return false;
            position();pad.setInputBounds(0,0,getWidth(),getHeight());pad.setOutputSize(host.width(),host.height());
            pad.onTouch(event);
            int action=event.getActionMasked();
            if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL || (action==MotionEvent.ACTION_POINTER_UP&&event.getPointerCount()==2))endScroll();
            invalidate();return true;
        }
        void cancel(){pad.cancel();endScroll();}
        @Override protected void onDetachedFromWindow(){cancel();super.onDetachedFromWindow();}
        @Override protected void onWindowVisibilityChanged(int visibility){super.onWindowVisibilityChanged(visibility);if(pad!=null&&visibility!=VISIBLE)cancel();}
        @Override public void onWindowFocusChanged(boolean focused){super.onWindowFocusChanged(focused);if(!focused)cancel();}
        private void endScroll(){if(scrolling){host.scroll(0,0);scrolling=false;}}
        public void onMotion(float dx,float dy){position();x+=dx;y+=dy;position();host.pointerMotion(x,y,dx,dy);invalidate();}
        public void onScroll(int axis,float value){position();host.pointerMotion(x,y,0,0);host.scroll(axis==0?value:0,axis==1?value:0);scrolling=true;}
        public void onButton(int button,boolean pressed){position();host.pointerMotion(x,y,0,0);host.pointerButton(button,pressed);}
        public void onTouch(int action,int id,float px,float py){endScroll();host.touchContact(action,id,px,py);}
        public void onTouchFrame(){}
        public float cursorX(){position();return x;}
        public float cursorY(){position();return y;}
        @Override protected void onDraw(Canvas canvas){
            super.onDraw(canvas);position();float scale=getResources().getDisplayMetrics().density;
            canvas.save();canvas.translate(x,y);canvas.scale(scale,scale);
            Path arrow=new Path();arrow.moveTo(0,0);arrow.lineTo(0,21);arrow.lineTo(5,16);arrow.lineTo(9,24);arrow.lineTo(13,22);arrow.lineTo(9,14);arrow.lineTo(16,14);arrow.close();
            paint.setStyle(Paint.Style.FILL);paint.setColor(Color.WHITE);canvas.drawPath(arrow,paint);
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(1.5f);paint.setColor(Color.BLACK);canvas.drawPath(arrow,paint);canvas.restore();
        }
    }
    private static View settings(Activity activity,SharedPreferences p){
        LinearLayout root=new LinearLayout(activity);root.setOrientation(LinearLayout.VERTICAL);
        toggle(root,p,"touchpad_mode",Strings.get(activity,"mode"),false);
        text(root,Strings.get(activity,"hint"));
        toggle(root,p,"tap",Strings.get(activity,"tap"),true);
        TextView guard=text(root,"");SeekBar guardBar=new SeekBar(activity);guardBar.setMax(20);guardBar.setProgress(Math.max(0,Math.min(20,p.getInt("scroll_guard",0)/50)));root.addView(guardBar);
        guard.setText(String.format(Locale.getDefault(),Strings.get(activity,"guard"),guardBar.getProgress()*50));
        guardBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){public void onProgressChanged(SeekBar b,int v,boolean user){guard.setText(String.format(Locale.getDefault(),Strings.get(activity,"guard"),v*50));if(user)p.edit().putInt("scroll_guard",v*50).apply();}public void onStartTrackingTouch(SeekBar b){}public void onStopTrackingTouch(SeekBar b){}});
        toggle(root,p,"debug",Strings.get(activity,"debug"),false);
        slider(root,p,"sensitivity",Strings.get(activity,"sensitivity"),.5f,10,.05f,1);
        toggle(root,p,"scroll_reverse",Strings.get(activity,"reverse"),false);
        toggle(root,p,"disable_multi_finger",Strings.get(activity,"multi"),false);
        slider(root,p,"scroll_speed",Strings.get(activity,"speed"),.05f,3,.05f,.5f);
        slider(root,p,"scroll_threshold",Strings.get(activity,"scroll_threshold"),.05f,3,.05f,.5f);
        slider(root,p,"move_threshold",Strings.get(activity,"move_threshold"),.1f,8,.05f,2.35f);
        slider(root,p,"gesture_scale",Strings.get(activity,"gesture_scale"),100,3000,20,800);
        return root;
    }
    private static TextView text(LinearLayout root,String text){TextView v=new TextView(root.getContext());v.setText(text);v.setTextSize(14);v.setPadding(0,12,0,12);root.addView(v);return v;}
    private static void toggle(LinearLayout root,SharedPreferences p,String key,String title,boolean fallback){Switch v=new Switch(root.getContext());v.setText(title);v.setChecked(p.getBoolean(key,fallback));v.setOnCheckedChangeListener((b,on)->p.edit().putBoolean(key,on).apply());root.addView(v);}
    private static void slider(LinearLayout root,SharedPreferences p,String key,String title,float min,float max,float step,float fallback){
        TextView label=text(root,"");SeekBar bar=new SeekBar(root.getContext());bar.setMax(Math.round((max-min)/step));bar.setProgress(Math.round((Math.max(min,Math.min(max,p.getFloat(key,fallback)))-min)/step));root.addView(bar);
        label.setText(String.format(Locale.getDefault(),"%s: %.2f",title,min+bar.getProgress()*step));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){public void onProgressChanged(SeekBar b,int v,boolean user){float value=min+v*step;label.setText(String.format(Locale.getDefault(),"%s: %.2f",title,value));if(user)p.edit().putFloat(key,value).apply();}public void onStartTrackingTouch(SeekBar b){}public void onStopTrackingTouch(SeekBar b){}});
    }
}
