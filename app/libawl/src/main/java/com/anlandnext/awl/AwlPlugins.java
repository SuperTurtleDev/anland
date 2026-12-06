package com.anlandnext.awl;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.View;
import com.anlandnext.awl.plugin.AwlPlugin;
import com.anlandnext.awl.plugin.KeyRoutes;
import com.anlandnext.awl.plugin.PluginPackage;
import com.anlandnext.awl.plugin.ServiceGraph;
import com.anlandnext.awl.plugin.Status;
import dalvik.system.DexClassLoader;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.json.JSONObject;

/** App-local .awlplug catalog. No plugin names or graph are sent to the daemon. */
public final class AwlPlugins {
    private static final String TAG="AwlPlugins";
    private static final String STATE="awl.plugins",DISABLED="disabled";
    /** Host-owned virtual service started automatically at every Activity ready. */
    public static final String ALWAYS_ON="awl:always-on-services";
    /** Host-owned route id: plugins cannot register it or anything below it. */
    static final String TOAST="awl:toast";
    static final class Installed {
        final File file; final AwlPlugin plugin; final String title;
        Installed(File f,AwlPlugin p,String t){file=f;plugin=p;title=t;}
    }
    public static final class Page {
        public final String pluginId,id,title;
        private final AwlPlugin.SettingsPage factory;
        private final SharedPreferences preferences;
        Page(String pluginId,String id,String title,AwlPlugin.SettingsPage f,SharedPreferences p){
            this.pluginId=pluginId;this.id=id;this.title=title;factory=f;preferences=p;
        }
        public View create(Activity activity){return factory.create(activity,preferences);}
    }
    /** One installed plugin; disabled plugins are listed but not registered. */
    public static final class Entry {
        public final String id,title;
        public final boolean disabled;
        public final List<Page> pages;
        Entry(String id,String title,boolean disabled,List<Page> pages){
            this.id=id;this.title=title;this.disabled=disabled;this.pages=pages;
        }
    }
    public static final class Catalog {
        public final List<Entry> entries=new ArrayList<>();
        public final List<String> errors=new ArrayList<>();
    }
    /** One routed protocol request; an fd belongs to whoever holds the reply. */
    static final class Reply {
        final int status; final String value; int fd;
        Reply(int status){this(status,"",-1);}
        Reply(int status,String value){this(status,value,-1);}
        Reply(int status,int fd){this(status,"",fd);}
        Reply(int status,String value,int fd){this.status=status;this.value=value;this.fd=fd;}
        void close(){if(fd>=0){int owned=fd;fd=-1;close(owned);}}
        static void close(int fd){try{ParcelFileDescriptor.adoptFd(fd).close();}catch(Exception ignored){}}
    }
    interface Sessions { AwlPluginRuntime.Scope create(String pluginId,String serviceId); }
    static final class Registry {
        ServiceGraph graph=new ServiceGraph();
        KeyRoutes<Activity> routes=new KeyRoutes<>((id,error)->Log.e(TAG,"Route "+id,error));
        Map<String,Page> pages=new LinkedHashMap<>();
        final Catalog catalog=new Catalog();
        final List<Api> apis=new ArrayList<>();
        final Activity activity; // null when the registry only lists plugins
        Registry(Activity activity){this.activity=activity;}
        private static void reserve(String id){
            if(TOAST.equals(id) || id.startsWith(TOAST+":"))throw new IllegalArgumentException("Reserved ID: "+id);
        }
        /** The host is an ordinary route owner: Toast lives under awl:toast:. */
        private void builtin(){
            routes.getvar(TOAST,(activity,key)->key.equals(TOAST+":")?"{\"setvar\":[\"show\"]}":null);
            routes.setvar(TOAST,(activity,key,value)->{
                if(!key.equals(TOAST+":show"))return false;
                if(!AwlFeatures.toast(activity,value))throw new Status.Failure(Status.ERROR_GENERIC);
                return true;
            });
        }
        void add(Context context,Installed installed,Sessions sessions) throws Exception {
            AwlPlugin plugin=installed.plugin;
            Api api=new Api(context,plugin,preferences(context,plugin.id()),sessions);
            plugin.register(api);
            graph=api.next;routes=api.nextRoutes;pages=api.nextPages;apis.add(api);
        }
        void ready(){if(activity!=null)for(Api api:apis)api.ready=true;}
        /** Registration handle; after the freeze the same object routes the plugin's own calls. */
        private final class Api implements AwlPlugin.PluginApi {
            final Context context;final AwlPlugin plugin;final SharedPreferences prefs;final Sessions sessions;
            final ServiceGraph next=graph.copyRegistration();
            final KeyRoutes<Activity> nextRoutes=routes.copyRegistration();
            final Map<String,Page> nextPages=new LinkedHashMap<>(pages);
            boolean ready;
            Api(Context context,AwlPlugin plugin,SharedPreferences prefs,Sessions sessions){
                this.context=context;this.plugin=plugin;this.prefs=prefs;this.sessions=sessions;
            }
            private void usable(){if(!ready)throw new IllegalStateException("Plugin API calls need a host Activity and a finished registration");}
            private static void checked(int status) throws Status.Failure {if(status!=Status.SUCCESS)throw new Status.Failure(status);}
            public Context context(){return context;}
            public SharedPreferences preferences(){return prefs;}
            public void settings(String id,String title,AwlPlugin.SettingsPage page){
                ServiceGraph.checkId(id);
                if(title==null || page==null || nextPages.putIfAbsent(id,new Page(plugin.id(),id,title,page,prefs))!=null)
                    throw new IllegalArgumentException("Duplicate settings page: "+id);
            }
            public void getvar(String id,KeyRoutes.Getvar<Activity> handler){reserve(id);nextRoutes.getvar(id,handler);}
            public void setvar(String id,KeyRoutes.Setvar<Activity> handler){reserve(id);nextRoutes.setvar(id,handler);}
            public void getFd(String id,KeyRoutes.GetFd<Activity> handler){reserve(id);nextRoutes.getFd(id,handler);}
            public void service(String id,AwlPlugin.ServiceFactory factory){
                if(id.equals(ALWAYS_ON))throw new IllegalArgumentException("Reserved service");
                next.service(id,factory==null?null:()->{
                    if(sessions==null)throw new IllegalStateException("No Activity session");
                    AwlPluginRuntime.Scope scope=sessions.create(plugin.id(),id);
                    AwlPlugin.Service service=null;
                    try {
                        service=factory.create(scope);
                        service.start();
                        final AwlPlugin.Service running=service;
                        return new ServiceGraph.Running(){
                            public void stop(){
                                try{running.stop();}catch(Exception | LinkageError e){Log.e(TAG,"Stop "+id,e);}
                                finally{scope.close();}
                            }
                        };
                    } catch(Status.Failure e) {scope.close();throw e;} // a status the plugin answers with is no error
                    catch(Exception | LinkageError e) {
                        if(service!=null)try{service.stop();}catch(Exception | LinkageError ignored){}
                        scope.close();Log.e(TAG,"Start "+id,e);throw e;
                    }
                });
            }
            public void join(String id,String setId){
                if(id.equals(ALWAYS_ON))throw new IllegalArgumentException("Reserved service");
                next.join(id,setId);
            }
            public void start(String id) throws Status.Failure {usable();checked(graph.enable(id));}
            public void stop(String id) throws Status.Failure {usable();checked(graph.disable(id));}
            public String getvar(String key) throws Status.Failure {usable();return routes.getvar(activity,key);}
            public void setvar(String key,String value) throws Status.Failure {usable();routes.setvar(activity,key,value);}
            public int getFd(String key) throws Status.Failure {usable();return routes.getFd(activity,key);}
        }
    }
    public static SharedPreferences preferences(Context context,String id){return context.getSharedPreferences("awl.plugin."+id,Context.MODE_PRIVATE);}
    private static SharedPreferences state(Context context){return context.getSharedPreferences(STATE,Context.MODE_PRIVATE);}
    private static Set<String> disabledIds(Context context){return state(context).getStringSet(DISABLED,Collections.emptySet());}
    public static boolean isEnabled(Context context,String id){checkId(id);return !disabledIds(context).contains(id);}
    /** Persisted per plugin ID; takes effect at the next Activity ready. */
    public static void setEnabled(Context context,String id,boolean enabled){
        checkId(id);
        SharedPreferences prefs=state(context);
        Set<String> disabled=new HashSet<>(prefs.getStringSet(DISABLED,Collections.emptySet()));
        boolean changed=enabled?disabled.remove(id):disabled.add(id);
        if(changed)prefs.edit().putStringSet(DISABLED,disabled).apply();
    }
    private static boolean validId(String id){
        return id!=null && id.matches("[A-Za-z0-9_.-]{1,80}") && !id.startsWith(".");
    }
    private static void checkId(String id){
        if(!validId(id))throw new IllegalArgumentException("Invalid plugin ID");
    }
    private static File directory(Context context){File dir=new File(context.getFilesDir(),"awl-plugins");if(!dir.exists()&&!dir.mkdirs())throw new IllegalStateException("Cannot create plugin directory");return dir;}
    /** Real plugin directory, not a DexClassLoader oat/artifact or staging directory. */
    private static boolean pluginDirectory(File dir){
        return dir.isDirectory() && !dir.getName().startsWith(".") &&
            (new File(dir,PluginPackage.MANIFEST).isFile() || new File(dir,PluginPackage.CLASSES).isFile());
    }
    private static Installed load(Context context,File dir) throws Exception {
        PluginPackage.Manifest manifest=PluginPackage.readManifest(new File(dir,PluginPackage.MANIFEST));
        File nativeDir=PluginPackage.nativeDir(dir,Build.SUPPORTED_ABIS,manifest);
        DexClassLoader loader=new DexClassLoader(new File(dir,PluginPackage.CLASSES).getAbsolutePath(),
            context.getCodeCacheDir().getAbsolutePath(),nativeDir==null?null:nativeDir.getAbsolutePath(),
            AwlPlugin.class.getClassLoader());
        Class<?> entry=loader.loadClass("com.anlandnext.plugin.Entry");
        if(entry.getClassLoader()!=loader)throw new IllegalArgumentException("Plugin entry must be in its package");
        AwlPlugin plugin=(AwlPlugin)entry.getDeclaredConstructor().newInstance();
        if(plugin.apiVersion()!=AwlPlugin.API_VERSION)throw new IllegalArgumentException("Unsupported plugin API");
        String id=plugin.id(),title=plugin.title(context);
        if(!validId(id) || title==null)throw new IllegalArgumentException("Invalid plugin identity");
        return new Installed(dir,plugin,title);
    }
    static Registry registry(Context context,Sessions sessions){
        Registry registry=new Registry(sessions!=null && context instanceof Activity?(Activity)context:null);
        registry.graph.service(ALWAYS_ON,null);registry.builtin();
        Set<String> disabled=disabledIds(context);
        File[] files=directory(context).listFiles();
        if(files!=null){Arrays.sort(files);for(File file:files)try{
            if(!pluginDirectory(file))continue; // legacy files, oat and other artifacts
            Installed installed=load(context,file);String id=installed.plugin.id();
            if(!file.getName().equals(id))throw new IllegalArgumentException("Plugin ID/directory mismatch");
            if(disabled.contains(id)){
                registry.catalog.entries.add(new Entry(id,installed.title,true,Collections.emptyList()));
            }else{
                registry.add(context,installed,sessions);
                List<Page> pages=new ArrayList<>();
                for(Page page:registry.pages.values())if(page.pluginId.equals(id))pages.add(page);
                registry.catalog.entries.add(new Entry(id,installed.title,false,Collections.unmodifiableList(pages)));
            }
        }catch(Exception | LinkageError e){Log.e(TAG,"Load "+file.getName(),e);registry.catalog.errors.add(file.getName()+": "+e.getMessage());}}
        registry.graph.freeze();registry.routes.freeze();registry.ready();return registry;
    }
    public static Catalog catalog(Context context){return registry(context,null).catalog;}
    /** Extracts and validates an .awlplug archive before replacing the plugin directory. */
    public static String install(Context context,InputStream input) throws Exception {
        File staging=new File(directory(context),".staging-"+UUID.randomUUID());
        try {
            PluginPackage.extract(input,staging,Build.SUPPORTED_ABIS);
            Installed candidate=load(context,staging);
            String id=candidate.plugin.id();
            Registry check=new Registry(null);
            File[] files=directory(context).listFiles();
            if(files!=null){Arrays.sort(files);for(File file:files){
                if(!pluginDirectory(file)||file.getName().equals(id))continue;
                check.add(context,load(context,file),null);
            }}
            check.add(context,candidate,null);check.graph.freeze();check.routes.freeze();
            replace(staging,new File(directory(context),id));
            return id;
        } finally {PluginPackage.deleteTree(staging);}
    }
    /** Moves the new directory in place, keeping the old one until the rename succeeds. */
    private static void replace(File staging,File target) throws Exception {
        File old=null;
        if(target.exists()){
            old=new File(target.getParentFile(),"."+target.getName()+".old");
            if(!PluginPackage.deleteTree(old)||!target.renameTo(old))
                throw new IllegalStateException("Cannot replace installed plugin");
        }
        if(!staging.renameTo(target)){
            if(old!=null)old.renameTo(target);
            throw new IllegalStateException("Cannot install plugin");
        }
        if(old!=null)PluginPackage.deleteTree(old);
    }
    /** Deletes the plugin directory and clears its persisted disabled state. */
    public static void remove(Context context,String id){
        checkId(id);
        File dir=new File(directory(context),id);
        if(dir.exists()&&!PluginPackage.deleteTree(dir))throw new IllegalStateException("Cannot remove plugin");
        setEnabled(context,id,true);
    }
    static boolean validValue(String value){return value!=null && value.indexOf('\0')<0 && value.getBytes(StandardCharsets.UTF_8).length<=3072;}
    private AwlPlugins(){}
}
