package com.anlandnext.awl.plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** No Android dependencies: the service table, its sets, and the starts forwarded for one Activity. */
public final class ServiceGraph {
    public interface Running {
        void stop(); // adapter guarantees resource cleanup, even if plugin stop throws
    }
    public interface Factory { Running start() throws Exception; }
    private static final class Node {
        Factory factory;
        final Set<String> members = new LinkedHashSet<>(); // ids that joined this one, in join order
        Node copy() { Node n=new Node(); n.factory=factory; n.members.addAll(members); return n; }
    }
    /** One start forwarded to a plugin and not stopped yet. */
    private static final class Live {
        final String name; final Running running;
        Live(String name,Running running){this.name=name;this.running=running;}
    }
    private final Map<String,Node> nodes = new LinkedHashMap<>();
    private final List<Live> active = new ArrayList<>(); // in forwarding order
    private boolean frozen;

    public ServiceGraph copyRegistration() {
        ServiceGraph copy=new ServiceGraph();
        for(Map.Entry<String,Node> e:nodes.entrySet())copy.nodes.put(e.getKey(),e.getValue().copy());
        return copy;
    }
    /** Service ids share the namespace and the syntax of routed keys. */
    public static void checkId(String id) { KeyRoutes.checkId(id); }
    private Node node(String id) { checkId(id); return nodes.computeIfAbsent(id,k->new Node()); }
    private void mutable() { if(frozen)throw new IllegalStateException("Registration is complete"); }
    /** A null factory only declares the id. */
    public void service(String id, Factory factory) {
        mutable();Node n=node(id);
        if(factory==null)return;
        if(n.factory!=null)throw new IllegalArgumentException("Duplicate service: "+id);
        n.factory=factory;
    }
    /** The id joins the set: a start or stop of setId is sent to id and to whatever joined id. */
    public void join(String id, String setId) {
        mutable();node(id);node(setId).members.add(id);
    }
    public void freeze() { frozen=true; }

    /** The id first, then what joined it, recursively; every id once, so joined cycles are harmless. */
    private List<String> tree(String id) {
        List<String> names=new ArrayList<>();
        collect(id,names,new LinkedHashSet<>());
        return names;
    }
    private void collect(String id,List<String> names,Set<String> seen) {
        if(!seen.add(id))return;
        names.add(id);
        for(String member:nodes.get(id).members)collect(member,names,seen);
    }
    /** Forwards one start; a plugin's status is answered as is, any other throw is error_runtime. */
    private int forward(String name) {
        Factory factory=nodes.get(name).factory;
        if(factory==null)return Status.SUCCESS;
        try {
            Running running=factory.start();
            if(running==null)throw new IllegalStateException("Missing service instance");
            active.add(new Live(name,running));return Status.SUCCESS;
        } catch(Status.Failure e){return e.status;}
        catch(Exception | LinkageError e){return Status.ERROR_RUNTIME;}
    }
    /** A single service answers for itself. A set is sent to every member and fails with
     * error_generic as soon as one answers anything but success or busy; nothing is stopped then. */
    public int enable(String id) {
        if(!frozen)throw new IllegalStateException("Registration is complete");
        if(!nodes.containsKey(id))return Status.NO_IMPL;
        List<String> names=tree(id);
        boolean set=names.size()>1;
        int status=Status.SUCCESS;
        for(String name:names) {
            int answered=forward(name);
            if(answered!=Status.SUCCESS && (!set || answered!=Status.BUSY))status=set?Status.ERROR_GENERIC:answered;
        }
        return status;
    }
    /** Sends stop to one live start of id and of everything that joined it, newest first. */
    public int disable(String id) {
        if(!nodes.containsKey(id))return Status.NO_IMPL;
        List<String> names=tree(id);Collections.reverse(names);
        for(String name:names)for(int i=active.size()-1;i>=0;i--)
            if(active.get(i).name.equals(name)){stop(i);break;}
        return Status.SUCCESS;
    }
    private void stop(int at) {
        Running running=active.remove(at).running;
        try{running.stop();}catch(RuntimeException | LinkageError ignored){}
    }
    public void close() { while(!active.isEmpty())stop(active.size()-1); }
}
