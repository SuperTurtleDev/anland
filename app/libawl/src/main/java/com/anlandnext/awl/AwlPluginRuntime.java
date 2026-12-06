package com.anlandnext.awl;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import com.anlandnext.awl.plugin.AwlPlugin;
import com.anlandnext.awl.plugin.Status;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;

/** One root/ready period; no state is shared between Activity instances. */
final class AwlPluginRuntime {
    interface Input { void send(int type,int code,float x,float y,float v1,float v2,int meta); }
    private final Activity activity;
    private final FrameLayout root;
    private final View surface;
    private final Input input;
    private final Function<KeyEvent,Boolean> sendKey;
    private final Consumer<int[]> hostInsets; // lays the Surface out from the totals of every session
    private final IntSupplier zoom;
    private final AwlPlugins.Registry registry;
    private final List<Scope> scopes=new ArrayList<>();
    private final List<Hook> hooks=new ArrayList<>();
    private boolean closed;
    private boolean alwaysOn;
    private static final class Hook {
        final Scope owner; final AwlPlugin.InputHook callback;
        Hook(Scope owner,AwlPlugin.InputHook callback){this.owner=owner;this.callback=callback;}
    }
    AwlPluginRuntime(Activity activity,FrameLayout root,View surface,Input input,Function<KeyEvent,Boolean> sendKey,
                     Consumer<int[]> hostInsets,IntSupplier zoom){
        this.activity=activity;this.root=root;this.surface=surface;this.input=input;this.sendKey=sendKey;
        this.hostInsets=hostInsets;this.zoom=zoom;
        registry=AwlPlugins.registry(activity,(plugin,service)->{Scope scope=new Scope(plugin,service);scopes.add(scope);return scope;});
    }
    /** Sums what every session reserves per side, hands the totals to the host and returns them. */
    private int[] applyInsets(){
        int[] total=new int[4];
        for(Scope scope:scopes)for(int side=0;side<4;side++)total[side]+=scope.reserved[side];
        hostInsets.accept(total.clone());
        return total;
    }
    /** Surface attached (daemon ready): start host-owned always-on services without a client request. */
    void startAlwaysOn(){
        ui();if(closed||alwaysOn)return;
        alwaysOn=true;
        int status=registry.graph.enable(AwlPlugins.ALWAYS_ON);
        if(status!=0)Log.e("AwlPlugins","Always-on services: "+status);
    }
    private static void ui(){if(Looper.myLooper()!=Looper.getMainLooper())throw new IllegalStateException("Plugin API requires UI thread");}
    /** op: 0 stop, 1 start, 2 getvar, 3 getFd, 4 setvar (args is the value). An fd in the reply belongs to the caller. */
    AwlPlugins.Reply request(int op,Activity activity,String target,String args) {
        ui();if(closed)return new AwlPlugins.Reply(Status.ERROR_NOT_READY);
        try{
            switch(op){
                case 0:return new AwlPlugins.Reply(registry.graph.disable(target));
                case 1:return new AwlPlugins.Reply(registry.graph.enable(target));
                case 2:{
                    String value=registry.routes.getvar(activity,target);
                    return AwlPlugins.validValue(value)?new AwlPlugins.Reply(Status.SUCCESS,value):new AwlPlugins.Reply(Status.ERROR_RUNTIME);
                }
                case 3:return new AwlPlugins.Reply(Status.SUCCESS,registry.routes.getFd(activity,target));
                default:registry.routes.setvar(activity,target,args);return new AwlPlugins.Reply(Status.SUCCESS);
            }
        }catch(Status.Failure e){return new AwlPlugins.Reply(e.status);}
        catch(RuntimeException | LinkageError e){Log.e("AwlPlugins","Service "+target,e);return new AwlPlugins.Reply(Status.ERROR_RUNTIME);}
    }
    /** True when handled: a hook consumed the event or the window took it. The list is a snapshot: a callback may register or remove hooks. */
    boolean dispatchKey(KeyEvent event){
        ui();if(closed)return sendKey.apply(event);
        for(Hook hook:new ArrayList<>(hooks))try{if(hook.callback.dispatchKeyEvent(event))return true;}
        catch(RuntimeException | LinkageError e){Log.e("AwlPlugins","Key hook "+hook.owner.service,e);return true;}
        return sendKey.apply(event);
    }
    /** True when a hook consumed the event, so nothing reaches the View tree. generic selects onGenericMotionEvent over dispatchTouchEvent. */
    boolean dispatchMotion(MotionEvent event,boolean generic){
        if(hooks.isEmpty())return false;
        ui();if(closed)return false;
        for(Hook hook:new ArrayList<>(hooks))try{
            if(generic?hook.callback.onGenericMotionEvent(event):hook.callback.dispatchTouchEvent(event))return true;
        }catch(RuntimeException | LinkageError e){Log.e("AwlPlugins","Motion hook "+hook.owner.service,e);return true;}
        return false;
    }
    void focusLost(){
        ui();
        MotionEvent cancel=MotionEvent.obtain(SystemClock.uptimeMillis(),SystemClock.uptimeMillis(),MotionEvent.ACTION_CANCEL,0,0,0);
        try{root.dispatchTouchEvent(cancel);}finally{cancel.recycle();}
        for(Scope s:new ArrayList<>(scopes))s.releaseInput();
    }
    void close(){
        ui();if(closed)return;
        registry.graph.close();
        for(Scope s:new ArrayList<>(scopes))s.close();
        hooks.clear();closed=true;
    }
    final class Scope implements AwlPlugin.Session {
        final String plugin,service;
        private final List<AwlPlugin.Handle> handles=new ArrayList<>();
        private final Set<Integer> buttons=new LinkedHashSet<>(),contacts=new LinkedHashSet<>(),pressedKeys=new LinkedHashSet<>();
        private boolean gone,entered,scrolling;
        private final int[] reserved={0,0,0,0}; // this session's insets: left, top, right, bottom
        private float x,y;
        Scope(String plugin,String service){this.plugin=plugin;this.service=service;}
        private void check(){ui();if(gone||closed)throw new IllegalStateException("Plugin session ended");}
        public Activity activity(){check();return activity;}
        public SharedPreferences preferences(){check();return AwlPlugins.preferences(activity,plugin);}
        public int width(){check();return surface.getWidth();}
        public int height(){check();return surface.getHeight();}
        public AwlPlugin.Handle view(View view,FrameLayout.LayoutParams layout){
            check();if(view==null || view.getParent()!=null)throw new IllegalArgumentException("View already attached");
            root.addView(view,layout);
            return track(()->{if(view.getParent()==root)root.removeView(view);});
        }
        public AwlPlugin.Handle input(AwlPlugin.InputHook callback){
            check();if(callback==null)throw new IllegalArgumentException("Missing input hook");
            Hook hook=new Hook(this,callback);hooks.add(hook);
            return track(()->hooks.remove(hook));
        }
        public int[] insets(int left,int top,int right,int bottom){
            check();if(left<0||top<0||right<0||bottom<0)throw new IllegalArgumentException("Negative inset");
            reserved[0]=left;reserved[1]=top;reserved[2]=right;reserved[3]=bottom;
            return applyInsets();
        }
        public int zoom(){check();return zoom.getAsInt();}
        private AwlPlugin.Handle track(Runnable cleanup){
            AwlPlugin.Handle handle=new AwlPlugin.Handle(){boolean done;public void close(){ui();if(!done){done=true;cleanup.run();handles.remove(this);}}};
            handles.add(handle);return handle;
        }
        private void enter(){if(!entered){input.send(1,0,x,y,0,0,0);entered=true;}}
        public void pointerMotion(float px,float py,float dx,float dy){
            check();if(!Float.isFinite(px)||!Float.isFinite(py)||!Float.isFinite(dx)||!Float.isFinite(dy))return;
            x=Math.max(0,Math.min(Math.max(0,width()-1),px));y=Math.max(0,Math.min(Math.max(0,height()-1),py));
            enter();input.send(6,0,dx,dy,0,0,0);input.send(3,0,x,y,0,0,0);
        }
        public void pointerButton(int code,boolean pressed){
            check();if(code<0x110||code>0x11f)throw new IllegalArgumentException("Invalid pointer button");enter();
            if(pressed?buttons.add(code):buttons.remove(code))input.send(4,code,x,y,pressed?1:0,0,0);
        }
        public void scroll(float vertical,float horizontal){
            check();if(!Float.isFinite(vertical)||!Float.isFinite(horizontal))return;enter();
            input.send(5,1,vertical,horizontal,0,0,0);scrolling=vertical!=0||horizontal!=0;
        }
        public void touchContact(int action,int id,float x,float y){
            check();if(id<0||id>31||action<0||action>3)throw new IllegalArgumentException("Invalid touch contact");
            if(action==0){if(!contacts.add(id))return;}
            else if(!contacts.contains(id))return;
            if(action==1||action==3)contacts.remove(id);
            input.send(action==0?11:action==1?13:action==2?12:14,id,x,y,0,0,0);
        }
        public void key(int code,boolean pressed,int meta){
            check();if(code<=0||code>767)throw new IllegalArgumentException("Invalid evdev key");
            if(pressed?pressedKeys.add(code):pressedKeys.remove(code))input.send(9,code,0,0,pressed?1:0,0,meta);
        }
        private void releaseInput(){
            for(int code:pressedKeys)input.send(9,code,0,0,0,0,0);pressedKeys.clear();
            for(int id:contacts)input.send(14,id,0,0,0,0,0);contacts.clear();
            for(int code:buttons)input.send(4,code,x,y,0,0,0);buttons.clear();
            if(scrolling){input.send(5,1,0,0,0,0,0);scrolling=false;}
            if(entered){input.send(2,0,0,0,0,0,0);entered=false;}
        }
        void close(){
            ui();if(gone)return;
            for(AwlPlugin.Handle handle:new ArrayList<>(handles))try{handle.close();}catch(RuntimeException e){Log.e("AwlPlugins","Remove control "+service,e);}
            releaseInput();gone=true;scopes.remove(this);
            if((reserved[0]|reserved[1]|reserved[2]|reserved[3])!=0){Arrays.fill(reserved,0);applyInsets();}
        }
    }
}
