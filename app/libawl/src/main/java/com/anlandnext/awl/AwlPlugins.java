package com.anlandnext.awl;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.View;
import com.anlandnext.awl.plugin.AwlPlugin;
import com.anlandnext.awl.plugin.ServiceGraph;
import dalvik.system.DexClassLoader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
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
import java.util.function.Supplier;
import org.json.JSONObject;

/** App-local dex catalog. No plugin names or graph are sent to the daemon. */
public final class AwlPlugins {
    private static final String TAG="AwlPlugins";
    private static final int MAX_DEX=16*1024*1024;
    private static final String STATE="awl.plugins",DISABLED="disabled";
    /** Host-owned virtual service enabled automatically at every Activity ready. */
    public static final String ALWAYS_ON="awl:always-on-services";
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
    /** One installed dex; disabled plugins are listed but not registered. */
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
    /** Service fd request: status is a protocol status; fd is valid only for ok. */
    static final class Fd {
        final int status,fd;
        Fd(int status,int fd){this.status=status;this.fd=fd;}
    }
    interface Sessions { AwlPluginRuntime.Scope create(String pluginId,String serviceId); }
    static final class Registry {
        ServiceGraph graph=new ServiceGraph();
        Map<String,Supplier<String>> values=new LinkedHashMap<>();
        Map<String,Page> pages=new LinkedHashMap<>();
        final Catalog catalog=new Catalog();
        void add(Context context,Installed installed,Sessions sessions) throws Exception {
            AwlPlugin plugin=installed.plugin;
            SharedPreferences prefs=preferences(context,plugin.id());
            ServiceGraph next=graph.copyRegistration();
            Map<String,Supplier<String>> nextValues=new LinkedHashMap<>(values);
            Map<String,Page> nextPages=new LinkedHashMap<>(pages);
            plugin.register(new AwlPlugin.Registration(){
                public Context context(){return context;}
                public SharedPreferences preferences(){return prefs;}
                public void value(String key,Supplier<String> value){
                    ServiceGraph.checkId(key);
                    if(value==null || key.equals("awl:version") || key.equals("awl:toast") || nextValues.putIfAbsent(key,value)!=null)
                        throw new IllegalArgumentException("Duplicate/reserved key: "+key);
                }
                public void settings(String id,String title,AwlPlugin.SettingsPage page){
                    ServiceGraph.checkId(id);
                    if(title==null || page==null || nextPages.putIfAbsent(id,new Page(plugin.id(),id,title,page,prefs))!=null)
                        throw new IllegalArgumentException("Duplicate settings page: "+id);
                }
                public void service(String id,AwlPlugin.ServiceFactory factory){
                    if(id.equals("awl:toast") || id.equals(ALWAYS_ON))throw new IllegalArgumentException("Reserved service");
                    if(factory==null)throw new IllegalArgumentException("Missing service factory");
                    next.service(id,args->{
                        if(sessions==null)throw new IllegalStateException("No Activity session");
                        AwlPluginRuntime.Scope scope=sessions.create(plugin.id(),id);
                        AwlPlugin.Service service=null;
                        try {
                            service=factory.create(scope);
                            service.start(new JSONObject(args));
                            final AwlPlugin.Service running=service;
                            return new ServiceGraph.Running(){
                                public boolean canStop(){return running.canStop();}
                                public int fd(String key) throws Exception {
                                    return running instanceof AwlPlugin.FdRequestHandler
                                        ? ((AwlPlugin.FdRequestHandler)running).fd(key) : -1;
                                }
                                public void stop(){
                                    try{running.stop();}catch(Exception | LinkageError e){Log.e(TAG,"Stop "+id,e);}
                                    finally{scope.close();}
                                }
                            };
                        } catch(Exception | LinkageError e) {
                            if(service!=null)try{service.stop();}catch(Exception | LinkageError ignored){}
                            scope.close();Log.e(TAG,"Start "+id,e);throw e;
                        }
                    });
                }
                public void dependsOn(String service,String dependency){next.dependsOn(service,dependency);}
            });
            graph=next;values=nextValues;pages=nextPages;
        }
        String query(String key) { Supplier<String> supplier=values.get(key);return supplier==null?null:supplier.get(); }
        Fd requestFd(String id,String key) {
            if(!graph.contains(id))return new Fd(2,-1);
            if(!graph.isRunning(id))return new Fd(5,-1);
            try {
                int fd=graph.fd(id,key);
                return fd<0?new Fd(3,-1):new Fd(0,fd);
            } catch(Exception | LinkageError e) { Log.e(TAG,"Fd "+id,e); return new Fd(7,-1); }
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
    private static void checkId(String id){
        if(id==null || !id.matches("[A-Za-z0-9_.-]{1,80}"))throw new IllegalArgumentException("Invalid plugin ID");
    }
    private static File directory(Context context){File dir=new File(context.getFilesDir(),"awl-plugins");if(!dir.exists()&&!dir.mkdirs())throw new IllegalStateException("Cannot create plugin directory");return dir;}
    private static Installed load(Context context,File file) throws Exception {
        DexClassLoader loader=new DexClassLoader(file.getAbsolutePath(),context.getCodeCacheDir().getAbsolutePath(),null,AwlPlugin.class.getClassLoader());
        Class<?> entry=loader.loadClass("com.anlandnext.plugin.Entry");
        if(entry.getClassLoader()!=loader)throw new IllegalArgumentException("Plugin entry must be in its dex");
        AwlPlugin plugin=(AwlPlugin)entry.getDeclaredConstructor().newInstance();
        if(plugin.apiVersion()!=AwlPlugin.API_VERSION)throw new IllegalArgumentException("Unsupported plugin API");
        String id=plugin.id(),title=plugin.title(context);
        if(id==null || !id.matches("[A-Za-z0-9_.-]{1,80}") || title==null)
            throw new IllegalArgumentException("Invalid plugin identity");
        return new Installed(file,plugin,title);
    }
    static Registry registry(Context context,Sessions sessions){
        Registry registry=new Registry();registry.graph.virtual(ALWAYS_ON);
        Set<String> disabled=disabledIds(context);
        File[] files=directory(context).listFiles((dir,name)->name.endsWith(".dex"));
        if(files!=null){Arrays.sort(files);for(File file:files)try{
            Installed installed=load(context,file);String id=installed.plugin.id();
            if(!file.getName().equals(id+".dex"))throw new IllegalArgumentException("Plugin ID/file mismatch");
            if(disabled.contains(id)){
                registry.catalog.entries.add(new Entry(id,installed.title,true,Collections.emptyList()));
            }else{
                registry.add(context,installed,sessions);
                List<Page> pages=new ArrayList<>();
                for(Page page:registry.pages.values())if(page.pluginId.equals(id))pages.add(page);
                registry.catalog.entries.add(new Entry(id,installed.title,false,Collections.unmodifiableList(pages)));
            }
        }catch(Exception | LinkageError e){Log.e(TAG,"Load "+file.getName(),e);registry.catalog.errors.add(file.getName()+": "+e.getMessage());}}
        registry.graph.freeze();return registry;
    }
    public static Catalog catalog(Context context){return registry(context,null).catalog;}
    /** Copies and validates before atomically replacing the installed dex. Caller owns input. */
    public static String install(Context context,InputStream input) throws Exception {
        File tmp=File.createTempFile("import-",".tmp",directory(context));
        try {
            try(FileOutputStream out=new FileOutputStream(tmp)){
                if(!tmp.setReadOnly())throw new IllegalStateException("Cannot make dex read-only");
                byte[] buffer=new byte[8192];int total=0,n;
                while((n=input.read(buffer))!=-1){total+=n;if(total>MAX_DEX)throw new IllegalArgumentException("Dex exceeds 16 MiB");out.write(buffer,0,n);}
                out.getFD().sync();
            }
            try(FileInputStream in=new FileInputStream(tmp)){
                byte[] header=new byte[8];if(in.read(header)!=8 || header[0]!='d' || header[1]!='e' || header[2]!='x' || header[3]!='\n' || header[7]!=0)
                    throw new IllegalArgumentException("Expected a raw .dex file");
            }
            Installed candidate=load(context,tmp);
            Registry check=new Registry();
            File[] files=directory(context).listFiles((dir,name)->name.endsWith(".dex")&&!name.equals(candidate.plugin.id()+".dex"));
            if(files!=null){Arrays.sort(files);for(File f:files)check.add(context,load(context,f),null);}
            check.add(context,candidate,null);check.graph.freeze();
            File target=new File(directory(context),candidate.plugin.id()+".dex");
            android.system.Os.rename(tmp.getAbsolutePath(),target.getAbsolutePath());
            return candidate.plugin.id();
        } finally {tmp.delete();}
    }
    /** Deletes the dex and clears the plugin's persisted disabled state. */
    public static void remove(Context context,String id){
        checkId(id);
        File file=new File(directory(context),id+".dex");
        if(file.exists()&&!file.delete())throw new IllegalStateException("Cannot remove plugin");
        setEnabled(context,id,true);
    }
    static boolean validValue(String value){return value!=null && value.indexOf('\0')<0 && value.getBytes(StandardCharsets.UTF_8).length<=3072;}
    private AwlPlugins(){}
}
