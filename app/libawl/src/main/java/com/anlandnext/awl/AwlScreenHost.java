package com.anlandnext.awl;

import android.app.ActivityOptions;
import android.content.Intent;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import java.lang.reflect.Method;
import java.util.ArrayList;

/** Root app_process companion. No Activity or Application context is needed.
 * The hidden API surface is confined here; the libawl attach path uses public
 * ActivityOptions and the caller's own Context. */
public final class AwlScreenHost {
    private static final String TAG="anland-screen";
    private static Object displays;
    private static Class<?> global;
    private static IBinder daemon;
    private static Handler handler;
    private static final ArrayList<Display> snapshot=new ArrayList<>();

    private static Display display(int id) throws Exception {
        return (Display)global.getMethod("getRealDisplay",int.class).invoke(displays,id);
    }
    private static int kind(Display d) {
        try{return (Integer)Display.class.getMethod("getType").invoke(d);}catch(Exception e){return 0;}
    }
    private static int mm(int pixels,float dpi) {
        if(!Float.isFinite(dpi)||dpi<=0)return 0;
        double value=pixels*25.4/dpi;
        return value>0&&value<=100000?Math.max(1,(int)Math.round(value)):0;
    }
    private static void publish() {
        if(daemon==null||!daemon.isBinderAlive())System.exit(0);
        Parcel data=Parcel.obtain(), reply=Parcel.obtain();
        try {
            int[] ids=(int[])global.getMethod("getDisplayIds").invoke(displays);
            snapshot.clear();
            for(int id:ids){Display d=display(id);if(d!=null&&d.isValid()&&(d.getFlags()&Display.FLAG_PRIVATE)==0)snapshot.add(d);}
            if(snapshot.size()>64)throw new IllegalStateException("too many displays");
            data.writeInterfaceToken("anland.IHost");data.writeInt(snapshot.size());
            for(Display d:snapshot){
                Display.Mode mode=d.getMode();Point size=new Point();d.getRealSize(size);
                DisplayMetrics metrics=new DisplayMetrics();d.getRealMetrics(metrics);
                data.writeInt(d.getDisplayId());data.writeString(d.getName());data.writeInt(kind(d));
                data.writeInt(mode.getPhysicalWidth());data.writeInt(mode.getPhysicalHeight());
                data.writeInt(size.x);data.writeInt(size.y);
                data.writeInt(mm(mode.getPhysicalWidth(),metrics.xdpi));data.writeInt(mm(mode.getPhysicalHeight(),metrics.ydpi));
                data.writeInt(d.getRotation()*90);data.writeInt(metrics.densityDpi);
            }
            if(!daemon.transact(20,data,reply,0))throw new IllegalStateException("screen snapshot rejected");
            Log.d(TAG,"published " + snapshot.size() + " displays");
        } catch(Exception e){Log.e(TAG,"display snapshot",e);System.exit(1);}
        finally{data.recycle();reply.recycle();}
    }
    private static final DisplayManager.DisplayListener listener=new DisplayManager.DisplayListener(){
        public void onDisplayAdded(int id){publish();}
        public void onDisplayRemoved(int id){publish();}
        public void onDisplayChanged(int id){publish();}
    };
    private static long listenerEvents() throws Exception {
        // Android 17's internal mask differs from DisplayManager's public
        // EVENT_TYPE_* mask. Earlier releases used bits 1 | 2 | 4 here.
        try {
            long mask=0;
            for(String name:new String[]{"INTERNAL_EVENT_FLAG_DISPLAY_ADDED",
                    "INTERNAL_EVENT_FLAG_DISPLAY_REMOVED","INTERNAL_EVENT_FLAG_DISPLAY_BASIC_CHANGED"}) {
                java.lang.reflect.Field f=global.getDeclaredField(name);f.setAccessible(true);
                mask|=((Number)f.get(null)).longValue();
            }
            return mask;
        } catch(NoSuchFieldException olderAndroid) {return 7L;}
    }
    private static void monitor() throws Exception {
        Looper.prepareMainLooper();handler=new Handler(Looper.getMainLooper());
        daemon=(IBinder)Class.forName("android.os.ServiceManager").getMethod("getService",String.class).invoke(null,"anland.host");
        if(daemon==null)throw new IllegalStateException("daemon unavailable");
        daemon.linkToDeath(()->System.exit(0),0);
        boolean registered=false;
        for(Method m:global.getMethods()){
            if(!m.getName().equals("registerDisplayListener"))continue;
            Class<?>[] types=m.getParameterTypes();
            if(types.length>=2&&types[0]==DisplayManager.DisplayListener.class&&types[1]==Handler.class){
                Object[] args=new Object[types.length];args[0]=listener;args[1]=handler;
                for(int i=2;i<types.length;i++){
                    if(types[i]==long.class)args[i]=listenerEvents();
                    else if(types[i]==String.class)args[i]="com.anlandnext";
                    else if(types[i]==boolean.class)args[i]=false;
                    else throw new IllegalStateException("unsupported DisplayManager signature");
                }
                m.invoke(displays,args);registered=true;break;
            }
        }
        if(!registered)throw new IllegalStateException("no DisplayManager listener API");
        publish();Looper.loop();
    }
    /** Virtual displays default to IME fallback on the main display; keep the
     *  IME window on the same display as the Anland Activity. */
    private static void setDisplayImePolicy(int displayId) {
        try {
            Class<?> wmg=Class.forName("android.view.WindowManagerGlobal");
            Object iwm=wmg.getMethod("getWindowManagerService").invoke(null);
            Class<?> iwmClass=Class.forName("android.view.IWindowManager");
            iwmClass.getMethod("setDisplayImePolicy",int.class,int.class).invoke(iwm,displayId,0);
            Log.i(TAG,"display "+displayId+" IME policy: local");
        } catch(Exception e) {
            Log.w(TAG,"setDisplayImePolicy failed for display "+displayId,e);
        }
    }
    /** Root launcher equivalent to am start, with ActivityOptions bounds. */
    private static int start(Intent intent,ActivityOptions options) throws Exception {
        Class<?> atm=Class.forName("android.app.ActivityTaskManager");
        Object service=atm.getMethod("getService").invoke(null);
        Class<?> iface=Class.forName("android.app.IActivityTaskManager");
        for(Method m:iface.getMethods())if(m.getName().equals("startActivityAsUser")){
            Class<?>[] types=m.getParameterTypes();
            // Android 11+ includes callingFeatureId; older builds omit it.
            if(types.length==12)return (Integer)m.invoke(service,null,"com.android.shell",null,intent,null,null,null,0,0,null,options.toBundle(),0);
            if(types.length==11)return (Integer)m.invoke(service,null,"com.android.shell",intent,null,null,null,0,0,null,options.toBundle(),0);
        }
        throw new IllegalStateException("no supported ActivityTaskManager launch API");
    }
    private static void launch(String[] args)throws Exception {
        long id=Long.parseLong(args[1]);int screen=Integer.parseInt(args[2]),w=Integer.parseInt(args[3]),h=Integer.parseInt(args[4]);
        Intent intent=new Intent().setClassName("com.anlandnext","com.anlandnext.awl.AwlWindowActivity")
            .setData(Uri.parse("anland://win/"+id)).putExtra("id",id).putExtra("title",args.length>5?args[5]:"")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
        ActivityOptions options=ActivityOptions.makeBasic();
        try{
            Display target=display(screen<0?0:screen);
            if(target==null)throw new IllegalStateException("display removed");
            if(screen>=0)options.setLaunchDisplayId(screen);
            if(screen>=0)setDisplayImePolicy(screen);
            if(w>0&&h>0){
                Point size=new Point();target.getRealSize(size);w=Math.min(w,size.x);h=Math.min(h,size.y);
                options.setLaunchBounds(new Rect((size.x-w)/2,(size.y-h)/2,(size.x+w)/2,(size.y+h)/2));
                ActivityOptions.class.getMethod("setLaunchWindowingMode",int.class).invoke(options,5);
            }
            int result=start(intent,options);
            if(result<0)throw new IllegalStateException("startActivity result="+result);
            Log.i(TAG,"launch window="+id+" display="+screen+" bounds="+w+"x"+h+" result="+result);
        }catch(Exception e){
            Log.w(TAG,"display launch rejected, using system defaults",e);
            int result=start(intent,ActivityOptions.makeBasic());
            if(result<0)throw new IllegalStateException("fallback result="+result);
        }
    }
    public static void main(String[] args)throws Exception {
        global=Class.forName("android.hardware.display.DisplayManagerGlobal");
        displays=global.getMethod("getInstance").invoke(null);
        if(args.length>0&&args[0].equals("launch"))launch(args);else monitor();
    }
}
