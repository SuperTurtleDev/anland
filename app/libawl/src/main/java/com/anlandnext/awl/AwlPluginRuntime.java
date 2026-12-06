package com.anlandnext.awl;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import com.anlandnext.awl.plugin.AwlPlugin;
import com.anlandnext.awl.plugin.Status;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** One root/ready period; no state is shared between Activity instances. */
final class AwlPluginRuntime {
    interface Input { void send(int type,int code,float x,float y,float v1,float v2,int meta); }
    private final Activity activity;
    private final FrameLayout root;
    private final View surface;
    private final Input input;
    private final Function<KeyEvent,Boolean> sendKey;
    private final AwlPlugins.Registry registry;
    private final List<Scope> scopes=new ArrayList<>();
    private final List<Hook> hooks=new ArrayList<>();
    private final Map<String,Route> keys=new LinkedHashMap<>();
    private boolean closed;
    private boolean alwaysOn;
    private static final class Hook {
        final Scope owner; final AwlPlugin.KeyHook callback;
        Hook(Scope owner,AwlPlugin.KeyHook callback){this.owner=owner;this.callback=callback;}
    }
    private static final class Route {
        final List<Hook> chain; final KeyEvent mapped;
        Route(List<Hook> chain,KeyEvent mapped){this.chain=chain;this.mapped=mapped;}
    }
    AwlPluginRuntime(Activity activity,FrameLayout root,View surface,Input input,Function<KeyEvent,Boolean> sendKey){
        this.activity=activity;this.root=root;this.surface=surface;this.input=input;this.sendKey=sendKey;
        registry=AwlPlugins.registry(activity,(plugin,service)->{Scope scope=new Scope(plugin,service);scopes.add(scope);return scope;});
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
    private static String keyId(KeyEvent e){return e.getDeviceId()+":"+e.getKeyCode()+":"+e.getScanCode();}
    private KeyEvent filter(List<Hook> chain,KeyEvent event){
        KeyEvent current=event;
        for(Hook hook:chain){
            if(current==null)break;
            try{current=hook.callback.onKey(current);}
            catch(RuntimeException | LinkageError e){Log.e("AwlPlugins","Key hook "+hook.owner.service,e);return null;}
        }
        return current;
    }
    boolean dispatchKey(KeyEvent event){
        ui();if(closed)return sendKey.apply(event);
        String id=keyId(event);Route route=keys.get(id);
        if(event.getAction()==KeyEvent.ACTION_UP && route!=null){
            keys.remove(id);filter(route.chain,event);
            return route.mapped==null || sendKey.apply(KeyEvent.changeAction(route.mapped,KeyEvent.ACTION_UP));
        }
        if(event.getAction()==KeyEvent.ACTION_DOWN && route!=null){
            filter(route.chain,event);return true; // Wayland owns repeat
        }
        List<Hook> chain=new ArrayList<>(hooks);
        KeyEvent mapped=filter(chain,event);
        if(event.getAction()==KeyEvent.ACTION_DOWN)keys.put(id,new Route(chain,mapped==null?null:new KeyEvent(mapped)));
        return mapped==null || sendKey.apply(mapped);
    }
    private void releaseKeys(Scope owner){
        for(Map.Entry<String,Route> entry:new ArrayList<>(keys.entrySet())){
            Route route=entry.getValue();
            boolean affected=owner==null;for(Hook hook:route.chain)if(hook.owner==owner)affected=true;
            if(!affected)continue;
            if(route.mapped!=null)sendKey.apply(KeyEvent.changeAction(route.mapped,KeyEvent.ACTION_UP));
            // Retain a consumed route so the physical UP cannot leak after hook removal.
            keys.put(entry.getKey(),new Route(new ArrayList<>(),null));
        }
    }
    void focusLost(){
        ui();
        android.view.MotionEvent cancel=android.view.MotionEvent.obtain(SystemClock.uptimeMillis(),SystemClock.uptimeMillis(),android.view.MotionEvent.ACTION_CANCEL,0,0,0);
        try{root.dispatchTouchEvent(cancel);}finally{cancel.recycle();}
        releaseKeys(null);for(Scope s:new ArrayList<>(scopes))s.releaseInput();
    }
    void close(){
        ui();if(closed)return;
        releaseKeys(null);registry.graph.close();
        for(Scope s:new ArrayList<>(scopes))s.close();
        keys.clear();closed=true;
    }
    final class Scope implements AwlPlugin.Session {
        final String plugin,service;
        private final List<AwlPlugin.Handle> handles=new ArrayList<>();
        private final Set<Integer> buttons=new LinkedHashSet<>(),contacts=new LinkedHashSet<>(),pressedKeys=new LinkedHashSet<>();
        private boolean gone,entered,scrolling;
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
        public AwlPlugin.Handle keyboard(AwlPlugin.KeyHook callback){
            check();if(callback==null)throw new IllegalArgumentException("Missing key hook");
            Hook hook=new Hook(this,callback);hooks.add(hook);
            return track(()->{releaseKeys(this);hooks.remove(hook);});
        }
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
        }
    }
}
