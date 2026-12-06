package com.anlandnext.awl.plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** No Android dependencies: registration and per-Activity service ownership. */
public final class ServiceGraph {
    public interface Running {
        default boolean canStop() { return true; }
        /** Optional service fd; -1 = no handler or unknown key. */
        default int fd(String key) throws Exception { return -1; }
        void stop(); // adapter guarantees resource cleanup, even if plugin stop throws
    }
    public interface Factory { Running start(String args) throws Exception; }
    private static final class Node {
        Factory factory;
        final Set<String> dependencies = new LinkedHashSet<>();
        Node copy() { Node n=new Node(); n.factory=factory; n.dependencies.addAll(dependencies); return n; }
    }
    private final Map<String,Node> nodes = new LinkedHashMap<>();
    private final Map<String,Running> active = new LinkedHashMap<>();
    private final Set<String> requested = new LinkedHashSet<>();
    private boolean frozen;

    public ServiceGraph copyRegistration() {
        ServiceGraph copy=new ServiceGraph();
        for(Map.Entry<String,Node> e:nodes.entrySet())copy.nodes.put(e.getKey(),e.getValue().copy());
        return copy;
    }
    public static void checkId(String id) {
        if(id==null || !id.matches("awl:[A-Za-z0-9_.:-]+") || id.length()>128)
            throw new IllegalArgumentException("Invalid AWL ID: "+id);
    }
    private Node node(String id) { checkId(id); return nodes.computeIfAbsent(id,k->new Node()); }
    private void mutable() { if(frozen)throw new IllegalStateException("Registration is complete"); }
    public void service(String id, Factory factory) {
        mutable();if(factory==null)throw new IllegalArgumentException("Missing factory");
        Node n=node(id);if(n.factory!=null)throw new IllegalArgumentException("Duplicate service: "+id);
        n.factory=factory;
    }
    /** Declares a virtual service node: dependencies start, no start callback. */
    public void virtual(String id) {
        mutable();node(id);
    }
    public void dependsOn(String id,String dependency) {
        mutable();Node n=node(id);node(dependency);
        boolean added=n.dependencies.add(dependency);
        try { order(Collections.singleton(id)); }
        catch(RuntimeException e){if(added)n.dependencies.remove(dependency);throw e;}
    }
    private void visit(String id,Set<String> visiting,Set<String> done) {
        if(done.contains(id))return;
        if(!visiting.add(id))throw new IllegalArgumentException("Dependency cycle: "+id);
        for(String dependency:nodes.get(id).dependencies)visit(dependency,visiting,done);
        visiting.remove(id);done.add(id);
    }
    private Set<String> order(Set<String> roots) {
        Set<String> ordered=new LinkedHashSet<>();
        for(String root:roots)visit(root,new LinkedHashSet<>(),ordered);
        return ordered;
    }
    public void freeze() { order(nodes.keySet()); frozen=true; }
    public boolean contains(String id) { return nodes.containsKey(id); }
    public boolean isRunning(String id) { return active.containsKey(id); }
    /** Running service fd for key, or -1 when not running/unsupported. */
    public int fd(String id, String key) throws Exception {
        Running running = active.get(id);
        return running == null ? -1 : running.fd(key);
    }
    public int enable(String id,String args) {
        if(!frozen)throw new IllegalStateException("Registration is incomplete");
        if(!nodes.containsKey(id))return 2;
        if(requested.contains(id))return 0;
        List<String> started=new ArrayList<>();
        try {
            for(String name:order(Collections.singleton(id))) {
                if(active.containsKey(name))continue;
                Factory factory=nodes.get(name).factory;
                Running running=factory==null?()->{}:factory.start(name.equals(id)?args:"{}");
                if(running==null)throw new IllegalStateException("Missing service instance");
                active.put(name,running);started.add(name);
            }
            requested.add(id);return 0;
        } catch(Exception | LinkageError e) {
            Collections.reverse(started);for(String name:started)stop(name);
            return 7;
        }
    }
    public int disable(String id) {
        if(!nodes.containsKey(id))return 2;
        if(!active.containsKey(id))return 0;
        if(!requested.contains(id))return 6;
        if(!active.get(id).canStop())return 3;
        requested.remove(id);
        Set<String> keep=order(requested);
        List<String> reverse=new ArrayList<>(active.keySet());Collections.reverse(reverse);
        for(String name:reverse)if(!keep.contains(name))stop(name);
        return 0;
    }
    private void stop(String name) {
        Running running=active.remove(name);
        if(running!=null)try{running.stop();}catch(RuntimeException | LinkageError ignored){}
    }
    public void close() {
        List<String> reverse=new ArrayList<>(active.keySet());Collections.reverse(reverse);
        for(String name:reverse)stop(name);
        requested.clear();
    }
}
