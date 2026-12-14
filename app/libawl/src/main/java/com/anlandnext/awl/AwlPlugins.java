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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** App-local .awlplug catalog. No plugin names or graph are sent to the daemon. */
public final class AwlPlugins {
    private static final String TAG="AwlPlugins";
    private static final String STATE="awl.plugins",DISABLED="disabled";
    /** Host-owned virtual service started automatically at every Activity ready. */
    public static final String ALWAYS_ON="awl:always-on-services";
    /** Host-owned route id: plugins cannot register it or anything below it. */
    static final String TOAST="awl:toast";
    /** Optional Application contract. Each ready period gets fresh plugin instances. */
    public interface Provider {
        List<AwlPlugin> bundledPlugins();
    }
    private static Map<String,AwlPlugin> bundled(Context context){
        Map<String,AwlPlugin> result=new LinkedHashMap<>();
        Context app=context.getApplicationContext();
        if(app instanceof Provider provider)for(AwlPlugin plugin:provider.bundledPlugins()){
            checkId(plugin.id());
            result.put(plugin.id(),plugin);
        }
        return result;
    }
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
        public final boolean disabled,bundled,canAutoStart;
        public final List<Page> pages;
        Entry(Installed installed,boolean disabled,boolean canAutoStart,List<Page> pages){
            id=installed.plugin.id();title=installed.title;bundled=installed.file==null;
            this.disabled=disabled;this.canAutoStart=canAutoStart;this.pages=pages;
        }
    }
    public static final class Catalog {
        public final List<Entry> entries=new ArrayList<>();
        public final List<String> errors=new ArrayList<>();
        // Keep the physical directory ID separate from arbitrary plugin exception text.
        final Map<String,String> failedPackages=new TreeMap<>();
        final List<String> failedBuiltins=new ArrayList<>();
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
        boolean add(Context context,Installed installed,Sessions sessions) throws Exception {
            AwlPlugin plugin=installed.plugin;
            Api api=new Api(context,plugin,preferences(context,plugin.id()),sessions);
            plugin.register(api);
            graph=api.next;routes=api.nextRoutes;pages=api.nextPages;apis.add(api);
            return api.hasMainService;
        }
        void list(Context context,Installed installed,Sessions sessions,boolean disabled,boolean withSwitch) throws Exception {
            String id=installed.plugin.id();
            List<Page> settings=new ArrayList<>();
            boolean canAutoStart=false;
            if(!disabled){
                canAutoStart=add(context,installed,sessions) && withSwitch;
                if(canAutoStart && autoStart(context,id))graph.join("awl:"+id,ALWAYS_ON);
                for(Page page:pages.values())if(page.pluginId.equals(id))settings.add(page);
            }
            catalog.entries.add(new Entry(installed,disabled,canAutoStart,Collections.unmodifiableList(settings)));
        }
        void ready(){if(activity!=null)for(Api api:apis)api.ready=true;}
        /** Registration handle; after the freeze the same object routes the plugin's own calls. */
        private final class Api implements AwlPlugin.PluginApi {
            final Context context;final AwlPlugin plugin;final SharedPreferences prefs;final Sessions sessions;
            final ServiceGraph next=graph.copyRegistration();
            final KeyRoutes<Activity> nextRoutes=routes.copyRegistration();
            final Map<String,Page> nextPages=new LinkedHashMap<>(pages);
            boolean ready,hasMainService;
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
                if(factory!=null && id.equals("awl:"+plugin.id()))hasMainService=true;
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
    static boolean autoStart(Context context,String id){return state(context).getBoolean("auto."+id,false);}
    static void setAutoStart(Context context,String id,boolean enabled){
        checkId(id);state(context).edit().putBoolean("auto."+id,enabled).apply();
    }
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
    static boolean validId(String id){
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
    /** One plugin directory as shipped: its manifest and the classes its dex defines. */
    private static final class Package {
        final File dir; final PluginPackage.Manifest manifest; final File nativeDir; final Set<String> types;
        Package(File dir,PluginPackage.Manifest manifest,File nativeDir,Set<String> types){
            this.dir=dir;this.manifest=manifest;this.nativeDir=nativeDir;this.types=types;
        }
    }
    private static Package read(File dir) throws Exception {
        PluginPackage.Manifest manifest=PluginPackage.readManifest(new File(dir,PluginPackage.MANIFEST));
        return new Package(dir,manifest,PluginPackage.nativeDir(dir,Build.SUPPORTED_ABIS,manifest),
            PluginPackage.declaredTypes(new File(dir,PluginPackage.CLASSES),manifest));
    }
    /** The plugin runtime: one loader for every package given, so their classes see each other. */
    private static ClassLoader loader(Context context,List<Package> packages){
        List<String> dexes=new ArrayList<>(),libraries=new ArrayList<>();
        for(Package pkg:packages){
            dexes.add(new File(pkg.dir,PluginPackage.CLASSES).getPath());
            if(pkg.nativeDir!=null)libraries.add(pkg.nativeDir.getPath());
        }
        return new DexClassLoader(String.join(":",dexes),context.getCodeCacheDir().getPath(),
            libraries.isEmpty()?null:String.join(":",libraries),AwlPlugin.class.getClassLoader());
    }
    private static Installed open(Context context,Package pkg,ClassLoader loader) throws Exception {
        Class<?> entry=loader.loadClass(pkg.manifest.entry());
        if(entry.getClassLoader()!=loader)throw new IllegalArgumentException("Plugin entry must be in its package: "+pkg.manifest.entry());
        AwlPlugin plugin=(AwlPlugin)entry.getDeclaredConstructor().newInstance();
        if(plugin.apiVersion()!=AwlPlugin.API_VERSION)throw new IllegalArgumentException("Unsupported plugin API");
        String id=plugin.id(),title=plugin.title(context);
        if(!validId(id) || title==null)throw new IllegalArgumentException("Invalid plugin identity");
        return new Installed(pkg.dir,plugin,title);
    }
    /** Loads one package by itself: a disabled plugin is only listed, and the import check must not need other plugins. */
    private static Installed load(Context context,Package pkg) throws Exception {
        Installed installed=open(context,pkg,loader(context,Collections.singletonList(pkg)));
        if(!pkg.dir.getName().equals(installed.plugin.id()))throw new IllegalArgumentException("Plugin ID/directory mismatch");
        return installed;
    }
    /** A class both packages define, or null: in one runtime the earlier one would shadow the later one. */
    private static String duplicate(Set<String> types,Set<String> others){
        for(String type:types)if(others.contains(type))return type;
        return null;
    }
    private static String reason(Throwable error){
        return error.getMessage()!=null?error.getMessage():error.getClass().getSimpleName();
    }
    static Registry registry(Context context,Sessions sessions){
        Registry registry=new Registry(sessions!=null && context instanceof Activity?(Activity)context:null);
        registry.graph.service(ALWAYS_ON,null);registry.builtin();
        Set<String> disabled=disabledIds(context);
        Map<String,AwlPlugin> defaults=bundled(context);
        File[] files=directory(context).listFiles();
        // Enabled packages share one runtime; a class a package shares with an earlier one keeps the later one out of it.
        Map<String,Package> runtime=new LinkedHashMap<>();
        Map<String,String> owners=new HashMap<>(),errors=registry.catalog.failedPackages;
        if(files!=null){
            Arrays.sort(files);
            for(File file:files)if(pluginDirectory(file))try{
                Package pkg=read(file);
                if(disabled.contains(file.getName())){ // listed only, never part of the runtime
                    Installed listed=load(context,pkg);
                    registry.list(context,listed,sessions,true,false);
                    defaults.remove(file.getName());
                    continue;
                }
                String clash=duplicate(pkg.types,owners.keySet());
                if(clash!=null)errors.put(file.getName(),"Duplicate class "+clash+" with "+owners.get(clash));
                else{for(String type:pkg.types)owners.put(type,file.getName());runtime.put(file.getName(),pkg);}
            }catch(Exception | LinkageError e){Log.e(TAG,"Read "+file.getName(),e);errors.put(file.getName(),reason(e));}
            ClassLoader shared=runtime.isEmpty()?null:loader(context,new ArrayList<>(runtime.values()));
            for(Map.Entry<String,Package> pending:runtime.entrySet())try{
                Installed installed=open(context,pending.getValue(),shared);
                String id=installed.plugin.id();
                if(!pending.getKey().equals(id))throw new IllegalArgumentException("Plugin ID/directory mismatch");
                registry.list(context,installed,sessions,false,defaults.containsKey(id));
                defaults.remove(id);
            }catch(Exception | LinkageError e){Log.e(TAG,"Load "+pending.getKey(),e);errors.put(pending.getKey(),reason(e));}
        }
        for(AwlPlugin plugin:defaults.values())try{
            Installed installed=new Installed(null,plugin,plugin.title(context));
            registry.list(context,installed,sessions,disabled.contains(plugin.id()),true);
        }catch(Exception | LinkageError e){
            Log.e(TAG,"Bundled plugin "+plugin.id(),e);
            registry.catalog.failedBuiltins.add(plugin.id()+": "+reason(e));
        }
        registry.catalog.entries.sort((a,b)->Boolean.compare(b.canAutoStart,a.canAutoStart));
        registry.graph.freeze();registry.routes.freeze();registry.ready();
        registry.catalog.errors.addAll(registry.catalog.failedBuiltins);
        for(Map.Entry<String,String> error:errors.entrySet())registry.catalog.errors.add(error.getKey()+": "+error.getValue());
        return registry;
    }
    public static Catalog catalog(Context context){return registry(context,null).catalog;}
    /** Extracts and validates an .awlplug archive before replacing the plugin directory. */
    public static String install(Context context,InputStream input) throws Exception {
        File staging=new File(directory(context),".staging-"+UUID.randomUUID());
        try {
            PluginPackage.extract(input,staging,Build.SUPPORTED_ABIS);
            Package pkg=read(staging);
            Installed candidate=open(context,pkg,loader(context,Collections.singletonList(pkg)));
            String id=candidate.plugin.id();
            Registry check=new Registry(null);
            Map<String,AwlPlugin> defaults=bundled(context);
            defaults.remove(id); // importing an override of a bundled plugin
            File[] files=directory(context).listFiles();
            if(files!=null){Arrays.sort(files);for(File file:files){
                if(!pluginDirectory(file)||file.getName().equals(id))continue;
                // Old packages can still have intact dex files but no usable manifest or API.
                // Registry.add commits a registration only after register succeeds.
                Package existing;
                try{
                    existing=read(file);
                    check.add(context,load(context,existing),null);
                    defaults.remove(file.getName());
                }catch(Exception | LinkageError incompatible){
                    Log.w(TAG,"Skipping unusable installed plugin "+file.getName(),incompatible);
                    continue;
                }
                // Keep clashes with usable plugins (including disabled ones) fatal.
                String clash=duplicate(pkg.types,existing.types);
                if(clash!=null)throw new IllegalArgumentException("Duplicate class "+clash+" with "+file.getName());
            }}
            for(AwlPlugin plugin:defaults.values())check.add(context,new Installed(null,plugin,plugin.title(context)),null);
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
